package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Action, Actions, Authz}
import com.kanzen.fx.MarketCalendar
import com.kanzen.wealth.{
  Holding,
  HttpMarketQuoteProvider,
  InvestmentRepo,
  InvestmentService,
  QuoteProviderError,
  QuoteRefresher,
  QuoteSource,
  ResolvedSecurityQuote,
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

import java.time.{Instant, LocalDate}
import java.util.UUID

/** F40 / #16 — investments & securities: cost-basis lots, market-quote refresh with provenance + calendar-aware
  * freshness, Principal-only audited tenant price overrides, holdings valuation, and FIFO sells. **Records investments,
  * never executes trades.** Principal-private.
  */
object Investments {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class SecurityView(id: UUID, symbol: String, name: String, currency: String, assetClass: String)
  final case class CreateSecurityReq(symbol: String, name: String, currency: Option[String], assetClass: Option[String])
  final case class PriceReq(priceMinor: Long, asOf: Option[LocalDate])
  final case class PriceOverrideReq(priceMinor: Long, effectiveDate: Option[LocalDate] = None, reason: String)
  final case class PriceOverrideView(
      id: UUID,
      securityId: UUID,
      priceMinor: Long,
      currency: String,
      effectiveDate: LocalDate,
      reason: String,
      createdBy: UUID,
      createdAt: Instant
  )
  final case class SecurityQuoteView(
      securityId: UUID,
      symbol: String,
      name: String,
      currency: String,
      priceMinor: Option[Long],
      effectiveDate: Option[LocalDate],
      observedAt: Option[Instant],
      provider: Option[String],
      freshness: String,
      isOverride: Boolean,
      overrideReason: Option[String]
  )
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
      unrealizedGainMinor: Long,
      priceMinor: Option[Long] = None,
      priceEffectiveDate: Option[LocalDate] = None,
      priceObservedAt: Option[Instant] = None,
      priceProvider: Option[String] = None,
      freshness: String = MarketCalendar.Unavailable,
      isOverride: Boolean = false
  )
  final case class Ok(id: UUID)
  final case class RefreshResult(updated: Int)

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "Private Wealth is Principal-only"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "No such security."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private def conflict(m: String): (StatusCode, ApiError) = (StatusCode.Conflict, ApiError(409, "conflict", m))
  private def rateLimited(m: String): (StatusCode, ApiError) =
    (StatusCode.TooManyRequests, ApiError(429, "rate_limited", m))
  private def badGateway(m: String): (StatusCode, ApiError) =
    (StatusCode.BadGateway, ApiError(502, "provider_unavailable", m))

  private def sv(s: Security): SecurityView = SecurityView(s.id, s.symbol, s.name, s.currency, s.assetClass)
  private def hv(h: Holding): HoldingView =
    HoldingView(
      securityId = h.securityId,
      symbol = h.symbol,
      quantity = h.quantity,
      costBasisMinor = h.costBasisMinor,
      marketValueMinor = h.marketValueMinor,
      unrealizedGainMinor = h.unrealizedGainMinor,
      priceMinor = h.priceMinor,
      priceEffectiveDate = h.priceEffectiveDate,
      priceObservedAt = h.priceObservedAt,
      priceProvider = h.priceProvider,
      freshness = h.freshness,
      isOverride = h.isOverride
    )

  private def qv(q: ResolvedSecurityQuote): SecurityQuoteView =
    SecurityQuoteView(
      securityId = q.securityId,
      symbol = q.symbol,
      name = q.name,
      currency = q.currency,
      priceMinor = q.priceMinor,
      effectiveDate = q.effectiveDate,
      observedAt = q.observedAt,
      provider = q.provider,
      freshness = q.freshness,
      isOverride = q.isOverride,
      overrideReason = q.overrideReason
    )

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

  def quotes(xa: Transactor[IO], p: Principal, asOfOpt: Option[LocalDate] = None): IO[Out[List[SecurityQuoteView]]] = {
    val asOf = asOfOpt.getOrElse(LocalDate.now())
    principalRead(p)(InvestmentRepo.resolveAllQuotes(p.tenantId, asOf).map(_.map(qv))).transact(xa)
  }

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

  def setPriceOverride(
      xa: Transactor[IO],
      p: Principal,
      securityId: UUID,
      r: PriceOverrideReq
  ): IO[Out[PriceOverrideView]] = {
    val rsn = r.reason.trim
    val eff = r.effectiveDate.getOrElse(LocalDate.now())
    if (r.priceMinor < 0L) IO.pure(Left(badReq("priceMinor must be >= 0")))
    else if (rsn.isEmpty) IO.pure(Left(badReq("reason is required for a security price override")))
    else if (p.role != "principal")
      MutationBoundary
        .deny[ApiError, PriceOverrideView](
          p,
          "investment.security.price_override",
          "security",
          Some(securityId),
          Json.obj("priceMinor" -> r.priceMinor.asJson, "reason" -> rsn.asJson),
          forbidden
        )
        .transact(xa)
    else
      principalWrite(
        p,
        editA,
        "investment.security.price_override",
        "security",
        Some(securityId),
        Json.obj("priceMinor" -> r.priceMinor.asJson)
      )(
        InvestmentRepo.findSecurity(securityId, p.tenantId).flatMap {
          case None => (Left(notFound): Out[PriceOverrideView]).pure[ConnectionIO]
          case Some(sec) =>
            MutationBoundary
              .auditedResult(p, "investment.security.price_override", "security")(
                InvestmentRepo
                  .upsertPriceOverride(p.tenantId, sec.id, r.priceMinor, sec.currency, eff, rsn, p.userId)
                  .map(ov =>
                    PriceOverrideView(
                      id = ov.id,
                      securityId = ov.securityId,
                      priceMinor = ov.priceMinor,
                      currency = ov.currency,
                      effectiveDate = ov.effectiveDate,
                      reason = ov.reason,
                      createdBy = ov.createdBy,
                      createdAt = ov.createdAt
                    )
                  )
              )(
                targetIdOf = _ => Some(sec.id),
                detailOf = v =>
                  Json.obj(
                    "overrideId" -> v.id.asJson,
                    "symbol" -> sec.symbol.asJson,
                    "priceMinor" -> v.priceMinor.asJson,
                    "currency" -> v.currency.asJson,
                    "effectiveDate" -> v.effectiveDate.toString.asJson,
                    "reason" -> v.reason.asJson
                  )
              )
              .map(Right(_): Out[PriceOverrideView])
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

  def holdings(
      xa: Transactor[IO],
      p: Principal,
      entity: Option[UUID],
      asOfOpt: Option[LocalDate] = None
  ): IO[Out[List[HoldingView]]] = {
    val asOf = asOfOpt.getOrElse(LocalDate.now())
    principalRead(p)(InvestmentRepo.holdings(p.userId, entity, p.tenantId, asOf).map(_.map(hv))).transact(xa)
  }

  def refreshQuotes(
      xa: Transactor[IO],
      p: Principal,
      quoteSource: QuoteSource = StubQuoteSource
  ): IO[Out[RefreshResult]] =
    Authz.forUser(p.userId, p.role, p.tenantId).transact(xa).flatMap { a =>
      if (!a.can(editA))
        MutationBoundary
          .deny[ApiError, RefreshResult](p, "investment.refresh_quotes", "security_quotes", err = forbidden)
          .transact(xa)
      else
        QuoteRefresher.refreshAllDetailed(xa, quoteSource).flatMap {
          case Left(QuoteProviderError.RateLimited(msg)) => IO.pure(Left(rateLimited(msg)))
          case Left(QuoteProviderError.ProviderUnavailable(msg)) => IO.pure(Left(badGateway(msg)))
          case Left(QuoteProviderError.MalformedQuote(msg)) => IO.pure(Left(badGateway(msg)))
          case Right(n) =>
            MutationBoundary
              .audited(
                p,
                "investment.refresh_quotes",
                "security_quotes",
                None,
                Json.obj("updated" -> n.asJson, "provider" -> quoteSource.providerName.asJson)
              )(
                RefreshResult(n).pure[ConnectionIO]
              )
              .transact(xa)
              .map(Right(_): Out[RefreshResult])
        }
    }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val securitiesEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "investments" / "securities")
    .errorOut(err)
    .out(jsonBody[List[SecurityView]])
    .summary("Securities")

  val quotesEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "investments" / "quotes")
    .in(query[Option[LocalDate]]("asOf"))
    .errorOut(err)
    .out(jsonBody[List[SecurityQuoteView]])
    .summary("Resolved security quotes with provider, effective date, calendar freshness, and tenant overrides")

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

  val priceOverrideEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "investments" / "securities" / path[UUID]("id") / "price-override")
    .in(jsonBody[PriceOverrideReq])
    .errorOut(err)
    .out(jsonBody[PriceOverrideView])
    .summary("Record an audited tenant-scoped security price override (Principal-only)")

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
    .in(query[Option[LocalDate]]("asOf"))
    .errorOut(err)
    .out(jsonBody[List[HoldingView]])
    .summary("Holdings (market value + unrealised gain + quote freshness)")

  val refreshEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "investments" / "refresh-quotes")
    .errorOut(err)
    .out(jsonBody[RefreshResult])
    .summary("Refresh all security quotes from market data (Principal-only)")

  def serverEndpoints(
      a: Auth,
      xa: Transactor[IO],
      quoteSource: QuoteSource = HttpMarketQuoteProvider.fromEnv()
  ): List[ServerEndpoint[Any, IO]] = List(
    securitiesEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => securities(xa, p)),
    quotesEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (asOf: Option[LocalDate]) => quotes(xa, p, asOf)),
    createSecEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CreateSecurityReq) => createSecurity(xa, p, r)),
    priceEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => setPrice(xa, p, id, r) }),
    priceOverrideEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => setPriceOverride(xa, p, id, r) }),
    buyEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: BuyReq) => buy(xa, p, r)),
    sellEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: SellReq) => sell(xa, p, r)),
    holdingsEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (e, asOf) => holdings(xa, p, e, asOf) }),
    refreshEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (_: Unit) => refreshQuotes(xa, p, quoteSource))
  )

  val endpoints: List[AnyEndpoint] =
    List(
      securitiesEndpoint,
      quotesEndpoint,
      createSecEndpoint,
      priceEndpoint,
      priceOverrideEndpoint,
      buyEndpoint,
      sellEndpoint,
      holdingsEndpoint,
      refreshEndpoint
    )
}
