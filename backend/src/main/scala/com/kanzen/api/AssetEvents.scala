package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.asset.{AssetEvent, AssetEventRepo, AssetRepo}
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.docs.{Document, DocumentRepo}
import com.kanzen.events.Events
import com.kanzen.property.PropertyRepo
import com.kanzen.s3.ObjectStore
import doobie.ConnectionIO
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

/** F19 / Issue #28 — asset lifecycle events + timeline + lifetime-cost rollup + privacy-filtered per-event document
  * attachments (`target_type = 'asset_event'`), strictly tenant-scoped.
  */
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
      party: Option[String],
      documents: List[Documents.LinkedDoc] = Nil
  )
  final case class Timeline(events: List[EventView], lifetimeCostMinor: Long)
  final case class LogReq(
      eventType: String,
      costMinor: Option[Long],
      currency: Option[String],
      note: Option[String],
      party: Option[String] = None,
      occurredAt: Option[String] = None,
      documentIds: Option[List[UUID]] = None
  )

  private val CLOSING = Set("sold", "gifted", "lost", "stolen")

  private def view(e: AssetEvent, docs: List[Documents.LinkedDoc] = Nil): EventView =
    EventView(e.id, e.eventType, e.occurredAt, e.costMinor, e.currency, e.note, e.party, docs)

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to asset events"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "No such asset."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))

  def timeline(
      xa: Transactor[IO],
      p: Principal,
      assetId: UUID,
      storeOpt: Option[ObjectStore] = None
  ): IO[Out[Timeline]] = {
    val tx: ConnectionIO[Out[(List[AssetEvent], Long, Map[UUID, List[(Document, Option[String])]])]] = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exists <- AssetRepo.exists(assetId, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("asset:view")))
          (Left(forbidden): Out[(List[AssetEvent], Long, Map[UUID, List[(Document, Option[String])]])])
            .pure[ConnectionIO]
        else if (!exists)
          (Left(notFound): Out[(List[AssetEvent], Long, Map[UUID, List[(Document, Option[String])]])])
            .pure[ConnectionIO]
        else
          for {
            scopedProps <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
            events <- AssetEventRepo.timeline(assetId, p.tenantId)
            cost <- AssetEventRepo.lifetimeCostMinor(assetId, p.tenantId)
            rawDocsByEv <-
              if (authz.can(Actions.byKey("document:view")))
                DocumentRepo.documentsForTargets("asset_event", events.map(_.id), p.tenantId)
              else Map.empty[UUID, List[(Document, Option[String])]].pure[ConnectionIO]
            filteredByEv = rawDocsByEv.view.mapValues { list =>
              list.filter { case (d, _) => DocumentRepo.canAccessDocument(p, authz, scopedProps, d) }
            }.toMap
          } yield Right((events, cost, filteredByEv))
    } yield res

    tx.transact(xa).flatMap {
      case Left(err) => IO.pure(Left(err))
      case Right((events, cost, docsByEv)) =>
        storeOpt match {
          case None =>
            val placeholderDocsByEv = docsByEv.view.mapValues { list =>
              list.map { case (d, role) =>
                Documents.LinkedDoc(
                  id = d.id,
                  name = d.name,
                  contentType = d.contentType,
                  sizeBytes = d.sizeBytes,
                  url = s"/api/documents/${d.id}/download",
                  expiresInSeconds = 300,
                  role = role,
                  visibility = d.visibility,
                  category = d.category,
                  thumbStatus = d.thumbStatus
                )
              }
            }.toMap
            IO.pure(Right(Timeline(events.map(e => view(e, placeholderDocsByEv.getOrElse(e.id, Nil))), cost)))
          case Some(store) =>
            events
              .traverse { e =>
                docsByEv
                  .getOrElse(e.id, Nil)
                  .traverse { case (d, role) => Documents.toLinkedDoc(store, d, role) }
                  .map(linked => view(e, linked.flatten))
              }
              .map(evs => Right(Timeline(evs, cost)): Out[Timeline])
        }
    }
  }

  def log(
      xa: Transactor[IO],
      p: Principal,
      assetId: UUID,
      req: LogReq,
      storeOpt: Option[ObjectStore] = None
  ): IO[Out[EventView]] = {
    if (!TYPES.contains(req.eventType)) IO.pure(Left(badReq(s"type must be one of ${TYPES.mkString(", ")}")))
    else {
      val docIds = req.documentIds.getOrElse(Nil).distinct
      val detail = Json.obj(
        "cost" -> req.costMinor.asJson,
        "party" -> req.party.asJson,
        "note" -> req.note.asJson,
        "documentIds" -> docIds.asJson
      )
      val evPayload = Json.obj(
        "kind" -> req.eventType.asJson,
        "cost" -> req.costMinor.asJson,
        "party" -> req.party.asJson,
        "note" -> req.note.asJson
      )
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        scopedProps <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
        exists <- AssetRepo.exists(assetId, p.tenantId)
        resolvedDocs <- docIds.traverse(did => DocumentRepo.find(did, p.tenantId))
        allDocsValid = resolvedDocs.forall(_.exists(d => DocumentRepo.canAccessDocument(p, authz, scopedProps, d)))
        res <-
          if (!authz.can(Actions.byKey("asset_event:create")))
            MutationBoundary.deny[ApiError, (AssetEvent, List[Document])](
              p,
              s"asset.${req.eventType}",
              "asset",
              Some(assetId),
              detail,
              forbidden
            )
          else if (!exists) (Left(notFound): Out[(AssetEvent, List[Document])]).pure[ConnectionIO]
          else if (!allDocsValid)
            (Left(badReq("one or more documentIds not found or inaccessible")): Out[(AssetEvent, List[Document])])
              .pure[ConnectionIO]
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
                  _ <- docIds.traverse_(did =>
                    DocumentRepo.link(did, "asset_event", e.id, Some("evidence"), p.tenantId)
                  )
                  _ <-
                    if (CLOSING(req.eventType)) AssetRepo.setOwnershipStatus(assetId, req.eventType, p.tenantId)
                    else 0.pure[ConnectionIO]
                } yield (e, resolvedDocs.flatten)
              )
              .map(Right(_): Out[(AssetEvent, List[Document])])
      } yield res

      tx.transact(xa).flatMap {
        case Left(err) => IO.pure(Left(err))
        case Right((e, docs)) =>
          storeOpt match {
            case None => IO.pure(Right(view(e)))
            case Some(st) =>
              docs
                .traverse(d => Documents.toLinkedDoc(st, d, Some("evidence")))
                .map(ls => Right(view(e, ls.flatten)): Out[EventView])
          }
      }
    }
  }

  private val err = statusCode.and(jsonBody[ApiError])

  val timelineEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), Timeline, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "assets" / path[UUID]("id") / "events")
      .errorOut(err)
      .out(jsonBody[Timeline])
      .summary("An asset's lifecycle timeline + lifetime cost + privacy-filtered event documents")

  val logEndpoint: Endpoint[String, (UUID, LogReq), (StatusCode, ApiError), EventView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "assets" / path[UUID]("id") / "events")
      .in(jsonBody[LogReq])
      .errorOut(err)
      .out(jsonBody[EventView])
      .summary("Log a lifecycle event with optional attached documentIds (Manager/maintenance+)")

  def serverEndpoints(
      a: Auth,
      xa: Transactor[IO],
      storeOpt: Option[ObjectStore] = None
  ): List[ServerEndpoint[Any, IO]] = List(
    timelineEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => timeline(xa, p, id, storeOpt)),
    logEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => log(xa, p, id, r, storeOpt) })
  )

  val endpoints: List[AnyEndpoint] = List(timelineEndpoint, logEndpoint)
}
