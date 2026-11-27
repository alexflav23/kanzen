package com.kanzen.people

import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.time.{Instant, LocalDate}
import java.util.UUID

final case class Person(
    id: UUID,
    userId: Option[UUID],
    name: String,
    role: Option[String],
    jurisdiction: Option[String],
    propertyId: Option[UUID],
    permitExpiry: Option[LocalDate],
    reviewDue: Option[LocalDate],
    contractType: Option[String],
    startDate: Option[LocalDate],
    endDate: Option[LocalDate],
    workPermitNo: Option[String],
    emergencyContacts: Json,
    payrollRef: Option[String],
    notes: Option[String],
    photoDocumentId: Option[UUID] = None,
    status: String = "active"
)

/** F02 v2 — a Staff member's record-level scope: the person row that *is* them (`personId`) + their property. */
final case class AssigneeScope(personId: UUID, propertyId: Option[UUID])

final case class LeaveRow(
    id: UUID,
    employmentRecordId: UUID,
    startDate: LocalDate,
    endDate: LocalDate,
    leaveType: String,
    daysCount: BigDecimal,
    notes: Option[String],
    status: String,
    requestedBy: Option[UUID],
    requestedByName: Option[String],
    reviewedBy: Option[UUID],
    reviewedByName: Option[String],
    reviewedAt: Option[Instant],
    reviewNote: Option[String],
    calendarEventId: Option[UUID],
    createdAt: Instant
)

final case class OffboardingItemRow(
    id: UUID,
    workflowId: UUID,
    kind: String,
    title: String,
    targetAssetId: Option[UUID],
    targetAssetTitle: Option[String],
    targetTaskId: Option[UUID],
    targetTaskTitle: Option[String],
    sortOrder: Int,
    completed: Boolean,
    completedBy: Option[UUID],
    completedByName: Option[String],
    completedAt: Option[Instant],
    createdAt: Instant
)

final case class OffboardingWorkflowRow(
    id: UUID,
    employmentRecordId: UUID,
    effectiveDate: LocalDate,
    status: String,
    deactivateAccount: Boolean,
    notes: Option[String],
    initiatedBy: Option[UUID],
    initiatedByName: Option[String],
    completedBy: Option[UUID],
    completedByName: Option[String],
    completedAt: Option[Instant],
    createdAt: Instant,
    items: List[OffboardingItemRow]
)

/** F10 / Issue #20 — staff/HR records, permit-expiry surfacing, leave workflows + calendar propagation, and offboarding
  * checklists/deactivation, strictly scoped to `tenantId`.
  */
object PeopleRepo {

  def assigneeScope(userId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[AssigneeScope]] =
    sql"""select id, property_id from employment_records
          where user_id = $userId and tenant_id = $tenantId and deleted_at is null order by created_at limit 1"""
      .query[AssigneeScope]
      .option

  private val cols =
    fr"""id, user_id, name, role, jurisdiction, property_id, permit_expiry, review_due,
         contract_type, start_date, end_date, work_permit_no, emergency_contacts, payroll_ref, notes,
         coalesce(photo_document_id,
                  (select u.photo_document_id from users u
                   where u.id = employment_records.user_id and u.tenant_id = employment_records.tenant_id)),
         status"""

  def insert(
      ownerId: UUID,
      tenantId: UUID,
      userId: Option[UUID],
      name: String,
      role: Option[String],
      jurisdiction: Option[String],
      propertyId: Option[UUID],
      permitExpiry: Option[LocalDate],
      reviewDue: Option[LocalDate]
  ): ConnectionIO[Person] =
    (fr"""insert into employment_records (owner_id, tenant_id, user_id, name, role, jurisdiction, property_id, permit_expiry, review_due)
          values ($ownerId, $tenantId, $userId, $name, $role, $jurisdiction, $propertyId, $permitExpiry, $reviewDue)
          returning""" ++ cols).query[Person].unique

  def list(tenantId: UUID): ConnectionIO[List[Person]] =
    (fr"select" ++ cols ++ fr"from employment_records where deleted_at is null and tenant_id = $tenantId order by name")
      .query[Person]
      .to[List]

  def listForUser(userId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[Person]] =
    (fr"select" ++ cols ++ fr"from employment_records where user_id = $userId and tenant_id = $tenantId and deleted_at is null")
      .query[Person]
      .to[List]

  def find(id: UUID, tenantId: UUID): ConnectionIO[Option[Person]] =
    (fr"select" ++ cols ++ fr"from employment_records where id = $id and tenant_id = $tenantId and deleted_at is null")
      .query[Person]
      .option

  def expiringPermits(tenantId: UUID, withinDays: Int): ConnectionIO[List[Person]] =
    (fr"select" ++ cols ++ fr"""from employment_records
          where deleted_at is null and tenant_id = $tenantId and permit_expiry is not null
            and permit_expiry between current_date and current_date + make_interval(days => $withinDays)
          order by permit_expiry""").query[Person].to[List]

  def setPhoto(id: UUID, tenantId: UUID, documentId: Option[UUID]): ConnectionIO[Int] =
    for {
      n <-
        sql"update employment_records set photo_document_id = $documentId where id = $id and tenant_id = $tenantId and deleted_at is null".update.run
      _ <-
        sql"""update users set photo_document_id = $documentId
              where tenant_id = $tenantId
                and id in (select user_id from employment_records where id = $id and tenant_id = $tenantId and user_id is not null)""".update.run
    } yield n

  // ---- Leave workflow & calendar propagation ---------------------------------------------------

  private def leaveSelect(whereFrag: Fragment): ConnectionIO[List[LeaveRow]] =
    (fr"""select lr.id, lr.employment_record_id, lr.start_date, lr.end_date, lr.leave_type, lr.days_count,
                 lr.notes, lr.status, lr.requested_by, req.display_name, lr.reviewed_by, rev.display_name,
                 lr.reviewed_at, lr.review_note,
                 case when ce.id is not null and ce.deleted_at is null then lr.calendar_event_id else null end,
                 lr.created_at
          from leave_requests lr
          left join users req on req.id = lr.requested_by and req.tenant_id = lr.tenant_id
          left join users rev on rev.id = lr.reviewed_by and rev.tenant_id = lr.tenant_id
          left join calendar_event_refs ce on ce.id = lr.calendar_event_id and ce.tenant_id = lr.tenant_id
          where""" ++ whereFrag ++ fr"order by lr.start_date desc, lr.created_at desc")
      .query[LeaveRow]
      .to[List]

  def listLeave(personId: UUID, tenantId: UUID): ConnectionIO[List[LeaveRow]] =
    leaveSelect(fr"lr.employment_record_id = $personId and lr.tenant_id = $tenantId")

  def findLeave(personId: UUID, leaveId: UUID, tenantId: UUID): ConnectionIO[Option[LeaveRow]] =
    leaveSelect(fr"lr.id = $leaveId and lr.employment_record_id = $personId and lr.tenant_id = $tenantId")
      .map(_.headOption)

  def insertLeave(
      tenantId: UUID,
      personId: UUID,
      startDate: LocalDate,
      endDate: LocalDate,
      leaveType: String,
      daysCount: BigDecimal,
      notes: Option[String],
      requestedBy: UUID
  ): ConnectionIO[LeaveRow] =
    for {
      id <-
        sql"""insert into leave_requests (
                tenant_id, employment_record_id, start_date, end_date, leave_type, days_count, notes, status, requested_by
              ) values (
                $tenantId, $personId, $startDate, $endDate, $leaveType, $daysCount, $notes, 'pending', $requestedBy
              ) returning id""".query[UUID].unique
      row <- findLeave(personId, id, tenantId).map(_.get)
    } yield row

  def applyLeaveDecision(
      tenantId: UUID,
      person: Person,
      leave: LeaveRow,
      nextStatus: String,
      actorId: UUID,
      reviewNote: Option[String]
  ): ConnectionIO[LeaveRow] = {
    val cleanNote = reviewNote.map(_.trim).filter(_.nonEmpty)
    nextStatus match {
      case "approved" =>
        val calTitle = PeopleService.calendarTitleForLeave(person.name)
        for {
          calId <-
            sql"""insert into calendar_event_refs (
                    owner_id, tenant_id, title, start_on, end_on, category, source, source_id, property_id
                  ) values (
                    $actorId, $tenantId, $calTitle, ${leave.startDate}, ${leave.endDate},
                    'leave', 'leave', ${leave.id}, ${person.propertyId}
                  ) returning id""".query[UUID].unique
          _ <-
            sql"""update leave_requests
                  set status = 'approved',
                      reviewed_by = $actorId,
                      reviewed_at = now(),
                      review_note = $cleanNote,
                      calendar_event_id = $calId
                  where id = ${leave.id} and employment_record_id = ${person.id} and tenant_id = $tenantId""".update.run
          updated <- findLeave(person.id, leave.id, tenantId).map(_.get)
        } yield updated

      case "rejected" =>
        for {
          _ <-
            sql"""update leave_requests
                  set status = 'rejected',
                      reviewed_by = $actorId,
                      reviewed_at = now(),
                      review_note = $cleanNote
                  where id = ${leave.id} and employment_record_id = ${person.id} and tenant_id = $tenantId""".update.run
          updated <- findLeave(person.id, leave.id, tenantId).map(_.get)
        } yield updated

      case "cancelled" =>
        for {
          _ <- leave.calendarEventId.traverse_ { calId =>
            sql"""update calendar_event_refs
                  set deleted_at = now()
                  where id = $calId and tenant_id = $tenantId and deleted_at is null""".update.run.void
          }
          _ <-
            sql"""update calendar_event_refs
                  set deleted_at = now()
                  where tenant_id = $tenantId and source = 'leave' and source_id = ${leave.id} and deleted_at is null""".update.run
          _ <-
            sql"""update leave_requests
                  set status = 'cancelled',
                      reviewed_by = $actorId,
                      reviewed_at = now(),
                      review_note = $cleanNote,
                      calendar_event_id = null
                  where id = ${leave.id} and employment_record_id = ${person.id} and tenant_id = $tenantId""".update.run
          updated <- findLeave(person.id, leave.id, tenantId).map(_.get)
        } yield updated

      case other =>
        FC.raiseError(new IllegalArgumentException(s"Unsupported leave decision status: $other"))
    }
  }

  // ---- Offboarding checklists, custody & account deactivation ----------------------------------

  /** Record or clear explicit person custody on an asset within `tenantId` (used by tests & HR custody ops). */
  def assignAssetCustodian(
      assetId: UUID,
      personId: Option[UUID],
      actorId: UUID,
      note: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] = {
    val custodyStatus = if (personId.isDefined) "with_manager" else "with_owner"
    for {
      n <-
        sql"""update assets
              set custodian_person_id = $personId, custody_status = $custodyStatus, updated_at = now()
              where id = $assetId and tenant_id = $tenantId and deleted_at is null""".update.run
      _ <-
        if (n == 0) ().pure[ConnectionIO]
        else
          sql"""insert into asset_custody_history (tenant_id, asset_id, custody_status, changed_by, note, custodian_person_id)
                values ($tenantId, $assetId, $custodyStatus, $actorId, $note, $personId)""".update.run.void
    } yield n
  }

  def assetsInCustodyOf(person: Person, tenantId: UUID): ConnectionIO[List[(UUID, String)]] = {
    val nameLower = person.name.trim.toLowerCase
    sql"""select a.id, a.title
          from assets a
          left join lateral (
            select h.custodian_person_id, h.changed_by, h.note
            from asset_custody_history h
            where h.asset_id = a.id and h.tenant_id = $tenantId
            order by h.changed_at desc
            limit 1
          ) latest on true
          where a.tenant_id = $tenantId
            and a.deleted_at is null
            and a.ownership_status not in ('disposed', 'sold', 'lost')
            and (
              a.custodian_person_id = ${person.id}
              or (
                a.custody_status in ('with_manager', 'on_loan', 'in_transit')
                and (
                  latest.custodian_person_id = ${person.id}
                  or (${person.userId}::uuid is not null and latest.changed_by = ${person.userId})
                  or ($nameLower <> '' and latest.note is not null and position($nameLower in lower(latest.note)) > 0)
                )
              )
            )
          order by a.title"""
      .query[(UUID, String)]
      .to[List]
  }

  def openTasksFor(personId: UUID, tenantId: UUID): ConnectionIO[List[(UUID, String)]] =
    sql"""select id, title
          from tasks
          where tenant_id = $tenantId
            and assignee_id = $personId
            and status not in ('done', 'cancelled')
          order by due_on nulls last, created_at asc"""
      .query[(UUID, String)]
      .to[List]

  private final case class WorkflowHeader(
      id: UUID,
      employmentRecordId: UUID,
      effectiveDate: LocalDate,
      status: String,
      deactivateAccount: Boolean,
      notes: Option[String],
      initiatedBy: Option[UUID],
      initiatedByName: Option[String],
      completedBy: Option[UUID],
      completedByName: Option[String],
      completedAt: Option[Instant],
      createdAt: Instant
  )

  private def loadWorkflowsWhere(whereFrag: Fragment, tenantId: UUID): ConnectionIO[List[OffboardingWorkflowRow]] =
    for {
      headers <- (fr"""select w.id, w.employment_record_id, w.effective_date, w.status, w.deactivate_account,
                              w.notes, w.initiated_by, ini.display_name, w.completed_by, cmp.display_name,
                              w.completed_at, w.created_at
                       from offboarding_workflows w
                       left join users ini on ini.id = w.initiated_by and ini.tenant_id = w.tenant_id
                       left join users cmp on cmp.id = w.completed_by and cmp.tenant_id = w.tenant_id
                       where""" ++ whereFrag ++ fr"order by w.created_at desc")
        .query[WorkflowHeader]
        .to[List]
      itemsByWf <- headers.map(_.id).toNel match {
        case None => Map.empty[UUID, List[OffboardingItemRow]].pure[ConnectionIO]
        case Some(wfIds) =>
          (fr"""select i.id, i.workflow_id, i.kind, i.title,
                       i.target_asset_id, a.title,
                       i.target_task_id, t.title,
                       i.sort_order, i.completed, i.completed_by, u.display_name, i.completed_at, i.created_at
                from offboarding_items i
                left join assets a on a.id = i.target_asset_id and a.tenant_id = $tenantId
                left join tasks t on t.id = i.target_task_id and t.tenant_id = $tenantId
                left join users u on u.id = i.completed_by and u.tenant_id = $tenantId
                where i.tenant_id = $tenantId and""" ++ Fragments.in(fr"i.workflow_id", wfIds) ++
            fr"order by i.sort_order asc, i.created_at asc")
            .query[OffboardingItemRow]
            .to[List]
            .map(_.groupBy(_.workflowId))
      }
    } yield headers.map { h =>
      OffboardingWorkflowRow(
        h.id,
        h.employmentRecordId,
        h.effectiveDate,
        h.status,
        h.deactivateAccount,
        h.notes,
        h.initiatedBy,
        h.initiatedByName,
        h.completedBy,
        h.completedByName,
        h.completedAt,
        h.createdAt,
        itemsByWf.getOrElse(h.id, Nil)
      )
    }

  def listOffboarding(personId: UUID, tenantId: UUID): ConnectionIO[List[OffboardingWorkflowRow]] =
    loadWorkflowsWhere(fr"w.employment_record_id = $personId and w.tenant_id = $tenantId", tenantId)

  def findOffboarding(personId: UUID, wfId: UUID, tenantId: UUID): ConnectionIO[Option[OffboardingWorkflowRow]] =
    loadWorkflowsWhere(fr"w.id = $wfId and w.employment_record_id = $personId and w.tenant_id = $tenantId", tenantId)
      .map(_.headOption)

  def initiateOffboarding(
      tenantId: UUID,
      person: Person,
      effectiveDate: LocalDate,
      deactivateAccount: Boolean,
      notes: Option[String],
      customTitles: List[String],
      actorId: UUID
  ): ConnectionIO[OffboardingWorkflowRow] =
    for {
      assets <- assetsInCustodyOf(person, tenantId)
      tasks <- openTasksFor(person.id, tenantId)
      drafts = PeopleService.buildOffboardingChecklist(
        person.name,
        person.userId.isDefined,
        assets,
        tasks,
        customTitles
      )
      cleanNotes = notes.map(_.trim).filter(_.nonEmpty)
      wfId <-
        sql"""insert into offboarding_workflows (
                tenant_id, employment_record_id, effective_date, status, deactivate_account, notes, initiated_by
              ) values (
                $tenantId, ${person.id}, $effectiveDate, 'in_progress', $deactivateAccount, $cleanNotes, $actorId
              ) returning id""".query[UUID].unique
      _ <- drafts.zipWithIndex.traverse_ { case (d, idx) =>
        sql"""insert into offboarding_items (
                tenant_id, workflow_id, kind, title, target_asset_id, target_task_id, sort_order
              ) values (
                $tenantId, $wfId, ${d.kind}, ${d.title}, ${d.targetAssetId}, ${d.targetTaskId}, $idx
              )""".update.run.void
      }
      _ <-
        sql"""update employment_records
              set status = 'offboarding'
              where id = ${person.id} and tenant_id = $tenantId and deleted_at is null and status = 'active'""".update.run
      wf <- findOffboarding(person.id, wfId, tenantId).map(_.get)
    } yield wf

  def addOffboardingItem(
      tenantId: UUID,
      personId: UUID,
      wfId: UUID,
      kind: String,
      title: String
  ): ConnectionIO[Option[OffboardingWorkflowRow]] =
    findOffboarding(personId, wfId, tenantId).flatMap {
      case None => Option.empty[OffboardingWorkflowRow].pure[ConnectionIO]
      case Some(wf) if wf.status != "in_progress" => Option.empty[OffboardingWorkflowRow].pure[ConnectionIO]
      case Some(wf) =>
        val nextSort = wf.items.map(_.sortOrder).maxOption.getOrElse(-1) + 1
        for {
          _ <-
            sql"""insert into offboarding_items (tenant_id, workflow_id, kind, title, sort_order)
                  values ($tenantId, $wfId, $kind, ${title.trim}, $nextSort)""".update.run
          updated <- findOffboarding(personId, wfId, tenantId)
        } yield updated
    }

  def setOffboardingItemCompleted(
      tenantId: UUID,
      person: Person,
      wfId: UUID,
      itemId: UUID,
      completed: Boolean,
      actorId: UUID
  ): ConnectionIO[Option[OffboardingWorkflowRow]] =
    findOffboarding(person.id, wfId, tenantId).flatMap {
      case None => Option.empty[OffboardingWorkflowRow].pure[ConnectionIO]
      case Some(wf) =>
        wf.items.find(_.id == itemId) match {
          case None => Option.empty[OffboardingWorkflowRow].pure[ConnectionIO]
          case Some(item) =>
            val updItem =
              if (completed)
                sql"""update offboarding_items
                      set completed = true, completed_by = $actorId, completed_at = now()
                      where id = $itemId and workflow_id = $wfId and tenant_id = $tenantId""".update.run
              else
                sql"""update offboarding_items
                      set completed = false, completed_by = null, completed_at = null
                      where id = $itemId and workflow_id = $wfId and tenant_id = $tenantId""".update.run

            val sideEffect: ConnectionIO[Unit] =
              if (!completed) ().pure[ConnectionIO]
              else
                (item.kind, item.targetAssetId, item.targetTaskId) match {
                  case ("asset_return", Some(aid), _) =>
                    sql"""update assets
                          set custodian_person_id = null, custody_status = 'with_owner', updated_at = now()
                          where id = $aid and tenant_id = $tenantId and deleted_at is null""".update.run *>
                      sql"""insert into asset_custody_history (tenant_id, asset_id, custody_status, changed_by, note, custodian_person_id)
                            values ($tenantId, $aid, 'with_owner', $actorId, ${s"Returned during offboarding of ${person.name}"}, null)""".update.run.void
                  case ("task_handover", _, Some(tid)) =>
                    sql"""update tasks
                          set assignee_id = null
                          where id = $tid and tenant_id = $tenantId and assignee_id = ${person.id}
                            and status not in ('done', 'cancelled')""".update.run.void
                  case _ => ().pure[ConnectionIO]
                }

            updItem *> sideEffect *> findOffboarding(person.id, wfId, tenantId)
        }
    }

  def completeOffboarding(
      tenantId: UUID,
      person: Person,
      wf: OffboardingWorkflowRow,
      actorId: UUID
  ): ConnectionIO[OffboardingWorkflowRow] =
    for {
      _ <-
        sql"""update offboarding_workflows
              set status = 'completed', completed_by = $actorId, completed_at = now()
              where id = ${wf.id} and employment_record_id = ${person.id} and tenant_id = $tenantId""".update.run
      _ <-
        sql"""update employment_records
              set status = 'former',
                  end_date = coalesce(end_date, ${wf.effectiveDate})
              where id = ${person.id} and tenant_id = $tenantId and deleted_at is null""".update.run
      _ <- (person.userId, wf.deactivateAccount) match {
        case (Some(uid), true) =>
          sql"""update users
                set status = 'deactivated', updated_at = now()
                where id = $uid and tenant_id = $tenantId""".update.run *>
            sql"""update device_tokens
                  set active = false, revoked_at = now(), revoked_reason = 'offboarded'
                  where user_id = $uid and tenant_id = $tenantId and active = true""".update.run.void
        case _ => ().pure[ConnectionIO]
      }
      updated <- findOffboarding(person.id, wf.id, tenantId).map(_.get)
    } yield updated
}
