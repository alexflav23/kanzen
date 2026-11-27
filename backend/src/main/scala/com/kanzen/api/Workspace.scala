package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.calendar.{
  CalendarSync,
  CalendarSyncQueueRepo,
  CalendarSyncWorker,
  StubCalendarSync,
  WorkspaceCalendarMapRepo
}
import com.kanzen.inbox.GmailSendQueueRepo
import com.kanzen.workspace.{WorkspaceAuth, WorkspaceCrypto, WorkspaceRepo}
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.util.UUID

/** F44 / Issue #12 — Settings → Integrations → Workspace.
  *   - Encrypts service-account JSON credentials at rest via `WorkspaceCrypto` (`BackupCrypto` AES-256-GCM; raw keys
  *     never returned or logged).
  *   - Provisions/maps the 5 canonical operational mailboxes (`deliveries@`, `accounts@`, `house@`, `vendors@`,
  *     `concierge@`).
  *   - Exposes Gmail + Calendar queue health (`pending`, `retrying`, `dead_letter`, `failed` with `attempts`,
  *     `lastError`, `nextAttemptAt`) and operator recovery (`POST /api/workspace/queues/retry`).
  */
object Workspace {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class ConnectReq(
      domain: String,
      serviceAccountEmail: String,
      serviceAccountJson: String
  )

  final case class QueueItemView(
      id: UUID,
      queue: String, // "gmail" | "calendar"
      subjectId: UUID,
      op: String,
      status: String,
      attempts: Int,
      maxAttempts: Int,
      lastError: Option[String],
      nextAttemptAt: String,
      deadLetteredAt: Option[String]
  )

  final case class QueueSummary(
      pending: Long,
      retrying: Long,
      deadLetter: Long,
      failed: Long
  )

  final case class QueueHealthView(
      gmail: QueueSummary,
      calendar: QueueSummary,
      items: List[QueueItemView]
  )

  final case class StatusView(
      connected: Boolean,
      domain: Option[String],
      validated: Boolean,
      validationError: Option[String],
      calendarId: Option[String] = None,
      calendarDirection: Option[String] = None,
      encryptedAtRest: Boolean = false,
      keyVersion: Option[Int] = None,
      operationalMailboxes: List[String] = Nil,
      queues: Option[QueueHealthView] = None
  )

  final case class CalendarReq(googleCalendarId: String, direction: Option[String] = None)
  final case class RetryQueueReq(queue: Option[String] = None, itemId: Option[UUID] = None)
  final case class RetryQueueResult(gmailRetried: Int, calendarRetried: Int, queues: QueueHealthView)
  final case class ProvisionMailboxesResult(mailboxes: List[String])
  final case class CalendarSyncResult(
      pushed: Int,
      pulledUpserted: Int,
      pulledDeleted: Int,
      nextSyncToken: Option[String]
  )

  private val AllowedDirections = Set("push", "pull", "two_way")

  private def forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "Only the principal can manage integrations."))
  private def bad(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))

  private def summarize(m: Map[String, Long]): QueueSummary =
    QueueSummary(
      pending = m.getOrElse("pending", 0L),
      retrying = m.getOrElse("retrying", 0L),
      deadLetter = m.getOrElse("dead_letter", 0L),
      failed = m.getOrElse("failed", 0L)
    )

  private def loadQueueHealth(tenantId: UUID): doobie.ConnectionIO[QueueHealthView] =
    for {
      gc <- GmailSendQueueRepo.countsByStatus(tenantId)
      cc <- CalendarSyncQueueRepo.countsByStatus(tenantId)
      gi <- GmailSendQueueRepo.listAttentionItems(tenantId, 20)
      ci <- CalendarSyncQueueRepo.listAttentionItems(tenantId, 20)
    } yield {
      val gmailItems = gi.map { i =>
        QueueItemView(
          id = i.id,
          queue = "gmail",
          subjectId = i.messageId,
          op = "send",
          status = i.status,
          attempts = i.attempts,
          maxAttempts = i.maxAttempts,
          lastError = i.lastError,
          nextAttemptAt = i.nextAttemptAt.toString,
          deadLetteredAt = i.deadLetteredAt.map(_.toString)
        )
      }
      val calItems = ci.map { i =>
        QueueItemView(
          id = i.id,
          queue = "calendar",
          subjectId = i.eventId,
          op = i.op,
          status = i.status,
          attempts = i.attempts,
          maxAttempts = i.maxAttempts,
          lastError = i.lastError,
          nextAttemptAt = i.nextAttemptAt.toString,
          deadLetteredAt = i.deadLetteredAt.map(_.toString)
        )
      }
      QueueHealthView(
        gmail = summarize(gc),
        calendar = summarize(cc),
        items = gmailItems ++ calItems
      )
    }

  def status(xa: Transactor[IO], p: Principal): IO[Out[StatusView]] =
    (
      WorkspaceRepo.find(p.tenantId),
      WorkspaceCalendarMapRepo.find(p.tenantId),
      WorkspaceRepo.listOperationalMailboxes(p.tenantId),
      loadQueueHealth(p.tenantId)
    ).tupled.transact(xa).map {
      case (None, _, _, qh) =>
        Right(StatusView(connected = false, None, validated = false, None, queues = Some(qh)))
      case (Some(w), cal, mbs, qh) =>
        Right(
          StatusView(
            connected = true,
            domain = Some(w.domain),
            validated = w.validatedAt.isDefined,
            validationError = w.validationError,
            calendarId = cal.map(_.googleCalendarId),
            calendarDirection = cal.map(_.direction),
            encryptedAtRest = w.hasEncryptedCredentials,
            keyVersion = Some(w.keyVersion),
            operationalMailboxes = mbs,
            queues = Some(qh)
          )
        )
    }

  def queues(xa: Transactor[IO], p: Principal): IO[Out[QueueHealthView]] =
    if (p.role != "principal" && p.role != "manager") IO.pure(Left(forbidden))
    else loadQueueHealth(p.tenantId).transact(xa).map(Right(_))

  def retryQueues(xa: Transactor[IO], p: Principal, req: RetryQueueReq): IO[Out[RetryQueueResult]] =
    if (p.role != "principal")
      MutationBoundary
        .deny[ApiError, RetryQueueResult](
          p,
          "workspace.queues.retry",
          "workspace_queue",
          req.itemId,
          Json.obj("queue" -> req.queue.asJson, "itemId" -> req.itemId.asJson),
          forbidden
        )
        .transact(xa)
    else if (req.queue.exists(q => q != "gmail" && q != "calendar" && q != "all"))
      IO.pure(Left(bad("queue must be 'gmail', 'calendar', or 'all'")))
    else {
      val qTarget = req.queue.getOrElse("all")
      MutationBoundary
        .auditedResult(p, "workspace.queues.retry", "workspace_queue")(
          for {
            gRet <-
              if (qTarget == "gmail" || qTarget == "all") GmailSendQueueRepo.operatorRetry(p.tenantId, req.itemId)
              else 0.pure[doobie.ConnectionIO]
            cRet <-
              if (qTarget == "calendar" || qTarget == "all") CalendarSyncQueueRepo.operatorRetry(p.tenantId, req.itemId)
              else 0.pure[doobie.ConnectionIO]
            qh <- loadQueueHealth(p.tenantId)
          } yield RetryQueueResult(gRet, cRet, qh)
        )(
          targetIdOf = _ => req.itemId,
          detailOf = res =>
            Json.obj(
              "queue" -> qTarget.asJson,
              "gmailRetried" -> res.gmailRetried.asJson,
              "calendarRetried" -> res.calendarRetried.asJson
            )
        )
        .transact(xa)
        .map(Right(_))
    }

  def provisionMailboxes(xa: Transactor[IO], p: Principal): IO[Out[ProvisionMailboxesResult]] =
    if (p.role != "principal")
      MutationBoundary
        .deny[ApiError, ProvisionMailboxesResult](
          p,
          "workspace.mailboxes.provision",
          "mail_inbox",
          err = forbidden
        )
        .transact(xa)
    else
      WorkspaceRepo.find(p.tenantId).transact(xa).flatMap {
        case None => IO.pure(Left(bad("connect Google Workspace before provisioning operational mailboxes")))
        case Some(ws) =>
          MutationBoundary
            .auditedResult(p, "workspace.mailboxes.provision", "mail_inbox")(
              WorkspaceRepo.provisionOperationalMailboxes(p.tenantId, ws.domain, p.userId)
            )(
              targetIdOf = _ => Some(ws.id),
              detailOf = mbs => Json.obj("domain" -> ws.domain.asJson, "mailboxes" -> mbs.asJson)
            )
            .transact(xa)
            .map(mbs => Right(ProvisionMailboxesResult(mbs)))
      }

  def syncCalendar(xa: Transactor[IO], calSync: CalendarSync, p: Principal): IO[Out[CalendarSyncResult]] =
    if (p.role != "principal")
      MutationBoundary
        .deny[ApiError, CalendarSyncResult](p, "workspace.calendar.sync", "workspace_calendar_map", err = forbidden)
        .transact(xa)
    else
      WorkspaceCalendarMapRepo.find(p.tenantId).transact(xa).flatMap {
        case None => IO.pure(Left(bad("map a Google calendar before syncing")))
        case Some(_) =>
          (for {
            pushed <- CalendarSyncWorker.drainOnce(xa, calSync)
            pulled <- calSync.pull(p.tenantId)
            res <- MutationBoundary
              .audited(
                p,
                "workspace.calendar.sync",
                "workspace_calendar_map",
                None,
                Json.obj(
                  "pushed" -> pushed.asJson,
                  "pulledUpserted" -> pulled.upserted.asJson,
                  "pulledDeleted" -> pulled.deleted.asJson
                )
              )(
                CalendarSyncResult(pushed, pulled.upserted, pulled.deleted, pulled.nextSyncToken)
                  .pure[doobie.ConnectionIO]
              )
              .transact(xa)
          } yield Right(res): Out[CalendarSyncResult]).recover { case e =>
            Left(
              (
                StatusCode.BadGateway,
                ApiError(502, "calendar_sync_failed", Option(e.getMessage).getOrElse("sync failed"))
              )
            )
          }
      }

  def setCalendar(xa: Transactor[IO], p: Principal, req: CalendarReq): IO[Out[StatusView]] = {
    val dir = req.direction.getOrElse("two_way")
    if (p.role != "principal")
      MutationBoundary
        .deny[ApiError, StatusView](
          p,
          "workspace.calendar.set",
          "workspace_calendar_map",
          detail = Json.obj("googleCalendarId" -> req.googleCalendarId.asJson, "direction" -> dir.asJson),
          err = forbidden
        )
        .transact(xa)
    else if (req.googleCalendarId.trim.isEmpty) IO.pure(Left(bad("a Google calendar id is required")))
    else if (!AllowedDirections.contains(dir))
      IO.pure(Left(bad("direction must be one of: push, pull, two_way")))
    else
      WorkspaceRepo.find(p.tenantId).transact(xa).flatMap {
        case None =>
          IO.pure(Left(bad("connect Google Workspace before mapping a calendar")))
        case Some(_) =>
          MutationBoundary
            .audited(
              p,
              "workspace.calendar.set",
              "workspace_calendar_map",
              None,
              Json.obj("googleCalendarId" -> req.googleCalendarId.trim.asJson, "direction" -> dir.asJson)
            )(
              WorkspaceCalendarMapRepo
                .connect(p.tenantId, "all", req.googleCalendarId.trim, dir, p.userId)
            )
            .transact(xa) *> status(xa, p)
      }
  }

  def connect(
      xa: Transactor[IO],
      wsAuth: WorkspaceAuth,
      p: Principal,
      req: ConnectReq,
      cryptoSecret: String = WorkspaceCrypto.resolveSecret()
  ): IO[Out[StatusView]] =
    if (p.role != "principal")
      MutationBoundary
        .deny[ApiError, StatusView](
          p,
          "workspace.connect",
          "workspace_integration",
          detail = Json.obj(
            "domain" -> req.domain.asJson,
            "serviceAccountEmail" -> req.serviceAccountEmail.asJson,
            "serviceAccountJson" -> req.serviceAccountJson.asJson
          ),
          err = forbidden
        )
        .transact(xa)
    else if (req.domain.trim.isEmpty || !req.serviceAccountEmail.contains("@"))
      IO.pure(Left(bad("domain + a service-account email are required")))
    else if (!req.serviceAccountJson.contains("private_key") || !req.serviceAccountJson.contains("client_email"))
      IO.pure(Left(bad("that doesn't look like a service-account JSON key (missing private_key/client_email)")))
    else {
      val secretsRef = s"dev:workspace:${p.tenantId}"
      val encrypted = WorkspaceCrypto.encryptCredentials(req.serviceAccountJson, p.tenantId, cryptoSecret)
      val scopes = List(
        "https://www.googleapis.com/auth/gmail.readonly",
        "https://www.googleapis.com/auth/gmail.send",
        "https://www.googleapis.com/auth/calendar",
        "https://www.googleapis.com/auth/drive.readonly",
        "https://www.googleapis.com/auth/drive.file"
      )
      for {
        idAndMailboxes <- MutationBoundary
          .auditedResult(p, "workspace.connect", "workspace_integration")(
            for {
              id <- WorkspaceRepo.connect(
                p.tenantId,
                req.domain.trim,
                req.serviceAccountEmail.trim,
                secretsRef,
                scopes,
                p.userId,
                Some(encrypted)
              )
              mbs <- WorkspaceRepo.provisionOperationalMailboxes(p.tenantId, req.domain.trim, p.userId)
            } yield (id, mbs)
          )(
            targetIdOf = { case (id, _) => Some(id) },
            detailOf = { case (_, mbs) =>
              Json.obj(
                "domain" -> req.domain.trim.asJson,
                "serviceAccountEmail" -> req.serviceAccountEmail.trim.asJson,
                "secretsManagerRef" -> secretsRef.asJson,
                "operationalMailboxes" -> mbs.asJson,
                "serviceAccountJson" -> req.serviceAccountJson.asJson
              )
            }
          )
          .transact(xa)
        (id, _) = idAndMailboxes
        probe <- wsAuth.tokenFor(p.tenantId, p.email, List("openid")).attempt
        _ <- probe match {
          case Right(_) => WorkspaceRepo.setValidated(id, p.tenantId).transact(xa)
          case Left(e) =>
            WorkspaceRepo
              .setValidationError(id, Option(e.getMessage).getOrElse("validation failed"), p.tenantId)
              .transact(xa)
        }
        st <- status(xa, p)
      } yield st
    }

  private val err = statusCode.and(jsonBody[ApiError])

  val statusEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), StatusView, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "workspace")
      .errorOut(err)
      .out(jsonBody[StatusView])
      .summary("This tenant's Google Workspace connection & queue status (F44/#12)")

  val connectEndpoint: Endpoint[String, ConnectReq, (StatusCode, ApiError), StatusView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "workspace" / "connect")
      .in(jsonBody[ConnectReq])
      .errorOut(err)
      .out(jsonBody[StatusView])
      .summary("Connect a Google Workspace service account (encrypts credentials at rest & provisions mailboxes)")

  val calendarEndpoint: Endpoint[String, CalendarReq, (StatusCode, ApiError), StatusView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "workspace" / "calendar")
      .in(jsonBody[CalendarReq])
      .errorOut(err)
      .out(jsonBody[StatusView])
      .summary("Map a Google calendar for this tenant (F07 Path B / #12; principal-only)")

  val queuesEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), QueueHealthView, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "workspace" / "queues")
      .errorOut(err)
      .out(jsonBody[QueueHealthView])
      .summary("Gmail send & Google Calendar sync queue health (pending, retrying, dead_letter)")

  val retryQueuesEndpoint: Endpoint[String, RetryQueueReq, (StatusCode, ApiError), RetryQueueResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "workspace" / "queues" / "retry")
      .in(jsonBody[RetryQueueReq])
      .errorOut(err)
      .out(jsonBody[RetryQueueResult])
      .summary("Operator retry for retrying/dead-lettered/failed Gmail or Calendar queue items (#12)")

  val provisionMailboxesEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), ProvisionMailboxesResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "workspace" / "mailboxes" / "provision")
      .errorOut(err)
      .out(jsonBody[ProvisionMailboxesResult])
      .summary("Provision or map the 5 canonical operational mailboxes (#12)")

  val syncCalendarEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), CalendarSyncResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "workspace" / "calendar" / "sync")
      .errorOut(err)
      .out(jsonBody[CalendarSyncResult])
      .summary("Trigger bidirectional Google Calendar push & incremental pull (#12)")

  def serverEndpoints(
      a: Auth,
      xa: Transactor[IO],
      wsAuth: WorkspaceAuth,
      calSyncOpt: Option[CalendarSync] = None,
      cryptoSecret: String = WorkspaceCrypto.resolveSecret()
  ): List[ServerEndpoint[Any, IO]] = {
    val calSync = calSyncOpt.getOrElse(new StubCalendarSync(wsAuth))
    List(
      statusEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => status(xa, p)),
      connectEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => (r: ConnectReq) => connect(xa, wsAuth, p, r, cryptoSecret)),
      calendarEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CalendarReq) => setCalendar(xa, p, r)),
      queuesEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => queues(xa, p)),
      retryQueuesEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => (r: RetryQueueReq) => retryQueues(xa, p, r)),
      provisionMailboxesEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => (_: Unit) => provisionMailboxes(xa, p)),
      syncCalendarEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => (_: Unit) => syncCalendar(xa, calSync, p))
    )
  }

  val endpoints: List[AnyEndpoint] = List(
    statusEndpoint,
    connectEndpoint,
    calendarEndpoint,
    queuesEndpoint,
    retryQueuesEndpoint,
    provisionMailboxesEndpoint,
    syncCalendarEndpoint
  )
}
