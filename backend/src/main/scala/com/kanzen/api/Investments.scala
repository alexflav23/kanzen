package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Action, Actions, Authz}
import com.kanzen.wealth.{
  Holding,
  InvestmentRepo,
  InvestmentService,
  QuoteRefresher,
  Security,
  StubQuoteSource,
  WealthRepo
}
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

/** F40 — investments & securities: cost-basis lots, a price database, holdings valuation with unrealised gains, and
  * FIFO sells with realised gains. **Records investments, never executes trades.** Principal-private.
  */
object Investments {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class SecurityView(id: UUID, symbol: String, name: String, currency: String, assetClass: String)
  final case class CreateSecurityReq(symbol: String, name: String, currency: Option[String], assetClass: Option[String])
  final case class PriceReq(priceMinor: Long, asOf: Option[LocalDate])
  final case class BuyReq(
      entityId: UUID,
      securityId: UUID,
      quantity: Double,
      costBasisMinor: Long,
      acquiredOn: Option[LocalDate]
  )
  final case class SellReq(
      entityId: UUID,
      securityId: UUID,
      quantity: Double,
      proceedsMinor: Long,
      on: Option[LocalDate]
  )
  final case class SellResult(quantitySold: Double, proceedsMinor: Long, costBasisMinor: Long, realizedGainMinor: Long)
  final case class HoldingView(
      securityId: UUID,
      symbol: String,
      quantity: Double,
      costBasisMinor: Long,
      marketValueMinor: Long,
      unrealizedGainMinor: Long
  )
  final case class Ok(id: UUID)

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "Private Wealth is Principal-only"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "No such security."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private def conflict(m: String): (StatusCode, ApiError) = (StatusCode.Conflict, ApiError(409, "conflict", m))

  private def sv(s: Security): SecurityView = SecurityView(s.id, s.symbol, s.name, s.currency, s.assetClass)
  private def hv(h: Holding): HoldingView =
    HoldingView(h.securityId, h.symbol, h.quantity, h.costBasisMinor, h.marketValueMinor, h.unrealizedGainMinor)

  // F02 v2 — investments authorize as part of `wealth` (Principal-grade, admin-level + sensitive).
  private val viewA = Actions.byKey("wealth:view")
  private val createA = Actions.byKey("wealth:create")
  private val editA = Actions.byKey("wealth:edit")

  private def principalRead[A](p: Principal)(q: ConnectionIO[A]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(a => if (a.can(viewA)) q.map(Right(_): Out[A]) else (Left(forbidden): Out[A]).pure[ConnectionIO])

  private def principalWrite[A](
      p: Principal,
      action: Action,
      auditAction: String,
      targetType: String,
      targetId: Option[UUID] = None,
      deniedDetail: Json = Json.obj()
  )(q: ConnectionIO[Out[A]]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(a =>
        if (a.can(action)) q
        else MutationBoundary.deny(p, auditAction, targetType, targetId, deniedDetail, forbidden)
      )

  def securities(xa: Transactor[IO], p: Principal): IO[Out[List[SecurityView]]] =
    principalRead(p)(InvestmentRepo.securities(p.tenantId).map(_.map(sv))).transact(xa)

  def createSecurity(xa: Transactor[IO], p: Principal, r: CreateSecurityReq): IO[Out[SecurityView]] =
    if (r.symbol.trim.isEmpty) IO.pure(Left(badReq("symbol required")))
    else
      principalWrite(
        p,
        createA,
        "investment.security.create",
        "security",
        deniedDetail = Json.obj("symbol" -> r.symbol.asJson)
      )(
        MutationBoundary
          .auditedResult(p, "investment.security.create", "security")(
            InvestmentRepo
              .createSecurity(
                r.symbol,
                r.name,
                r.currency.getOrElse("GBP"),
                r.assetClass.getOrElse("equity"),
                Some(p.tenantId)
              )
              .map(id =>
                SecurityView(id, r.symbol, r.name, r.currency.getOrElse("GBP"), r.assetClass.getOrElse("equity"))
              )
          )(
            targetIdOf = v => Some(v.id),
            detailOf = v => Json.obj("symbol" -> v.symbol.asJson, "currency" -> v.currency.asJson)
          )
          .map(Right(_): Out[SecurityView])
      ).transact(xa)

  def setPrice(xa: Transactor[IO], p: Principal, securityId: UUID, r: PriceReq): IO[Out[Ok]] = {
    val asOf = r.asOf.getOrElse(LocalDate.now())
    principalWrite(
      p,
      editA,
      "investment.security.price",
      "security",
      Some(securityId),
      Json.obj("priceMinor" -> r.priceMinor.asJson)
    )(
      InvestmentRepo.securityExists(securityId, p.tenantId).flatMap {
        case false => (Left(notFound): Out[Ok]).pure[ConnectionIO]
        case true =>
          MutationBoundary
            .audited(
              p,
              "investment.security.price",
              "security",
              Some(securityId),
              Json.obj("priceMinor" -> r.priceMinor.asJson, "asOf" -> asOf.toString.asJson)
            )(InvestmentRepo.setPrice(securityId, r.priceMinor, asOf).as(Ok(securityId)))
            .map(Right(_): Out[Ok])
      }
    ).transact(xa)
  }

  def buy(xa: Transactor[IO], p: Principal, r: BuyReq): IO[Out[Ok]] =
    if (r.quantity <= 0) IO.pure(Left(badReq("quantity must be > 0")))
    else
      principalWrite(
        p,
        editA,
        "investment.buy",
        "investment_lot",
        deniedDetail = Json.obj("entityId" -> r.entityId.asJson, "securityId" -> r.securityId.asJson)
      )(
        for {
          entityOk <- WealthRepo.entityOwnedBy(r.entityId, p.userId, p.tenantId)
          secOk <- InvestmentRepo.securityExists(r.securityId, p.tenantId)
          res <-
            if (!entityOk || !secOk) (Left(notFound): Out[Ok]).pure[ConnectionIO]
            else
              MutationBoundary
                .auditedResult(p, "investment.buy", "investment_lot")(
                  InvestmentRepo
                    .buy(
                      p.userId,
                      r.entityId,
                      r.securityId,
                      r.quantity,
                      r.costBasisMinor,
                      r.acquiredOn.getOrElse(LocalDate.now()),
                      p.tenantId
                    )
                    .map(Ok)
                )(
                  targetIdOf = ok => Some(ok.id),
                  detailOf = _ =>
                    Json.obj(
                      "entityId" -> r.entityId.asJson,
                      "securityId" -> r.securityId.asJson,
                      "quantity" -> r.quantity.asJson,
                      "costBasisMinor" -> r.costBasisMinor.asJson
                    )
                )
                .map(Right(_): Out[Ok])
        } yield res
      ).transact(xa)

  /** FIFO sell across open lots → realised gain = proceeds − cost of the closed quantity. */
  def sell(xa: Transactor[IO], p: Principal, r: SellReq): IO[Out[SellResult]] = {
    if (r.quantity <= 0) IO.pure(Left(badReq("quantity must be > 0")))
    else {
      principalWrite(
        p,
        editA,
        "investment.sell",
        "security",
        Some(r.securityId),
        Json.obj("entityId" -> r.entityId.asJson, "quantity" -> r.quantity.asJson)
      )(
        for {
          entityOk <- WealthRepo.entityOwnedBy(r.entityId, p.userId, p.tenantId)
          secOk <- InvestmentRepo.securityExists(r.securityId, p.tenantId)
          res <-
            if (!entityOk || !secOk) (Left(notFound): Out[SellResult]).pure[ConnectionIO]
            else
              InvestmentRepo.openLots(r.entityId, r.securityId, p.tenantId).flatMap { lots =>
                val available = lots.map(_.quantity).sum
                if (available + 1e-9 < r.quantity)
                  (Left(conflict(s"only $available units held")): Out[SellResult]).pure[ConnectionIO]
                else {
                  val allocations = InvestmentService.fifoClose(lots, r.quantity)
                  val on = r.on.getOrElse(LocalDate.now())
                  MutationBoundary
                    .auditedResult(p, "investment.sell", "security")(
                      allocations
                        .traverse { case (lotId, qtyClosed, costClosed) =>
                          val proceedsForQty = math.round(r.proceedsMinor * (qtyClosed / r.quantity))
                          val gain = proceedsForQty - costClosed
                          InvestmentRepo
                            .closeLot(lotId, qtyClosed, proceedsForQty, gain, on, p.tenantId)
                            .as((qtyClosed, costClosed, gain))
                        }
                        .map { parts =>
                          val cost = parts.map(_._2).sum
                          val gain = parts.map(_._3).sum
                          SellResult(r.quantity, r.proceedsMinor, cost, gain)
                        }
                    )(
                      targetIdOf = _ => Some(r.securityId),
                      detailOf = sr =>
                        Json.obj(
                          "entityId" -> r.entityId.asJson,
                          "quantitySold" -> sr.quantitySold.asJson,
                          "proceedsMinor" -> sr.proceedsMinor.asJson,
                          "realizedGainMinor" -> sr.realizedGainMinor.asJson
                        )
                    )
                    .map(Right(_): Out[SellResult])
                }
              }
        } yield res
      ).transact(xa)
    }
  }

  def holdings(xa: Transactor[IO], p: Principal, entity: Option[UUID]): IO[Out[List[HoldingView]]] =
    principalRead(p)(InvestmentRepo.holdings(p.userId, entity, p.tenantId).map(_.map(hv))).transact(xa)

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val securitiesEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "investments" / "securities")
    .errorOut(err)
    .out(jsonBody[List[SecurityView]])
    .summary("Securities")
  val createSecEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "investments" / "securities")
    .in(jsonBody[CreateSecurityReq])
    .errorOut(err)
    .out(jsonBody[SecurityView])
    .summary("Add a security")
  val priceEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "investments" / "securities" / path[UUID]("id") / "price")
    .in(jsonBody[PriceReq])
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Record a price")
  val buyEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "investments" / "lots")
    .in(jsonBody[BuyReq])
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Buy (open a cost-basis lot)")
  val sellEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "investments" / "sell")
    .in(jsonBody[SellReq])
    .errorOut(err)
    .out(jsonBody[SellResult])
    .summary("Sell (FIFO close → realised gain)")
  val holdingsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "investments" / "holdings")
    .in(query[Option[UUID]]("entity"))
    .errorOut(err)
    .out(jsonBody[List[HoldingView]])
    .summary("Holdings (market value + unrealised gain)")

  // F40 — refresh every security's quote through the market-data seam (StubQuoteSource now; a real quotes API later).
  final case class RefreshResult(updated: Int)
  def refreshQuotes(xa: Transactor[IO], p: Principal): IO[Out[RefreshResult]] =
    Authz.forUser(p.userId, p.role, p.tenantId).transact(xa).flatMap { a =>
      if (!a.can(editA))
        MutationBoundary
          .deny[ApiError, RefreshResult](p, "investment.refresh_quotes", "security_quotes", err = forbidden)
          .transact(xa)
      else
        QuoteRefresher.refreshAll(xa, StubQuoteSource).flatMap { n =>
          MutationBoundary
            .audited(p, "investment.refresh_quotes", "security_quotes", None, Json.obj("updated" -> n.asJson))(
              RefreshResult(n).pure[ConnectionIO]
            )
            .transact(xa)
            .map(Right(_): Out[RefreshResult])
        }
    }

  val refreshEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "investments" / "refresh-quotes")
    .errorOut(err)
    .out(jsonBody[RefreshResult])
    .summary("Refresh all security quotes from market data (Principal-only)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    securitiesEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => securities(xa, p)),
    createSecEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CreateSecurityReq) => createSecurity(xa, p, r)),
    priceEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => setPrice(xa, p, id, r) }),
    buyEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: BuyReq) => buy(xa, p, r)),
    sellEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: SellReq) => sell(xa, p, r)),
    holdingsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (e: Option[UUID]) => holdings(xa, p, e)),
    refreshEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => refreshQuotes(xa, p))
  )

  val endpoints: List[AnyEndpoint] =
    List(
      securitiesEndpoint,
      createSecEndpoint,
      priceEndpoint,
      buyEndpoint,
      sellEndpoint,
      holdingsEndpoint,
      refreshEndpoint
    )
}
