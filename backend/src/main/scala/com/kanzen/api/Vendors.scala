package com.kanzen.api

import cats.data.NonEmptyList
import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.property.PropertyRepo
import com.kanzen.vendor.{Vendor, VendorRepo}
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

import java.time.LocalDate
import java.util.UUID

/** F09 — vendors & contacts, with property-scoped approval (F02), strictly scoped to `p.tenantId`. */
object Vendors {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class VendorView(
      id: UUID,
      name: String,
      `type`: String,
      trade: Option[String],
      ndaUntil: Option[LocalDate],
      insuranceUntil: Option[LocalDate],
      rating: Option[BigDecimal]
  )
  final case class VendorDetail(vendor: VendorView, approvedProperties: List[UUID])
  final case class CreateReq(
      name: String,
      `type`: Option[String],
      trade: Option[String],
      ndaUntil: Option[LocalDate],
      insuranceUntil: Option[LocalDate],
      rating: Option[BigDecimal]
  )
  final case class ApproveReq(propertyId: UUID)
  final case class OkResult(ok: Boolean)

  private def view(v: Vendor): VendorView =
    VendorView(v.id, v.name, v.`type`, v.trade, v.ndaUntil, v.insuranceUntil, v.rating)

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to vendors"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "No such vendor."))

  private def scopedIds(p: Principal): ConnectionIO[Set[UUID]] =
    PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)

  def list(xa: Transactor[IO], p: Principal): IO[Out[List[VendorView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedIds(p)
      rows <-
        if (!authz.can(Actions.byKey("vendor:view"))) List.empty[Vendor].pure[ConnectionIO]
        else if (p.role == "staff")
          NonEmptyList
            .fromList(scoped.toList)
            .fold(List.empty[Vendor].pure[ConnectionIO])(nel => VendorRepo.listForProperties(nel, p.tenantId))
        else VendorRepo.listAll(p.tenantId)
    } yield if (!authz.can(Actions.byKey("vendor:view"))) Left(forbidden) else Right(rows.map(view))
    tx.transact(xa)
  }

  def detail(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[VendorDetail]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedIds(p)
      vendor <- VendorRepo.find(id, p.tenantId)
      props <- vendor.fold(List.empty[UUID].pure[ConnectionIO])(v => VendorRepo.propertiesOf(v.id, p.tenantId))
    } yield
      if (!authz.can(Actions.byKey("vendor:view"))) Left(forbidden)
      else
        vendor match {
          case None => Left(notFound)
          case Some(v) =>
            val approvedInScope = props.exists(scoped.contains)
            if (p.role == "staff" && !approvedInScope) Left(forbidden)
            else Right(VendorDetail(view(v), props))
        }
    tx.transact(xa)
  }

  def create(xa: Transactor[IO], p: Principal, req: CreateReq): IO[Out[VendorView]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("vendor:create")))
        MutationBoundary.deny[ApiError, VendorView](
          p,
          "vendor.create",
          "vendor",
          detail = Json.obj("name" -> req.name.asJson),
          err = forbidden
        )
      else
        MutationBoundary
          .auditedResult(p, "vendor.create", "vendor")(
            VendorRepo
              .insert(
                p.userId,
                p.tenantId,
                req.name,
                req.`type`.getOrElse("business"),
                req.trade,
                req.ndaUntil,
                req.insuranceUntil,
                req.rating
              )
              .map(view)
          )(
            targetIdOf = v => Some(v.id),
            detailOf = v => Json.obj("name" -> v.name.asJson, "trade" -> v.trade.asJson)
          )
          .map(Right(_): Out[VendorView])
    }
    tx.transact(xa)
  }

  def approve(xa: Transactor[IO], p: Principal, vendorId: UUID, propertyId: UUID): IO[Out[OkResult]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedIds(p)
      vendor <- VendorRepo.find(vendorId, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("vendor:edit")))
          MutationBoundary.deny[ApiError, OkResult](
            p,
            "vendor.approve_property",
            "vendor",
            Some(vendorId),
            Json.obj("propertyId" -> propertyId.asJson),
            forbidden
          )
        else if (vendor.isEmpty) (Left(notFound): Out[OkResult]).pure[ConnectionIO]
        else if (!scoped.contains(propertyId)) (Left(notFound): Out[OkResult]).pure[ConnectionIO]
        else
          MutationBoundary
            .audited(
              p,
              "vendor.approve_property",
              "vendor",
              Some(vendorId),
              Json.obj("propertyId" -> propertyId.asJson)
            )(VendorRepo.approveForProperty(vendorId, propertyId, p.tenantId).as(OkResult(true)))
            .map(Right(_): Out[OkResult])
    } yield res
    tx.transact(xa)
  }

  def selectable(xa: Transactor[IO], p: Principal, propertyId: UUID): IO[Out[List[VendorView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedIds(p)
      rows <-
        if (authz.can(Actions.byKey("vendor:view")) && scoped.contains(propertyId))
          VendorRepo.selectableFor(propertyId, p.tenantId)
        else List.empty[Vendor].pure[ConnectionIO]
    } yield
      if (!authz.can(Actions.byKey("vendor:view"))) Left(forbidden)
      else if (!scoped.contains(propertyId)) Left(notFound)
      else Right(rows.map(view))
    tx.transact(xa)
  }

  // ---- endpoints ----
  private val err = statusCode.and(jsonBody[ApiError])

  val listEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[VendorView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "vendors")
      .errorOut(err)
      .out(jsonBody[List[VendorView]])
      .summary("Vendors (Staff see only their property's)")

  val selectableEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), List[VendorView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "vendors" / "selectable")
      .in(query[UUID]("property"))
      .errorOut(err)
      .out(jsonBody[List[VendorView]])
      .summary("Assignable vendors for a property (approved + insured)")

  val detailEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), VendorDetail, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "vendors" / path[UUID]("id"))
      .errorOut(err)
      .out(jsonBody[VendorDetail])
      .summary("A vendor + its approved properties")

  val createEndpoint: Endpoint[String, CreateReq, (StatusCode, ApiError), VendorView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "vendors")
      .in(jsonBody[CreateReq])
      .errorOut(err)
      .out(jsonBody[VendorView])
      .summary("Add a vendor (Manager+)")

  val approveEndpoint: Endpoint[String, (UUID, ApproveReq), (StatusCode, ApiError), OkResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "vendors" / path[UUID]("id") / "properties")
      .in(jsonBody[ApproveReq])
      .errorOut(err)
      .out(jsonBody[OkResult])
      .summary("Approve a vendor for a property (Manager+)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    listEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => list(xa, p)),
    selectableEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (prop: UUID) => selectable(xa, p, prop)),
    detailEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => detail(xa, p, id)),
    createEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateReq) => create(xa, p, r)),
    approveEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => approve(xa, p, id, r.propertyId) })
  )

  val endpoints: List[AnyEndpoint] =
    List(listEndpoint, selectableEndpoint, detailEndpoint, createEndpoint, approveEndpoint)
}
