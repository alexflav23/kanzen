package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.events.{Actor, Envelope, EventRepo, Subject}
import com.kanzen.product.{Product, ProductListRow, ProductRepo, ProductService}
import com.kanzen.replenishment.ReplenishmentService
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
import scala.util.Try

/** F35 products/stock + F36 predictive replenishment. Operational (Manager write, Staff read), strictly scoped to
  * `p.tenantId`.
  */
object Products {
  private type Out[A] = Either[(StatusCode, ApiError), A]
  private val STOCK = Set("in_stock", "low", "out")

  final case class ProductView(
      id: UUID,
      name: String,
      stockStatus: String,
      preferredSpec: Option[String],
      unit: Option[String],
      vendor: Option[String],
      buyUrl: Option[String],
      needsReorder: Boolean
  )
  final case class CreateReq(name: String, preferredSpec: Option[String], unit: Option[String])
  final case class StockReq(status: String)
  final case class ForecastReq(purchaseDates: List[String], leadDays: Option[Int])
  final case class ForecastResult(avgIntervalDays: Option[Double], predictedNext: Option[String], dueSoon: Boolean)

  private def pv(p: Product, unit: Option[String] = None): ProductView =
    ProductView(
      p.id,
      p.name,
      p.stockStatus,
      p.preferredSpec,
      unit,
      None,
      None,
      ProductService.needsReorder(p.stockStatus)
    )
  private def pvRow(r: ProductListRow): ProductView =
    ProductView(
      r.id,
      r.name,
      r.stockStatus,
      r.preferredSpec,
      r.unit,
      r.vendor,
      r.buyUrl,
      ProductService.needsReorder(r.stockStatus)
    )

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to products"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "No such product."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))

  def list(xa: Transactor[IO], p: Principal): IO[Out[List[ProductView]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { a =>
      if (!a.can(Actions.byKey("product:view"))) (Left(forbidden): Out[List[ProductView]]).pure[ConnectionIO]
      else ProductRepo.listView(p.tenantId).map(ps => Right(ps.map(pvRow)): Out[List[ProductView]])
    }
    tx.transact(xa)
  }

  def reorder(xa: Transactor[IO], p: Principal): IO[Out[List[ProductView]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { a =>
      if (!a.can(Actions.byKey("product:view"))) (Left(forbidden): Out[List[ProductView]]).pure[ConnectionIO]
      else ProductRepo.needingReorder(p.tenantId).map(ps => Right(ps.map(pr => pv(pr))): Out[List[ProductView]])
    }
    tx.transact(xa)
  }

  def create(xa: Transactor[IO], p: Principal, r: CreateReq): IO[Out[ProductView]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { a =>
      if (!a.can(Actions.byKey("product:create")))
        MutationBoundary.deny[ApiError, ProductView](
          p,
          "product.create",
          "product",
          detail = Json.obj("name" -> r.name.asJson),
          err = forbidden
        )
      else
        MutationBoundary
          .auditedResult(p, "product.create", "product")(
            ProductRepo
              .insertOwned(p.userId, r.name, r.preferredSpec, r.unit, p.tenantId)
              .map(x => pv(x, r.unit))
          )(
            targetIdOf = v => Some(v.id),
            detailOf = v => Json.obj("name" -> v.name.asJson, "unit" -> v.unit.asJson)
          )
          .map(Right(_): Out[ProductView])
    }
    tx.transact(xa)
  }

  def setStock(xa: Transactor[IO], p: Principal, id: UUID, status: String): IO[Out[ProductView]] = {
    if (!STOCK.contains(status)) IO.pure(Left(badReq(s"status must be one of ${STOCK.mkString(", ")}")))
    else {
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        exists <- ProductRepo.exists(id, p.tenantId)
        res <-
          if (!authz.can(Actions.byKey("product:edit")))
            MutationBoundary.deny[ApiError, ProductView](
              p,
              "product.set_stock",
              "product",
              Some(id),
              Json.obj("status" -> status.asJson),
              forbidden
            )
          else if (!exists) (Left(notFound): Out[ProductView]).pure[ConnectionIO]
          else
            MutationBoundary
              .audited(
                p,
                "product.set_stock",
                "product",
                Some(id),
                Json.obj("status" -> status.asJson)
              )(
                ProductRepo.setStock(id, status, p.tenantId) *>
                  emitStock(p, id, status) *>
                  ProductRepo.listView(p.tenantId).map(_.find(_.id == id).map(pvRow).toRight(notFound))
              )
      } yield res
      tx.transact(xa)
    }
  }

  // F34: a stock transition into low/out is a domain event (Lists turns it into a buy request).
  private def emitStock(p: Principal, id: UUID, status: String): ConnectionIO[Unit] = {
    val eventType = status match {
      case "out" => Some("product.out_of_stock")
      case "low" => Some("product.low")
      case _ => None
    }
    eventType match {
      case None => ().pure[ConnectionIO]
      case Some(et) =>
        ProductRepo.ownerAndProperty(id, p.tenantId).flatMap {
          case Some((owner, propertyId)) =>
            EventRepo
              .emit(
                Envelope(
                  et,
                  Actor.user(p.userId),
                  Subject("product", id),
                  owner,
                  propertyId,
                  Json.obj(),
                  tenantId = p.tenantId
                )
              )
              .void
          case None => ().pure[ConnectionIO]
        }
    }
  }

  /** F36 — given purchase history, predict the next purchase + flag if due within lead. */
  def forecast(xa: Transactor[IO], p: Principal, r: ForecastReq): IO[Out[ForecastResult]] = {
    val parsed = r.purchaseDates.flatMap(s => Try(LocalDate.parse(s)).toOption).sorted
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).map { a =>
      if (!a.can(Actions.byKey("product:view"))) Left(forbidden)
      else {
        val avg = ReplenishmentService.avgIntervalDays(parsed)
        val predicted = for { last <- parsed.lastOption; d <- avg } yield ReplenishmentService.predictedNext(last, d)
        val due = predicted.exists(pd => ReplenishmentService.dueSoon(pd, LocalDate.now(), r.leadDays.getOrElse(7)))
        Right(ForecastResult(avg, predicted.map(_.toString), due))
      }
    }
    tx.transact(xa)
  }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val listEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "products")
    .errorOut(err)
    .out(jsonBody[List[ProductView]])
    .summary("Products (consumables) with stock status")
  val reorderEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "products" / "reorder")
    .errorOut(err)
    .out(jsonBody[List[ProductView]])
    .summary("Products needing reorder (low/out)")
  val createEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "products")
    .in(jsonBody[CreateReq])
    .errorOut(err)
    .out(jsonBody[ProductView])
    .summary("Add a product (Manager+)")
  val stockEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "stock")
    .in(jsonBody[StockReq])
    .errorOut(err)
    .out(jsonBody[ProductView])
    .summary("Set stock status")
  val forecastEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "products" / "forecast")
    .in(jsonBody[ForecastReq])
    .errorOut(err)
    .out(jsonBody[ForecastResult])
    .summary("F36 — predict next purchase from history")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    reorderEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => reorder(xa, p)),
    forecastEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: ForecastReq) => forecast(xa, p, r)),
    listEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => list(xa, p)),
    createEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateReq) => create(xa, p, r)),
    stockEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => setStock(xa, p, id, r.status) })
  )

  val endpoints: List[AnyEndpoint] =
    List(listEndpoint, reorderEndpoint, createEndpoint, stockEndpoint, forecastEndpoint)
}
