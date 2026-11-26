package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.events.Events
import com.kanzen.property.{Property, PropertyCounts, PropertyRepo}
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

/** Phase 1 walking skeleton — `GET /api/properties`: DB-backed, authz-gated, strictly scoped to `p.tenantId`. */
object Properties {
  final case class PropertyView(
      id: UUID,
      name: String,
      jurisdiction: Option[String],
      currency: String,
      status: String,
      rooms: Int,
      assets: Int,
      bills: Int,
      vendors: Int
  )

  /** Linked-system references (F03 §7) — reference only, never a secret (the 1Password field is a vault NAME). */
  final case class LinkedSystems(
      taskProject: Option[String],
      googleCalendar: Option[String],
      driveFolder: Option[String],
      onepasswordVault: Option[String]
  )

  /** The Bible aggregate — particulars + rooms/assets/bills/vendors tallies + linked systems. */
  final case class PropertyDetail(
      id: UUID,
      name: String,
      jurisdiction: Option[String],
      currency: String,
      status: String,
      rooms: Int,
      assets: Int,
      bills: Int,
      vendors: Int,
      address: Option[String],
      propType: Option[String],
      ownership: Option[String],
      buildingManagement: Option[String],
      linked: LinkedSystems
  )

  final case class CreateReq(
      name: String,
      address: Option[String],
      jurisdiction: Option[String],
      propType: Option[String],
      ownership: Option[String],
      currency: String
  )
  final case class PatchReq(
      name: String,
      address: Option[String],
      jurisdiction: Option[String],
      propType: Option[String],
      ownership: Option[String]
  )

  private type Out[A] = Either[(StatusCode, ApiError), A]
  private def toView(r: Property, c: PropertyCounts = PropertyCounts(0, 0, 0, 0)): PropertyView =
    PropertyView(r.id, r.name, r.jurisdiction, r.defaultCurrency, r.status, c.rooms, c.assets, c.bills, c.vendors)

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no write access to property"))
  private val notFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such property."))
  private val conflict: (StatusCode, ApiError) =
    (StatusCode.Conflict, ApiError(409, "archived", "Property is archived; new activity is blocked."))

  def list(xa: Transactor[IO], p: Principal): IO[Either[(StatusCode, ApiError), List[PropertyView]]] = {
    val tx: ConnectionIO[(Boolean, List[(Property, PropertyCounts)])] = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      allowed = authz.can(Actions.byKey("property:view"))
      props <-
        if (allowed) PropertyRepo.listForPrincipalWithCounts(p.tenantId, p.userId)
        else List.empty[(Property, PropertyCounts)].pure[ConnectionIO]
    } yield (allowed, props)

    tx.transact(xa).map {
      case (true, props) => Right(props.collect { case (pr, c) if pr.status == "active" => toView(pr, c) })
      case (false, _) => Left(forbidden)
    }
  }

  def create(xa: Transactor[IO], p: Principal, req: CreateReq): IO[Out[PropertyView]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("property:create")))
        MutationBoundary.deny[ApiError, PropertyView](
          p,
          "property.create",
          "property",
          detail = Json.obj("name" -> req.name.asJson),
          err = forbidden
        )
      else
        MutationBoundary
          .auditedResult(p, "property.create", "property")(
            PropertyRepo.insert(
              p.userId,
              p.tenantId,
              req.name,
              req.address,
              req.jurisdiction,
              req.propType,
              req.ownership,
              req.currency
            )
          )(
            targetIdOf = pr => Some(pr.id),
            detailOf = pr => Json.obj("name" -> pr.name.asJson, "currency" -> pr.defaultCurrency.asJson),
            emitEventOf = pr => Some((Events.Property.Created, pr.id, Some(pr.id), Json.obj("name" -> req.name.asJson)))
          )
          .map(pr => Right(toView(pr)): Out[PropertyView])
    }
    tx.transact(xa)
  }

  def patch(xa: Transactor[IO], p: Principal, id: UUID, req: PatchReq): IO[Out[PropertyView]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      visible <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.find(_.id == id))
      res <- visible match {
        case None => (Left(notFound): Out[PropertyView]).pure[ConnectionIO]
        case Some(pr) =>
          if (pr.status == "archived") (Left(conflict): Out[PropertyView]).pure[ConnectionIO]
          else if (!authz.can(Actions.byKey("property:edit")))
            MutationBoundary.deny[ApiError, PropertyView](
              p,
              "property.patch",
              "property",
              Some(id),
              Json.obj("name" -> req.name.asJson),
              forbidden
            )
          else
            MutationBoundary
              .audited(
                p,
                "property.patch",
                "property",
                Some(id),
                Json.obj("name" -> req.name.asJson),
                emitEvent = Some((Events.Property.Updated, Some(id), Json.obj("name" -> req.name.asJson)))
              )(
                PropertyRepo.patchProperty(
                  id,
                  req.name,
                  req.address,
                  req.jurisdiction,
                  req.propType,
                  req.ownership,
                  p.tenantId
                ) *>
                  PropertyRepo.findProperty(id, p.tenantId).map(_.map(pr => toView(pr)).toRight(notFound))
              )
      }
    } yield res
    tx.transact(xa)
  }

  def archive(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[PropertyView]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      visible <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.find(_.id == id))
      res <- visible match {
        case None => (Left(notFound): Out[PropertyView]).pure[ConnectionIO]
        case Some(_) =>
          if (!authz.can(Actions.byKey("property:edit")))
            MutationBoundary.deny[ApiError, PropertyView](
              p,
              "property.archive",
              "property",
              Some(id),
              err = forbidden
            )
          else
            MutationBoundary
              .audited(
                p,
                "property.archive",
                "property",
                Some(id),
                emitEvent = Some((Events.Property.Archived, Some(id), Json.obj()))
              )(
                PropertyRepo.archive(id, p.tenantId) *>
                  PropertyRepo.findProperty(id, p.tenantId).map(_.map(pr => toView(pr)).toRight(notFound))
              )
      }
    } yield res
    tx.transact(xa)
  }

  def detail(xa: Transactor[IO], p: Principal, id: UUID): IO[Either[(StatusCode, ApiError), PropertyDetail]] = {
    val tx: ConnectionIO[Either[(StatusCode, ApiError), PropertyDetail]] = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      visible <-
        if (authz.can(Actions.byKey("property:view")))
          PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.find(_.id == id))
        else Option.empty[Property].pure[ConnectionIO]
      result <- (authz.can(Actions.byKey("property:view")), visible) match {
        case (false, _) => (Left(forbidden): Either[(StatusCode, ApiError), PropertyDetail]).pure[ConnectionIO]
        case (true, None) => (Left(notFound): Either[(StatusCode, ApiError), PropertyDetail]).pure[ConnectionIO]
        case (true, Some(pr)) =>
          (PropertyRepo.countsFor(id, p.tenantId), PropertyRepo.particulars(id, p.tenantId)).tupled
            .map { case (c, pt) =>
              Right(
                PropertyDetail(
                  pr.id,
                  pr.name,
                  pr.jurisdiction,
                  pr.defaultCurrency,
                  pr.status,
                  c.rooms,
                  c.assets,
                  c.bills,
                  c.vendors,
                  pt.address,
                  pt.propType,
                  pt.ownership,
                  pt.buildingManagement,
                  LinkedSystems(pt.taskProjectName, pt.googleCalendarId, pt.driveFolder, pt.onepasswordVault)
                )
              )
            }
      }
    } yield result
    tx.transact(xa)
  }

  private val err = statusCode.and(jsonBody[ApiError])

  val endpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[PropertyView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "properties")
      .errorOut(err)
      .out(jsonBody[List[PropertyView]])
      .summary("Properties visible to the principal (F03, authz + scope-filtered; archived hidden)")

  val detailEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), PropertyDetail, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "properties" / path[UUID]("id"))
      .errorOut(err)
      .out(jsonBody[PropertyDetail])
      .summary("A property's Bible aggregate (scoped; 404 if out of scope)")

  val createEndpoint: Endpoint[String, CreateReq, (StatusCode, ApiError), PropertyView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "properties")
      .in(jsonBody[CreateReq])
      .errorOut(err)
      .out(jsonBody[PropertyView])
      .summary("Create a property (Manager+)")

  val patchEndpoint: Endpoint[String, (UUID, PatchReq), (StatusCode, ApiError), PropertyView, Any] =
    sttp.tapir.endpoint.patch
      .securityIn(auth.bearer[String]())
      .in("api" / "properties" / path[UUID]("id"))
      .in(jsonBody[PatchReq])
      .errorOut(err)
      .out(jsonBody[PropertyView])
      .summary("Edit a property's particulars (Manager+; blocked if archived)")

  val archiveEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), PropertyView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "properties" / path[UUID]("id") / "archive")
      .errorOut(err)
      .out(jsonBody[PropertyView])
      .summary("Archive a property (Manager+; hidden from lists, records preserved)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    endpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => list(xa, p)),
    detailEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => detail(xa, p, id)),
    createEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateReq) => create(xa, p, r)),
    patchEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => patch(xa, p, id, r) }),
    archiveEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => archive(xa, p, id))
  )

  val endpoints: List[AnyEndpoint] = List(endpoint, detailEndpoint, createEndpoint, patchEndpoint, archiveEndpoint)
}
