package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.property.{Location, PropertyRepo}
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

/** F03 — the typed nested **location tree** under a property (rooms → areas → cabinets → shelves …). Reads need
  * property read + scope; writes need property write (Manager+; Staff can't edit locations — AC5). Enforces tree
  * integrity: a parent must be in the same property, no node may move under its own descendant (cycle), and a node with
  * live children can't be deleted (AC2/AC3). Strictly scoped to `p.tenantId`.
  */
object Locations {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class LocationView(
      id: UUID,
      parentId: Option[UUID],
      kind: String,
      name: String,
      floor: Option[String],
      area: Option[String],
      notes: Option[String]
  )
  final case class CreateReq(
      propertyId: UUID,
      parentId: Option[UUID],
      kind: String,
      name: String,
      floor: Option[String],
      area: Option[String],
      notes: Option[String]
  )
  final case class PatchReq(name: String, notes: Option[String], floor: Option[String], area: Option[String])
  final case class MoveReq(newParentId: Option[UUID])
  final case class DeletedResp(deleted: UUID)

  private def view(l: Location): LocationView =
    LocationView(l.id, l.parentId, l.kind, l.name, l.floor, l.area, l.notes)

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no write access to property"))
  private val notFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such property or location."))
  private val conflict: (StatusCode, ApiError) =
    (StatusCode.Conflict, ApiError(409, "archived", "Property is archived; new activity is blocked."))
  private def badReq(msg: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", msg))

  /** May this principal write to `propertyId`? 404 if the property isn't in their scope (no leak), 409 if archived
    * (read-only, AC8), 403 if visible but the role can't write (audited as denied), else Right.
    */
  private def authorizeWrite(
      p: Principal,
      propertyId: UUID,
      auditAction: String,
      targetId: Option[UUID]
  ): ConnectionIO[Out[Unit]] =
    for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      prop <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.find(_.id == propertyId))
      res <- prop match {
        case None => (Left(notFound): Out[Unit]).pure[ConnectionIO]
        case Some(pr) if pr.status == "archived" => (Left(conflict): Out[Unit]).pure[ConnectionIO]
        case Some(_) if !authz.can(Actions.byKey("property:edit")) =>
          MutationBoundary.deny[ApiError, Unit](
            p,
            auditAction,
            "location",
            targetId,
            Json.obj("propertyId" -> propertyId.asJson),
            forbidden
          )
        case Some(_) => (Right(()): Out[Unit]).pure[ConnectionIO]
      }
    } yield res

  private def descendantsOf(all: List[Location], rootId: UUID): Set[UUID] = {
    val childrenOf: Map[UUID, List[UUID]] = all.flatMap(l => l.parentId.map(_ -> l.id)).groupMap(_._1)(_._2)
    @annotation.tailrec
    def loop(frontier: List[UUID], acc: Set[UUID]): Set[UUID] = frontier match {
      case Nil => acc
      case h :: t => val kids = childrenOf.getOrElse(h, Nil); loop(kids ::: t, acc ++ kids)
    }
    loop(List(rootId), Set.empty)
  }

  private def reload(id: UUID, tenantId: UUID): ConnectionIO[Out[LocationView]] =
    PropertyRepo.findLocation(id, tenantId).map(_.map(view).toRight(notFound))

  // ---- handlers (public so tests exercise the real authz/integrity path) ----

  def tree(xa: Transactor[IO], p: Principal, propertyId: UUID): IO[Out[List[LocationView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      visible <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.exists(_.id == propertyId))
      res <- (authz.can(Actions.byKey("property:view")), visible) match {
        case (false, _) => (Left(forbidden): Out[List[LocationView]]).pure[ConnectionIO]
        case (true, false) => (Left(notFound): Out[List[LocationView]]).pure[ConnectionIO]
        case (true, true) =>
          PropertyRepo.locations(propertyId, p.tenantId).map(ls => Right(ls.map(view)): Out[List[LocationView]])
      }
    } yield res
    tx.transact(xa)
  }

  def create(xa: Transactor[IO], p: Principal, req: CreateReq): IO[Out[LocationView]] = {
    val tx = authorizeWrite(p, req.propertyId, "location.create", None).flatMap {
      case Left(e) => (Left(e): Out[LocationView]).pure[ConnectionIO]
      case Right(_) =>
        val parentOk: ConnectionIO[Boolean] = req.parentId match {
          case None => true.pure[ConnectionIO]
          case Some(pid) =>
            PropertyRepo.findLocation(pid, p.tenantId).map(_.exists(_.propertyId == req.propertyId))
        }
        parentOk.flatMap {
          case false =>
            (Left(badReq("parent must be a location in the same property")): Out[LocationView]).pure[ConnectionIO]
          case true =>
            MutationBoundary
              .auditedResult(p, "location.create", "location")(
                PropertyRepo
                  .insertLocation(
                    p.userId,
                    p.tenantId,
                    req.propertyId,
                    req.parentId,
                    req.kind,
                    req.name,
                    req.floor,
                    req.area,
                    req.notes
                  )
                  .map(view)
              )(
                targetIdOf = v => Some(v.id),
                detailOf = v =>
                  Json.obj(
                    "propertyId" -> req.propertyId.asJson,
                    "kind" -> v.kind.asJson,
                    "name" -> v.name.asJson
                  )
              )
              .map(Right(_): Out[LocationView])
        }
    }
    tx.transact(xa)
  }

  def patch(xa: Transactor[IO], p: Principal, id: UUID, req: PatchReq): IO[Out[LocationView]] = {
    val tx = PropertyRepo.findLocation(id, p.tenantId).flatMap {
      case None => (Left(notFound): Out[LocationView]).pure[ConnectionIO]
      case Some(loc) =>
        authorizeWrite(p, loc.propertyId, "location.patch", Some(id)).flatMap {
          case Left(e) => (Left(e): Out[LocationView]).pure[ConnectionIO]
          case Right(_) =>
            MutationBoundary.audited(
              p,
              "location.patch",
              "location",
              Some(id),
              Json.obj("name" -> req.name.asJson)
            )(
              PropertyRepo.renameLocation(id, req.name, req.notes, req.floor, req.area, p.tenantId) *> reload(
                id,
                p.tenantId
              )
            )
        }
    }
    tx.transact(xa)
  }

  def move(xa: Transactor[IO], p: Principal, id: UUID, req: MoveReq): IO[Out[LocationView]] = {
    val tx = PropertyRepo.findLocation(id, p.tenantId).flatMap {
      case None => (Left(notFound): Out[LocationView]).pure[ConnectionIO]
      case Some(loc) =>
        authorizeWrite(p, loc.propertyId, "location.move", Some(id)).flatMap {
          case Left(e) => (Left(e): Out[LocationView]).pure[ConnectionIO]
          case Right(_) =>
            req.newParentId match {
              case Some(np) if np == id =>
                (Left(badReq("a location cannot be its own parent")): Out[LocationView]).pure[ConnectionIO]
              case Some(np) =>
                PropertyRepo.locations(loc.propertyId, p.tenantId).flatMap { all =>
                  if (!all.exists(_.id == np))
                    (Left(badReq("new parent must be in the same property")): Out[LocationView]).pure[ConnectionIO]
                  else if (descendantsOf(all, id).contains(np))
                    (Left(badReq("cannot move a location under its own descendant")): Out[LocationView])
                      .pure[ConnectionIO]
                  else
                    MutationBoundary.audited(
                      p,
                      "location.move",
                      "location",
                      Some(id),
                      Json.obj("newParentId" -> np.asJson)
                    )(PropertyRepo.reparent(id, Some(np), p.tenantId) *> reload(id, p.tenantId))
                }
              case None =>
                MutationBoundary.audited(
                  p,
                  "location.move",
                  "location",
                  Some(id),
                  Json.obj("newParentId" -> Json.Null)
                )(PropertyRepo.reparent(id, None, p.tenantId) *> reload(id, p.tenantId))
            }
        }
    }
    tx.transact(xa)
  }

  def delete(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[DeletedResp]] = {
    val tx = PropertyRepo.findLocation(id, p.tenantId).flatMap {
      case None => (Left(notFound): Out[DeletedResp]).pure[ConnectionIO]
      case Some(loc) =>
        authorizeWrite(p, loc.propertyId, "location.delete", Some(id)).flatMap {
          case Left(e) => (Left(e): Out[DeletedResp]).pure[ConnectionIO]
          case Right(_) =>
            (PropertyRepo.childCount(id, p.tenantId), PropertyRepo.assetCountAtLocation(id, p.tenantId)).tupled
              .flatMap {
                case (kids, items) if kids > 0 || items > 0 =>
                  val parts = List(
                    Option.when(items > 0)(s"$items item(s)"),
                    Option.when(kids > 0)(s"$kids sub-location(s)")
                  ).flatten.mkString(" and ")
                  (Left(badReq(s"move $parts first")): Out[DeletedResp]).pure[ConnectionIO]
                case _ =>
                  MutationBoundary
                    .audited(p, "location.delete", "location", Some(id))(
                      PropertyRepo.softDeleteLocation(id, p.tenantId).as(DeletedResp(id))
                    )
                    .map(Right(_): Out[DeletedResp])
              }
        }
    }
    tx.transact(xa)
  }

  // ---- endpoints ----
  private val err = statusCode.and(jsonBody[ApiError])

  val treeEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), List[LocationView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "properties" / path[UUID]("id") / "locations")
      .errorOut(err)
      .out(jsonBody[List[LocationView]])
      .summary("The property's location tree (scoped)")

  val createEndpoint: Endpoint[String, CreateReq, (StatusCode, ApiError), LocationView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "locations")
      .in(jsonBody[CreateReq])
      .errorOut(err)
      .out(jsonBody[LocationView])
      .summary("Add a location to a property (Manager+)")

  val patchEndpoint: Endpoint[String, (UUID, PatchReq), (StatusCode, ApiError), LocationView, Any] =
    sttp.tapir.endpoint.patch
      .securityIn(auth.bearer[String]())
      .in("api" / "locations" / path[UUID]("id"))
      .in(jsonBody[PatchReq])
      .errorOut(err)
      .out(jsonBody[LocationView])
      .summary("Rename / edit a location (Manager+)")

  val moveEndpoint: Endpoint[String, (UUID, MoveReq), (StatusCode, ApiError), LocationView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "locations" / path[UUID]("id") / "move")
      .in(jsonBody[MoveReq])
      .errorOut(err)
      .out(jsonBody[LocationView])
      .summary("Reparent a location subtree (Manager+; cycle-safe)")

  val deleteEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), DeletedResp, Any] =
    sttp.tapir.endpoint.delete
      .securityIn(auth.bearer[String]())
      .in("api" / "locations" / path[UUID]("id"))
      .errorOut(err)
      .out(jsonBody[DeletedResp])
      .summary("Delete an empty location (Manager+; blocked if it has children)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    treeEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => tree(xa, p, id)),
    createEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateReq) => create(xa, p, r)),
    patchEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => patch(xa, p, id, r) }),
    moveEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => move(xa, p, id, r) }),
    deleteEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => delete(xa, p, id))
  )

  val endpoints: List[AnyEndpoint] = List(treeEndpoint, createEndpoint, patchEndpoint, moveEndpoint, deleteEndpoint)
}
