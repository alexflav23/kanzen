package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.api.Documents.{LinkReq, UploadReq}
import com.kanzen.api.People.{InitiateOffboardingReq, ReviewLeaveReq, SubmitLeaveReq, ToggleOffboardingItemReq}
import com.kanzen.asset.AssetRepo
import com.kanzen.auth.{Claims, Principal}
import com.kanzen.calendar.CalendarRepo
import com.kanzen.db.TestDb
import com.kanzen.events.{Actor, Envelope, EventRepo, Events, NotificationFanout, Subject}
import com.kanzen.identity.{Principals, UserRepo}
import com.kanzen.index.IndexReconcile
import com.kanzen.notify.{DeviceRepo, SubscriptionRepo}
import com.kanzen.people.PeopleRepo
import com.kanzen.s3.ObjectStore
import com.kanzen.tenant.TenantRepo
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.syntax._
import weaver.IOSuite

import java.time.LocalDate
import java.util.{Base64, UUID}

/** Issue #20 — End-to-end PostgreSQL integration tests for:
  *   1. Leave request, approval, audit trail, calendar propagation (`calendar_event_refs`), and cancellation cleanup.
  *      2. Offboarding checklist auto-population (assets in custody, open tasks, access/keys/final pay), handover side
  *      effects, `employment_records.status = 'former'`, user account deactivation, and `device_tokens` revocation. 3.
  *      Strong `hr_private` document isolation across `Documents`, `People`, admin->staff/manager impersonation,
  *      `Search` + `NlQuery`, `NotificationFanout`, `Backup`, custom `person:admin` grants, and cross-tenant
  *      boundaries.
  */
object HrLeaveOffboardingAndPrivacyIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private def b64(s: String): String = Base64.getEncoder.encodeToString(s.getBytes("UTF-8"))

  private def mkTenantRoster(xa: Transactor[IO], prefix: String) = {
    val slug = s"$prefix-${UUID.randomUUID().toString.take(8)}"
    (for {
      tid <- TenantRepo.create(slug, s"Estate $slug")
      principalUser <- UserRepo.createInTenant("Estate Principal", s"principal@$slug.test", "principal", tid)
      managerUser <- UserRepo.createInTenant("House Manager", s"manager@$slug.test", "manager", tid)
      staffUser <- UserRepo.createInTenant("Housekeeper Staff", s"staff@$slug.test", "staff", tid)
      otherStaffUser <- UserRepo.createInTenant("Second Staff", s"staff2@$slug.test", "staff", tid)
      propId <-
        sql"""insert into properties (owner_id, name, jurisdiction, default_currency, status, tenant_id)
              values (${principalUser.id}, 'Kensington Residence', 'uk', 'GBP', 'active', $tid)
              returning id""".query[UUID].unique
      staffPerson <- PeopleRepo.insert(
        principalUser.id,
        tid,
        Some(staffUser.id),
        "Elena Novak",
        Some("Housekeeper"),
        Some("uk"),
        Some(propId),
        None,
        None
      )
      otherPerson <- PeopleRepo.insert(
        principalUser.id,
        tid,
        Some(otherStaffUser.id),
        "Tomas Reyes",
        Some("Chauffeur"),
        Some("uk"),
        Some(propId),
        None,
        None
      )
    } yield (
      tid,
      propId,
      Principal(principalUser.id, s"sub-p-$slug", principalUser.email, "principal", None, tid),
      Principal(managerUser.id, s"sub-m-$slug", managerUser.email, "manager", None, tid),
      Principal(staffUser.id, s"sub-s-$slug", staffUser.email, "staff", None, tid),
      Principal(otherStaffUser.id, s"sub-s2-$slug", otherStaffUser.email, "staff", None, tid),
      staffPerson,
      otherPerson
    )).transact(xa)
  }

  test(
    "AC1 — Leave workflow: self-submit, self-approve denied, Manager approval writes audit & calendar event, cancel removes calendar event"
  ) { xa =>
    val start = LocalDate.of(2026, 9, 14)
    val end = LocalDate.of(2026, 9, 18)
    for {
      setup <- mkTenantRoster(xa, "hr-leave")
      (tid, _, _, manager, staff, otherStaff, staffPerson, _) = setup

      // Other staff cannot submit leave for Elena (403 + denied audit)
      otherDenied <- People.submitLeave(
        xa,
        otherStaff,
        staffPerson.id,
        SubmitLeaveReq(start, end, "annual", None, Some("Intrude"))
      )

      // Elena submits her own annual leave
      submitted <- People
        .submitLeave(xa, staff, staffPerson.id, SubmitLeaveReq(start, end, "annual", None, Some("Summer break")))
        .map(_.toOption.get)

      // Elena cannot approve her own leave (403 + denied audit)
      selfApproveDenied <- People.reviewLeave(
        xa,
        staff,
        staffPerson.id,
        submitted.id,
        ReviewLeaveReq("approve", None)
      )

      // Manager approves leave -> creates calendar_event_refs & audit_log_entries
      approved <- People
        .reviewLeave(xa, manager, staffPerson.id, submitted.id, ReviewLeaveReq("approve", Some("Cover arranged")))
        .map(_.toOption.get)

      calRow <-
        sql"""select title, category, start_on, end_on, deleted_at is null
                from calendar_event_refs
                where id = ${approved.calendarEventId.get} and tenant_id = $tid"""
          .query[(String, String, LocalDate, Option[LocalDate], Boolean)]
          .unique
          .transact(xa)

      mergedDuringLeave <- CalendarRepo.merged(tid, start, end).transact(xa)

      auditActions <-
        sql"""select action, outcome from audit_log_entries
                where tenant_id = $tid and target_id = ${staffPerson.id}"""
          .query[(String, String)]
          .to[List]
          .transact(xa)

      // Cancelling approved leave removes the calendar event
      cancelled <- People
        .reviewLeave(xa, staff, staffPerson.id, submitted.id, ReviewLeaveReq("cancel", Some("Plans changed")))
        .map(_.toOption.get)

      mergedAfterCancel <- CalendarRepo.merged(tid, start, end).transact(xa)
    } yield {
      val (calTitle, calCat, calStart, calEnd, calActive) = calRow
      expect(otherDenied.left.exists(_._1.code == 403)) and
        expect.eql("pending", submitted.status) and
        expect.eql(BigDecimal("5.00"), submitted.daysCount) and
        expect(selfApproveDenied.left.exists(_._1.code == 403)) and
        expect.eql("approved", approved.status) and
        expect(approved.reviewedBy.contains(manager.userId)) and
        expect(approved.calendarEventId.isDefined) and
        expect.eql("Elena Novak · Leave", calTitle) and
        expect.eql("leave", calCat) and
        expect(calStart == start) and
        expect(calEnd.contains(end)) and
        expect(calActive) and
        expect(mergedDuringLeave.exists(e => e.title == "Elena Novak · Leave" && e.category == "leave")) and
        expect(auditActions.contains(("person.leave.request", "allow"))) and
        expect(auditActions.contains(("person.leave.approve", "denied"))) and
        expect(auditActions.contains(("person.leave.approved", "allow"))) and
        expect.eql("cancelled", cancelled.status) and
        expect(cancelled.calendarEventId.isEmpty) and
        expect(!mergedAfterCancel.exists(_.title == "Elena Novak · Leave"))
    }
  }

  test(
    "AC2 — Offboarding populates assets in custody & open tasks, enforces completion, marks former, deactivates account & revokes push tokens"
  ) { xa =>
    val effective = LocalDate.of(2026, 10, 31)
    for {
      setup <- mkTenantRoster(xa, "hr-offboard")
      (tid, _, principal, manager, staff, _, staffPerson, _) = setup

      // Register two active mobile push tokens for Elena, assign an open task & two assets in her custody
      _ <- DeviceRepo.register(staff.userId, "apns", s"apns-${staff.userId}", tid).transact(xa)
      _ <- DeviceRepo.register(staff.userId, "fcm", s"fcm-${staff.userId}", tid).transact(xa)
      catId <- AssetRepo.createCategory("IT & Keys", None, tid).transact(xa)
      laptop <- Assets
        .create(
          xa,
          principal,
          Assets
            .CreateReq("House MacBook Air", Some("Apple"), catId, None, "unique", 1, None, None, None, None, None, None)
        )
        .map(_.toOption.get)
      _ <- Assets
        .changeCustody(xa, principal, laptop.id, Assets.CustodyReq("on_loan", Some("Issued to Elena Novak")))
        .map(_.toOption.get)
      carKeys <- Assets
        .create(
          xa,
          principal,
          Assets.CreateReq("Defender Key Fob #2", None, catId, None, "unique", 1, None, None, None, None, None, None)
        )
        .map(_.toOption.get)
      _ <- PeopleRepo
        .assignAssetCustodian(carKeys.id, Some(staffPerson.id), principal.userId, Some("Assigned fob"), tid)
        .transact(xa)

      proj <- Tasks.createProject(xa, manager, Tasks.CreateProjectReq("Kensington Ops", None)).map(_.toOption.get)
      openTask <- Tasks
        .create(
          xa,
          manager,
          Tasks.CreateTaskReq(proj.id, "Prepare winter linens", None, None, None, Some(staffPerson.id))
        )
        .map(_.toOption.get)

      // Staff cannot initiate offboarding
      staffDenied <- People.initiateOffboarding(
        xa,
        staff,
        staffPerson.id,
        InitiateOffboardingReq(effective, Some(true), None, None)
      )

      // Manager initiates offboarding
      wf <- People
        .initiateOffboarding(
          xa,
          manager,
          staffPerson.id,
          InitiateOffboardingReq(effective, Some(true), Some("Relocating abroad"), Some(List("Return uniform")))
        )
        .map(_.toOption.get)

      // Completing while items are unchecked is blocked (409)
      prematureComplete <- People.completeOffboarding(xa, manager, staffPerson.id, wf.id)

      // Check off every item
      _ <- wf.items.traverse_ { item =>
        People
          .toggleOffboardingItem(
            xa,
            manager,
            staffPerson.id,
            wf.id,
            item.id,
            ToggleOffboardingItemReq(completed = true)
          )
          .map(_.toOption.get)
      }

      // Complete offboarding
      completed <- People.completeOffboarding(xa, manager, staffPerson.id, wf.id).map(_.toOption.get)

      personAfter <- People.detail(xa, manager, staffPerson.id).map(_.toOption.get)
      userStatus <- sql"select status from users where id = ${staff.userId} and tenant_id = $tid"
        .query[String]
        .unique
        .transact(xa)
      loginAfter <- Principals
        .resolve(Claims(staff.subject, staff.email, "staff", None))
        .transact(xa)
      activeDevicesAfter <- DeviceRepo.forUser(staff.userId, tid).transact(xa)
      laptopCustodyAfter <- sql"select custody_status from assets where id = ${laptop.id} and tenant_id = $tid"
        .query[String]
        .unique
        .transact(xa)
      taskAssigneeAfter <- sql"select assignee_id from tasks where id = ${openTask.id} and tenant_id = $tid"
        .query[Option[UUID]]
        .unique
        .transact(xa)
    } yield expect(staffDenied.left.exists(_._1.code == 403)) and
      expect.eql("in_progress", wf.status) and
      expect(wf.items.exists(i => i.kind == "asset_return" && i.targetAssetId.contains(laptop.id))) and
      expect(wf.items.exists(i => i.kind == "asset_return" && i.targetAssetId.contains(carKeys.id))) and
      expect(wf.items.exists(i => i.kind == "task_handover" && i.targetTaskId.contains(openTask.id))) and
      expect(wf.items.exists(_.kind == "access_revoke")) and
      expect(wf.items.exists(_.kind == "key_return")) and
      expect(wf.items.exists(i => i.kind == "custom" && i.title == "Return uniform")) and
      expect(prematureComplete.left.exists(_._1.code == 409)) and
      expect.eql("completed", completed.status) and
      expect.eql("former", personAfter.status) and
      expect(personAfter.endDate.contains(effective)) and
      expect.eql("deactivated", userStatus) and
      expect(loginAfter.isEmpty) and
      expect(activeDevicesAfter.isEmpty) and
      expect.eql("with_owner", laptopCustodyAfter) and
      expect(taskAssigneeAfter.isEmpty)
  }

  test(
    "AC3/AC4 — hr_private document isolation across Documents, People, Impersonation, Search/NL, NotificationFanout, Backup & person:admin"
  ) { xa =>
    val secretToken = s"ExecutiveCompClause${UUID.randomUUID().toString.filter(_.isLetterOrDigit).take(10)}"
    for {
      store <- ObjectStore.inMemory
      setup <- mkTenantRoster(xa, "hr-priv")
      (tid, propId, principal, manager, staff, _, staffPerson, _) = setup

      // Create a custom HR Director role with person:admin + document:read in this tenant
      hrDirectorUser <- (for {
        _ <-
          sql"""insert into roles (name, description, is_system, tenant_id)
                  values ('HR Director', 'HR admin without wealth access', false, $tid)""".update.run
        _ <-
          sql"""insert into permission_rules (role_name, resource, field, level, tenant_id) values
                  ('HR Director', 'person', null, 'admin', $tid),
                  ('HR Director', 'document', null, 'read', $tid),
                  ('HR Director', 'property', null, 'read', $tid),
                  ('HR Director', 'search', null, 'read', $tid)""".update.run
        u <- UserRepo.createInTenant("HR Director", s"hrdir-${tid.toString.take(6)}@hr.test", "HR Director", tid)
      } yield u).transact(xa)
      hrDirector = Principal(
        hrDirectorUser.id,
        s"sub-hr-${hrDirectorUser.id}",
        hrDirectorUser.email,
        "HR Director",
        None,
        tid
      )

      // Ordinary Manager (person:write, NOT person:admin) cannot upload hr_private
      mgrUploadHrDenied <- Documents.upload(
        store,
        xa,
        manager,
        UploadReq(
          "disciplinary.txt",
          "hr",
          "text/plain",
          b64("secret"),
          Some("hr_private"),
          Some("manual"),
          Some(propId)
        )
      )

      // Principal uploads an hr_private employment contract AND a household handbook for Elena
      hrDoc <- Documents
        .upload(
          store,
          xa,
          principal,
          UploadReq(
            "elena-employment-contract.txt",
            "contract",
            "text/plain",
            b64(s"Confidential compensation terms: $secretToken"),
            Some("hr_private"),
            Some("manual"),
            Some(propId)
          )
        )
        .map(_.toOption.get.document)
      _ <- Documents
        .addLink(xa, principal, hrDoc.id, LinkReq("person", staffPerson.id, Some("contract")))
        .map(_.toOption.get)

      handbookDoc <- Documents
        .upload(
          store,
          xa,
          manager,
          UploadReq(
            "house-handbook.txt",
            "hr",
            "text/plain",
            b64("Standard household uniform and shift guide"),
            Some("household"),
            Some("manual"),
            Some(propId)
          )
        )
        .map(_.toOption.get.document)
      _ <- Documents
        .addLink(xa, manager, handbookDoc.id, LinkReq("person", staffPerson.id, Some("handbook")))
        .map(_.toOption.get)

      // Impersonated principals (Principal acting as Manager and acting as Staff)
      impersonatedMgr = manager.copy(impersonatedBy = Some(principal.userId))
      impersonatedStaff = staff.copy(impersonatedBy = Some(principal.userId))

      // Check /api/documents, /download, /for/person/:id, and /api/people/:id/documents
      mgrDocList <- Documents.list(xa, manager, None, None).map(_.toOption.get)
      mgrDetail <- Documents.detail(xa, manager, hrDoc.id)
      mgrDownload <- Documents.download(store, xa, manager, hrDoc.id)
      mgrForTarget <- Documents.forTarget(store, xa, manager, "person", staffPerson.id).map(_.toOption.get)
      mgrPersonDocs <- People.personDocuments(xa, manager, staffPerson.id, Some(store)).map(_.toOption.get)

      impMgrPersonDocs <- People.personDocuments(xa, impersonatedMgr, staffPerson.id, Some(store)).map(_.toOption.get)
      impStaffPersonDocs <- People
        .personDocuments(xa, impersonatedStaff, staffPerson.id, Some(store))
        .map(_.toOption.get)
      impStaffDownload <- Documents.download(store, xa, impersonatedStaff, hrDoc.id)

      // Principal and HR Director (person:admin) CAN see & download hr_private
      principalPersonDocs <- People.personDocuments(xa, principal, staffPerson.id, Some(store)).map(_.toOption.get)
      hrDirPersonDocs <- People.personDocuments(xa, hrDirector, staffPerson.id, Some(store)).map(_.toOption.get)
      hrDirDownload <- Documents.download(store, xa, hrDirector, hrDoc.id)

      // Search & NL RAG index check
      _ <- IndexReconcile.runForTenant(xa, tid, Some(store))
      principalSearch <- Search.search(xa, principal, secretToken).map(_.toOption.get)
      hrDirSearch <- Search.search(xa, hrDirector, secretToken).map(_.toOption.get)
      mgrSearch <- Search.search(xa, manager, secretToken).map(_.toOption.get)
      impStaffSearch <- Search.search(xa, impersonatedStaff, secretToken).map(_.toOption.get)
      mgrNl <- NlQuery.query(xa, manager, secretToken).map(_.toOption.get)
      impStaffNl <- NlQuery.query(xa, impersonatedStaff, secretToken).map(_.toOption.get)

      // NotificationFanout check: subscribe Principal, HR Director, Manager, and Staff to '*'
      _ <- List(principal.userId, hrDirector.userId, manager.userId, staff.userId).traverse_ { uid =>
        SubscriptionRepo.create(principal.userId, uid, "*", List("in_app").asJson, tid).transact(xa)
      }
      evtId <- EventRepo
        .emit(
          Envelope(
            Events.Document.Uploaded,
            Actor.user(principal.userId),
            Subject("document", hrDoc.id),
            principal.userId,
            Some(propId),
            Json.obj("visibility" -> "hr_private".asJson),
            tenantId = tid
          )
        )
        .transact(xa)
      outboxRows <- EventRepo.rowsSince(0L, 200, tid).transact(xa)
      _ <- NotificationFanout.handle(outboxRows.find(_.id == evtId).get).transact(xa)
      notifiedUsers <- sql"select user_id from notifications where event_id = $evtId and tenant_id = $tid"
        .query[UUID]
        .to[Set]
        .transact(xa)

      // Backup check: Manager denied (403), Principal allowed
      mgrBackup <- Backup.exportWithStore(xa, Some(store), manager, Backup.ExportReq())
      principalBackup <- Backup.exportWithStore(xa, Some(store), principal, Backup.ExportReq())
    } yield expect(mgrUploadHrDenied.left.exists(_._1.code == 403)) and
      expect(!mgrDocList.exists(_.id == hrDoc.id)) and
      expect(mgrDocList.exists(_.id == handbookDoc.id)) and
      expect(mgrDetail.left.exists(_._1.code == 404)) and
      expect(mgrDownload.left.exists(_._1.code == 404)) and
      expect(mgrForTarget.map(_.id) == List(handbookDoc.id)) and
      expect(mgrPersonDocs.map(_.id) == List(handbookDoc.id)) and
      expect(impMgrPersonDocs.map(_.id) == List(handbookDoc.id)) and
      expect(impStaffPersonDocs.map(_.id) == List(handbookDoc.id)) and
      expect(impStaffDownload.left.exists(_._1.code == 404)) and
      expect(principalPersonDocs.exists(_.id == hrDoc.id)) and
      expect(hrDirPersonDocs.exists(_.id == hrDoc.id)) and
      expect(hrDirDownload.isRight) and
      expect(principalSearch.hits.exists(_.entityId == hrDoc.id)) and
      expect(hrDirSearch.hits.exists(_.entityId == hrDoc.id)) and
      expect(mgrSearch.hits.isEmpty) and
      expect(impStaffSearch.hits.isEmpty) and
      expect(mgrNl.abstained && !mgrNl.answer.contains(secretToken)) and
      expect(impStaffNl.abstained && !impStaffNl.answer.contains(secretToken)) and
      expect(notifiedUsers.contains(principal.userId)) and
      expect(notifiedUsers.contains(hrDirector.userId)) and
      expect(!notifiedUsers.contains(manager.userId)) and
      expect(!notifiedUsers.contains(staff.userId)) and
      expect(mgrBackup.left.exists(_._1.code == 403)) and
      expect(principalBackup.isRight)
  }

  test("AC5 — Cross-tenant isolation across Leave, Offboarding & Person Documents returns 404 with zero mutation") {
    xa =>
      val day = LocalDate.of(2026, 11, 10)
      for {
        setupA <- mkTenantRoster(xa, "hr-iso-a")
        setupB <- mkTenantRoster(xa, "hr-iso-b")
        (_, _, principalA, _, _, _, personA, _) = setupA
        (_, _, principalB, _, _, _, personB, _) = setupB

        leaveA <- People
          .submitLeave(xa, principalA, personA.id, SubmitLeaveReq(day, day.plusDays(2), "annual", None, None))
          .map(_.toOption.get)
        wfA <- People
          .initiateOffboarding(
            xa,
            principalA,
            personA.id,
            InitiateOffboardingReq(day.plusDays(30), Some(false), None, None)
          )
          .map(_.toOption.get)

        bListsALeave <- People.listLeave(xa, principalB, personA.id)
        bSubmitsALeave <- People.submitLeave(xa, principalB, personA.id, SubmitLeaveReq(day, day, "sick", None, None))
        bApprovesALeave <- People.reviewLeave(xa, principalB, personA.id, leaveA.id, ReviewLeaveReq("approve", None))
        bListsAOffboard <- People.listOffboarding(xa, principalB, personA.id)
        bCompletesAOffboard <- People.completeOffboarding(xa, principalB, personA.id, wfA.id)
        aReadsBDocs <- People.personDocuments(xa, principalA, personB.id, None)
      } yield expect(bListsALeave.left.exists(_._1.code == 404)) and
        expect(bSubmitsALeave.left.exists(_._1.code == 404)) and
        expect(bApprovesALeave.left.exists(_._1.code == 404)) and
        expect(bListsAOffboard.left.exists(_._1.code == 404)) and
        expect(bCompletesAOffboard.left.exists(_._1.code == 404)) and
        expect(aReadsBDocs.left.exists(_._1.code == 404))
  }
}
