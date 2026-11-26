package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.calendar.WorkspaceCalendarMapRepo
import com.kanzen.workspace.{WorkspaceAuth, WorkspaceRepo}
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

/** F44 — Settings → Integrations → Workspace. Tenant-scoped + principal-only, with centralized transactional audit
  * logging and automatic `SensitiveRedactor` masking of `serviceAccountJson`.
  */
object Workspace {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class ConnectReq(domain: String, serviceAccountEmail: String, serviceAccountJson: String)
  final case class StatusView(
      connected: Boolean,
      domain: Option[String],
      validated: Boolean,
      validationError: Option[String],
      calendarId: Option[String] = None
  )
  final case class CalendarReq(googleCalendarId: String)

  private def forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "Only the principal can manage integrations."))
  private def bad(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))

  def status(xa: Transactor[IO], p: Principal): IO[Out[StatusView]] =
    (WorkspaceRepo.find(p.tenantId), WorkspaceCalendarMapRepo.find(p.tenantId)).tupled.transact(xa).map {
      case (None, _) => Right(StatusView(connected = false, None, validated = false, None))
      case (Some(w), cal) =>
        Right(
          StatusView(
            connected = true,
            Some(w.domain),
            w.validatedAt.isDefined,
            w.validationError,
            cal.map(_.googleCalendarId)
          )
        )
    }

  def setCalendar(xa: Transactor[IO], p: Principal, req: CalendarReq): IO[Out[StatusView]] =
    if (p.role != "principal")
      MutationBoundary
        .deny[ApiError, StatusView](
          p,
          "workspace.calendar.set",
          "workspace_calendar_map",
          detail = Json.obj("googleCalendarId" -> req.googleCalendarId.asJson),
          err = forbidden
        )
        .transact(xa)
    else if (req.googleCalendarId.trim.isEmpty) IO.pure(Left(bad("a Google calendar id is required")))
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
              Json.obj("googleCalendarId" -> req.googleCalendarId.trim.asJson)
            )(
              WorkspaceCalendarMapRepo
                .connect(p.tenantId, "all", req.googleCalendarId.trim, "push", p.userId)
            )
            .transact(xa) *> status(xa, p)
      }

  def connect(xa: Transactor[IO], wsAuth: WorkspaceAuth, p: Principal, req: ConnectReq): IO[Out[StatusView]] =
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
      val scopes = List("https://www.googleapis.com/auth/gmail.send", "https://www.googleapis.com/auth/calendar")
      for {
        id <- MutationBoundary
          .auditedResult(p, "workspace.connect", "workspace_integration")(
            WorkspaceRepo
              .connect(p.tenantId, req.domain.trim, req.serviceAccountEmail.trim, secretsRef, scopes, p.userId)
          )(
            targetIdOf = id => Some(id),
            detailOf = _ =>
              Json.obj(
                "domain" -> req.domain.trim.asJson,
                "serviceAccountEmail" -> req.serviceAccountEmail.trim.asJson,
                "secretsManagerRef" -> secretsRef.asJson,
                "serviceAccountJson" -> req.serviceAccountJson.asJson
              )
          )
          .transact(xa)
        probe <- wsAuth.tokenFor(p.tenantId, p.email, List("openid")).attempt
        _ <- probe match {
          case Right(_) => WorkspaceRepo.setValidated(id, p.tenantId).transact(xa)
          case Left(e) => WorkspaceRepo.setValidationError(id, e.getMessage, p.tenantId).transact(xa)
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
      .summary("This tenant's Google Workspace connection status (F44)")

  val connectEndpoint: Endpoint[String, ConnectReq, (StatusCode, ApiError), StatusView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "workspace" / "connect")
      .in(jsonBody[ConnectReq])
      .errorOut(err)
      .out(jsonBody[StatusView])
      .summary("Connect a Google Workspace service account (principal-only; stores only the secret ref)")

  val calendarEndpoint: Endpoint[String, CalendarReq, (StatusCode, ApiError), StatusView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "workspace" / "calendar")
      .in(jsonBody[CalendarReq])
      .errorOut(err)
      .out(jsonBody[StatusView])
      .summary("Map a Google calendar for this tenant (F07 Path B; principal-only, requires Workspace connected)")

  def serverEndpoints(a: Auth, xa: Transactor[IO], wsAuth: WorkspaceAuth): List[ServerEndpoint[Any, IO]] = List(
    statusEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => status(xa, p)),
    connectEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: ConnectReq) => connect(xa, wsAuth, p, r)),
    calendarEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CalendarReq) => setCalendar(xa, p, r))
  )

  val endpoints: List[AnyEndpoint] = List(statusEndpoint, connectEndpoint, calendarEndpoint)
}
