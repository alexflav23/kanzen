package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.{AuditRepo, MutationBoundary}
import com.kanzen.auth.{Auth, DevAuth, Principal}
import com.kanzen.db.TestDb
import com.kanzen.identity.{Principals, UserRepo}
import com.kanzen.tenant.TenantRepo
import com.kanzen.workspace.StubWorkspaceAuth
import doobie.ConnectionIO
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.syntax._
import weaver.IOSuite

import java.util.UUID

/** Issue #4 — End-to-end PostgreSQL Testcontainers integration suite verifying:
  *   1. Centralized tenant-scoped audit logging across API mutations (`GET /api/audit` / `Audit.list`). 2. Secret &
  *      credential redaction before persistence in `audit_log_entries` and `event_outbox`. 3. Impersonation recording
  *      BOTH effective (`actorId`) and real (`realActorId`) principals. 4. Denied write attempts on sensitive endpoints
  *      recording `outcome = 'denied'`. 5. Transactional atomicity across domain row + `audit_log_entries` +
  *      `event_outbox` on commit and rollback.
  */
object AuditBoundaryIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private final case class TenantUsers(tid: UUID, admin: Principal, mgr: Principal, staff: Principal)

  private def setupTenantUsers(xa: Transactor[IO]): IO[TenantUsers] =
    for {
      tid <- TenantRepo.create(s"aud-${UUID.randomUUID().toString.take(8)}", "Audit Test Household").transact(xa)
      adminU <- UserRepo
        .createInTenant("Real Admin", s"admin-${tid.toString.take(8)}@audit.test", "principal", tid)
        .transact(xa)
      mgrU <- UserRepo
        .createInTenant("Estate Manager", s"mgr-${tid.toString.take(8)}@audit.test", "manager", tid)
        .transact(xa)
      staffU <- UserRepo
        .createInTenant("House Staff", s"staff-${tid.toString.take(8)}@audit.test", "staff", tid)
        .transact(xa)
    } yield TenantUsers(
      tid,
      Principal(adminU.id, adminU.id.toString, adminU.email, "principal", None, tid),
      Principal(mgrU.id, mgrU.id.toString, mgrU.email, "manager", None, tid),
      Principal(staffU.id, staffU.id.toString, staffU.email, "staff", None, tid)
    )

  test(
    "1 & 3 — impersonated mutations record BOTH effective actorId and realActorId and expose both on GET /api/audit"
  ) { xa =>
    for {
      tu <- setupTenantUsers(xa)
      dev <- DevAuth.generate("", "")

      // Admin starts impersonating Staff
      impRes <- Impersonate
        .start(xa, Some(dev), tu.admin, Impersonate.ImpersonateReq(tu.staff.email))
        .map(_.toOption.get)
      auth = Auth(dev.jwks, "", "", Principals.resolver(xa))
      actingAsStaff <- auth.securityLogic(impRes.token).map(_.toOption.get)

      // Perform real mutations while acting-as Staff
      proj <- Tasks
        .createProject(xa, actingAsStaff, Tasks.CreateProjectReq("Impersonated Project", None))
        .map(_.toOption.get)
      task <- Tasks
        .create(xa, actingAsStaff, Tasks.CreateTaskReq(proj.id, "Impersonated Task", None, None))
        .map(_.toOption.get)

      // Read back via Audit.list (wired to GET /api/audit and GET /api/admin/audit)
      entries <- Audit.list(xa, tu.admin, Some(50), None, None, None, None).map(_.toOption.get)
      projEntry = entries.find(e => e.action == "task_project.create" && e.targetId.contains(proj.id))
      taskEntry = entries.find(e => e.action == "task.create" && e.targetId.contains(task.id))
      startEntry = entries.find(e => e.action == "impersonate.start" && e.targetId.contains(tu.staff.userId))
    } yield expect.eql(tu.staff.userId, actingAsStaff.userId) and
      expect.eql(Some(tu.admin.userId), actingAsStaff.impersonatedBy) and
      expect.eql(tu.tid, actingAsStaff.tenantId) and
      expect(startEntry.exists(e => e.actorId.contains(tu.admin.userId) && e.realActorId.contains(tu.admin.userId))) and
      expect(
        projEntry.exists(e =>
          e.actorId.contains(tu.staff.userId) &&
            e.actorName.contains("House Staff") &&
            e.realActorId.contains(tu.admin.userId) &&
            e.realActorName.contains("Real Admin") &&
            e.outcome == "allow"
        )
      ) and
      expect(
        taskEntry.exists(e =>
          e.actorId.contains(tu.staff.userId) &&
            e.realActorId.contains(tu.admin.userId) &&
            e.outcome == "allow"
        )
      )
  }

  test("2 — sensitive secrets are masked to [REDACTED] in PostgreSQL audit_log_entries and event_outbox") { xa =>
    val saKey =
      """{"type":"service_account","client_email":"sa@proj.iam.gserviceaccount.com","private_key":"-----BEGIN PRIVATE KEY-----\nTOP_SECRET_RSA_KEY_MATERIAL\n-----END PRIVATE KEY-----\n"}"""
    val rawPushToken = "apns-super-secret-device-token-987654"
    for {
      tu <- setupTenantUsers(xa)
      ws = new StubWorkspaceAuth(xa)
      _ <- Workspace
        .connect(xa, ws, tu.admin, Workspace.ConnectReq("audit.test", "sa@proj.iam.gserviceaccount.com", saKey))
        .map(_.toOption.get)
      _ <- Notifications
        .registerDevice(xa, tu.admin, Notifications.DeviceReq("apns", rawPushToken))
        .map(_.toOption.get)
      targetId = UUID.randomUUID()
      _ <- MutationBoundary
        .audited(
          tu.admin,
          "custom.secret_probe",
          "vault",
          Some(targetId),
          detail = Json.obj(
            "label" -> "Visible Label".asJson,
            "credentials" -> Json.obj(
              "password" -> "my-raw-password-123".asJson,
              "iban" -> "GB82WEST12345698765432".asJson,
              "niNumber" -> "AB123456C".asJson
            )
          ),
          emitEvent = Some(
            (
              "vault.updated",
              None,
              Json.obj("label" -> "Visible Label".asJson, "refreshToken" -> "raw-refresh-tok-xyz".asJson)
            )
          )
        )(().pure[ConnectionIO])
        .transact(xa)

      auditDetails <- sql"select detail::text from audit_log_entries where tenant_id = ${tu.tid}"
        .query[String]
        .to[List]
        .transact(xa)
      outboxPayloads <- sql"select payload::text from event_outbox where tenant_id = ${tu.tid}"
        .query[String]
        .to[List]
        .transact(xa)
      combined = (auditDetails ++ outboxPayloads).mkString("\n")
    } yield expect(combined.contains("[REDACTED]")) and
      expect(combined.contains("Visible Label")) and
      expect(!combined.contains("TOP_SECRET_RSA_KEY_MATERIAL")) and
      expect(!combined.contains("BEGIN PRIVATE KEY")) and
      expect(!combined.contains(rawPushToken)) and
      expect(!combined.contains("my-raw-password-123")) and
      expect(!combined.contains("GB82WEST12345698765432")) and
      expect(!combined.contains("AB123456C")) and
      expect(!combined.contains("raw-refresh-tok-xyz"))
  }

  test("4 — denied write attempts on sensitive endpoints record outcome = 'denied' in the caller's tenant") { xa =>
    for {
      tu <- setupTenantUsers(xa)
      dev <- DevAuth.generate("", "")
      cat <- com.kanzen.asset.AssetRepo.createCategory("SensCat", None, tu.tid).transact(xa)
      asset <- com.kanzen.asset.AssetRepo
        .insert(
          tu.admin.userId,
          tu.tid,
          "Priceless Painting",
          None,
          cat,
          None,
          "unique",
          1,
          None,
          None,
          None,
          None,
          None,
          Json.obj()
        )
        .transact(xa)
      bigExp <- Expenses
        .submit(
          xa,
          tu.mgr,
          Expenses.SubmitReq(Some("Sotheby's"), None, 500000L, "GBP", None, None, None, None, None)
        )
        .map(_.toOption.get)

      // Trigger denied writes across sensitive surfaces
      dSub <- Expenses.submit(
        xa,
        tu.staff,
        Expenses.SubmitReq(Some("Unauthorized"), None, 1000L, "GBP", None, None, None, None, None)
      )
      dImp <- Impersonate.start(xa, Some(dev), tu.staff, Impersonate.ImpersonateReq(tu.admin.email))
      dRole <- Roles.setRule(xa, tu.mgr, Roles.SetRuleReq("staff", "asset", None, "admin"))
      dRbac <- RbacAdmin.createSet(xa, tu.mgr, RbacAdmin.SetReq("escalate", None))
      dBkp <- Backup.export(xa, tu.mgr)
      dVal <- Valuations.record(xa, tu.mgr, asset.id, Valuations.RecordReq("market", 1000000L, "GBP", None))
      dIns <- Provenance.setInsurance(
        xa,
        tu.mgr,
        asset.id,
        Provenance.SetInsuranceReq(insured = true, Some("POL-1"), Some("Chubb"), Some(1000000L), None)
      )
      dLed <- Ledger.createAccount(xa, tu.mgr, Ledger.AccountReq("1000", "Cash", "asset", "GBP"))
      dWlt <- Wealth.createEntity(xa, tu.mgr, Wealth.CreateEntityReq("Trust", "trust", None, None, None))
      dExp <- Expenses.approve(xa, tu.mgr, bigExp.id)

      entries <- Audit.list(xa, tu.admin, Some(100), None, None, None, None).map(_.toOption.get)
      deniedActions = entries.filter(_.outcome == "denied").map(_.action).toSet
    } yield expect(dSub.left.exists(_._1.code == 403)) and
      expect(dImp.left.exists(_._1.code == 403)) and
      expect(dRole.left.exists(_._1.code == 403)) and
      expect(dRbac.left.exists(_._1.code == 403)) and
      expect(dBkp.left.exists(_._1.code == 403)) and
      expect(dVal.left.exists(_._1.code == 403)) and
      expect(dIns.left.exists(_._1.code == 403)) and
      expect(dLed.left.exists(_._1.code == 403)) and
      expect(dWlt.left.exists(_._1.code == 403)) and
      expect(dExp.left.exists(_._1.code == 403)) and
      expect(
        Set(
          "impersonate.start",
          "permission.set",
          "rbac.set.create",
          "backup.export",
          "asset.valuation.record",
          "asset.set_insurance",
          "ledger.account.create",
          "wealth.entity.create",
          "expense.approve"
        ).subsetOf(deniedActions)
      )
  }

  test(
    "5 — transactional atomicity: rollback aborts domain write + audit row + outbox event; commit persists all three"
  ) { xa =>
    val boomId = UUID.randomUUID()
    val okId = UUID.randomUUID()
    for {
      tu <- setupTenantUsers(xa)

      // Failing transaction: inserts a task, writes audit + outbox via MutationBoundary, then fails before commit
      failed <- (for {
        _ <- MutationBoundary.audited(
          tu.admin,
          "atomic.rollback_probe",
          "task",
          Some(boomId),
          Json.obj("probe" -> "rollback".asJson),
          emitEvent = Some(("task.rollback_probe", None, Json.obj("probe" -> "rollback".asJson)))
        )(
          sql"insert into tasks (id, tenant_id, title, status) values ($boomId, ${tu.tid}, 'Rollback Task', 'todo')".update.run
        )
        _ <- doobie.free.connection.raiseError[Unit](new RuntimeException("simulated downstream failure"))
      } yield ()).transact(xa).attempt

      taskAfterFail <- sql"select count(*) from tasks where id = $boomId".query[Long].unique.transact(xa)
      auditAfterFail <-
        sql"select count(*) from audit_log_entries where tenant_id = ${tu.tid} and action = 'atomic.rollback_probe'"
          .query[Long]
          .unique
          .transact(xa)
      outboxAfterFail <-
        sql"select count(*) from event_outbox where tenant_id = ${tu.tid} and event_type = 'task.rollback_probe'"
          .query[Long]
          .unique
          .transact(xa)

      // Succeeding transaction: all three commit atomically with tenant_id = tu.tid
      _ <- MutationBoundary
        .audited(
          tu.admin,
          "atomic.commit_probe",
          "task",
          Some(okId),
          Json.obj("probe" -> "commit".asJson),
          emitEvent = Some(("task.commit_probe", None, Json.obj("probe" -> "commit".asJson))),
          correlationId = Some("corr-123")
        )(
          sql"insert into tasks (id, tenant_id, title, status) values ($okId, ${tu.tid}, 'Committed Task', 'todo')".update.run
        )
        .transact(xa)

      taskAfterOk <-
        sql"select count(*) from tasks where id = $okId and tenant_id = ${tu.tid}".query[Long].unique.transact(xa)
      auditAfterOk <- AuditRepo.forTarget("task", okId, 10, tu.tid).transact(xa)
      outboxAfterOk <-
        sql"select count(*) from event_outbox where tenant_id = ${tu.tid} and aggregate_id = $okId and event_type = 'task.commit_probe'"
          .query[Long]
          .unique
          .transact(xa)
    } yield expect(failed.isLeft) and
      expect.eql(0L, taskAfterFail) and
      expect.eql(0L, auditAfterFail) and
      expect.eql(0L, outboxAfterFail) and
      expect.eql(1L, taskAfterOk) and
      expect.eql(1, auditAfterOk.size) and
      expect(auditAfterOk.head.correlationId.contains("corr-123")) and
      expect.eql(1L, outboxAfterOk)
  }
}
