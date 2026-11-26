package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.asset.{AssetEvent, AssetEventRepo, AssetRepo}
import com.kanzen.audit.MutationBoundary
import com.kanzen.events.Events
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import io.circe.Json
import io.circe.syntax._
import doobie.ConnectionIO
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.generic.auto._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.util.UUID

/** F19 — asset lifecycle events + timeline + lifetime-cost rollup, strictly tenant-scoped. */
object AssetEvents {
  private type Out[A] = Either[(StatusCode, ApiError), A]
  private val TYPES = Set(
    "acquired",
    "serviced",
    "cleaned",
    "repaired",
    "moved",
    "appraised",
    "sold",
    "gifted",
    "lost",
    "stolen",
    "lent",
    "returned",
    "inspected",
    "restored",
    "note"
  )

  final case class EventView(
      id: UUID,
      eventType: String,
      occurredAt: String,
      costMinor: Option[Long],
      currency: Option[String],
      note: Option[String],
      party: Option[String]
  )
  final case class Timeline(events: List[EventView], lifetimeCostMinor: Long)
  final case class LogReq(
      eventType: String,
      costMinor: Option[Long],
      currency: Option[String],
      note: Option[String],
      party: Option[String] = None,
      occurredAt: Option[String] = None
  )

  private val CLOSING = Set("sold", "gifted", "lost", "stolen")

  private def view(e: AssetEvent): EventView =
    EventView(e.id, e.eventType, e.occurredAt, e.costMinor, e.currency, e.note, e.party)

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to asset events"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "No such asset."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))

  def timeline(xa: Transactor[IO], p: Principal, assetId: UUID): IO[Out[Timeline]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exists <- AssetRepo.exists(assetId, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("asset:view"))) (Left(forbidden): Out[Timeline]).pure[ConnectionIO]
        else if (!exists) (Left(notFound): Out[Timeline]).pure[ConnectionIO]
        else
          for {
            events <- AssetEventRepo.timeline(assetId, p.tenantId)
            cost <- AssetEventRepo.lifetimeCostMinor(assetId, p.tenantId)
          } yield Right(Timeline(events.map(view), cost)): Out[Timeline]
    } yield res
    tx.transact(xa)
  }

  def log(xa: Transactor[IO], p: Principal, assetId: UUID, req: LogReq): IO[Out[EventView]] = {
    if (!TYPES.contains(req.eventType)) IO.pure(Left(badReq(s"type must be one of ${TYPES.mkString(", ")}")))
    else {
      val detail = Json.obj("cost" -> req.costMinor.asJson, "party" -> req.party.asJson, "note" -> req.note.asJson)
      val evPayload = Json.obj(
        "kind" -> req.eventType.asJson,
        "cost" -> req.costMinor.asJson,
        "party" -> req.party.asJson,
        "note" -> req.note.asJson
      )
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        exists <- AssetRepo.exists(assetId, p.tenantId)
        res <-
          if (!authz.can(Actions.byKey("asset_event:create")))
            MutationBoundary.deny[ApiError, EventView](
              p,
              s"asset.${req.eventType}",
              "asset",
              Some(assetId),
              detail,
              forbidden
            )
          else if (!exists) (Left(notFound): Out[EventView]).pure[ConnectionIO]
          else
            MutationBoundary
              .audited(
                p,
                s"asset.${req.eventType}",
                "asset",
                Some(assetId),
                detail,
                emitEvent = Some((Events.Asset.EventLogged, None, evPayload))
              )(
                for {
                  e <- AssetEventRepo.add(
                    assetId,
                    req.eventType,
                    req.costMinor,
                    req.currency,
                    req.note,
                    req.party,
                    req.occurredAt,
                    p.tenantId
                  )
                  _ <-
                    if (CLOSING(req.eventType)) AssetRepo.setOwnershipStatus(assetId, req.eventType, p.tenantId)
                    else 0.pure[ConnectionIO]
                } yield view(e)
              )
              .map(Right(_): Out[EventView])
      } yield res
      tx.transact(xa)
    }
  }

  private val err = statusCode.and(jsonBody[ApiError])

  val timelineEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), Timeline, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "assets" / path[UUID]("id") / "events")
      .errorOut(err)
      .out(jsonBody[Timeline])
      .summary("An asset's lifecycle timeline + lifetime cost")

  val logEndpoint: Endpoint[String, (UUID, LogReq), (StatusCode, ApiError), EventView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "assets" / path[UUID]("id") / "events")
      .in(jsonBody[LogReq])
      .errorOut(err)
      .out(jsonBody[EventView])
      .summary("Log a lifecycle event (Manager/maintenance+)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    timelineEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => timeline(xa, p, id)),
    logEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => log(xa, p, id, r) })
  )

  val endpoints: List[AnyEndpoint] = List(timelineEndpoint, logEndpoint)
}
