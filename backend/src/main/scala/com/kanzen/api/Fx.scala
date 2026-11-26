package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.fx.{
  Currency,
  FxProviderError,
  FxRefresher,
  FxRepo,
  FxService,
  HttpEcbFxProvider,
  LiveFxProvider,
  MarketCalendar,
  StubFxRates,
  TenantFxOverride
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

/** F37 / #16 — currencies, live ECB FX rates, 90-day historical backfill, calendar-aware freshness, and Principal-only
  * audited tenant overrides. Native amounts remain primary truth.
  */
object Fx {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class CurrencyView(code: String, symbol: Option[String], decimals: Int)
  final case class ConvertReq(amountMinor: Long, from: String, to: String, on: Option[LocalDate])
  final case class Conversion(
      amountMinor: Long,
      from: String,
      convertedMinor: Long,
      to: String,
      rate: Double,
      asOf: LocalDate,
      label: String,
      effectiveDate: Option[LocalDate] = None,
      provider: Option[String] = None,
      freshness: String = MarketCalendar.Fresh,
      isOverride: Boolean = false
  )
  final case class Line(currency: String, amountMinor: Long)
  final case class BreakdownRow(
      currency: String,
      nativeMinor: Long,
      convertedMinor: Long,
      rate: Double,
      effectiveDate: Option[LocalDate] = None,
      provider: Option[String] = None,
      freshness: String = MarketCalendar.Fresh,
      isOverride: Boolean = false
  )
  final case class RollupReq(target: String, on: Option[LocalDate], lines: List[Line])
  final case class Rollup(
      target: String,
      totalMinor: Long,
      asOf: LocalDate,
      label: String,
      breakdown: List[BreakdownRow],
      unconvertible: List[String],
      freshness: String = MarketCalendar.Fresh
  )

  final case class FxRateRowView(
      baseCurrency: String,
      quoteCurrency: String,
      rate: Option[Double],
      effectiveDate: Option[LocalDate],
      observedAt: Option[Instant],
      provider: Option[String],
      freshness: String,
      isOverride: Boolean,
      overrideReason: Option[String]
  )

  final case class FxOverrideView(
      id: UUID,
      baseCurrency: String,
      quoteCurrency: String,
      rate: Double,
      effectiveDate: LocalDate,
      reason: String,
      createdBy: UUID,
      createdAt: Instant
  )

  final case class FxStatusView(
      asOf: LocalDate,
      reportingCurrency: String,
      rates: List[FxRateRowView],
      overrides: List[FxOverrideView]
  )

  final case class CreateFxOverrideReq(
      baseCurrency: String,
      quoteCurrency: String,
      rate: Double,
      effectiveDate: Option[LocalDate] = None,
      reason: String
  )

  final case class RefreshResult(updated: Int, daysBackfilled: Int = 1, provider: String = "ecb")

  private val forbidden: (StatusCode, ApiError) = (StatusCode.Forbidden, ApiError(403, "forbidden", "no access"))
  private val principalOnly: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "Only a Principal can set FX rate overrides."))
  private val noRate: (StatusCode, ApiError) =
    (StatusCode.UnprocessableEntity, ApiError(422, "no_rate", "No FX rate available for that pair/date."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private def rateLimited(m: String): (StatusCode, ApiError) =
    (StatusCode.TooManyRequests, ApiError(429, "rate_limited", m))
  private def badGateway(m: String): (StatusCode, ApiError) =
    (StatusCode.BadGateway, ApiError(502, "provider_unavailable", m))

  private def ovView(o: TenantFxOverride): FxOverrideView =
    FxOverrideView(
      id = o.id,
      baseCurrency = o.baseCurrency,
      quoteCurrency = o.quoteCurrency,
      rate = o.rate,
      effectiveDate = o.effectiveDate,
      reason = o.reason,
      createdBy = o.createdBy,
      createdAt = o.createdAt
    )

  private def gate[A](p: Principal)(q: ConnectionIO[A]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(a =>
        if (a.can(Actions.byKey("fx:view"))) q.map(Right(_): Out[A]) else (Left(forbidden): Out[A]).pure[ConnectionIO]
      )

  private def label(rate: Double, on: LocalDate): String = f"≈ at $on rate (×$rate%.4f)"

  def currencies(xa: Transactor[IO], p: Principal): IO[Out[List[CurrencyView]]] =
    gate(p)(FxRepo.currencies.map(_.map((c: Currency) => CurrencyView(c.code, c.symbol, c.decimals)))).transact(xa)

  def ratesStatus(
      xa: Transactor[IO],
      p: Principal,
      asOfOpt: Option[LocalDate] = None,
      targetOpt: Option[String] = None
  ): IO[Out[FxStatusView]] = {
    val asOf = asOfOpt.getOrElse(LocalDate.now())
    val target = targetOpt.map(_.trim.toUpperCase).filter(_.nonEmpty).getOrElse(FxService.Base)
    gate(p)(
      for {
        ccys <- FxRepo.currencies
        rows <- ccys.filter(_.code != target).traverse { c =>
          FxRepo.resolveCrossRateOn(Some(p.tenantId), c.code, target, asOf).map {
            case Some(obs) =>
              FxRateRowView(
                baseCurrency = c.code,
                quoteCurrency = target,
                rate = Some(obs.rate),
                effectiveDate = Some(obs.effectiveDate),
                observedAt = Some(obs.observedAt),
                provider = Some(obs.provider),
                freshness = obs.freshness,
                isOverride = obs.isOverride,
                overrideReason = obs.overrideReason
              )
            case None =>
              FxRateRowView(
                baseCurrency = c.code,
                quoteCurrency = target,
                rate = None,
                effectiveDate = None,
                observedAt = None,
                provider = None,
                freshness = MarketCalendar.Unavailable,
                isOverride = false,
                overrideReason = None
              )
          }
        }
        ovs <- FxRepo.listOverrides(p.tenantId)
      } yield FxStatusView(asOf, target, rows, ovs.map(ovView))
    ).transact(xa)
  }

  def convert(xa: Transactor[IO], p: Principal, r: ConvertReq): IO[Out[Conversion]] = {
    val on = r.on.getOrElse(LocalDate.now())
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        if (!a.can(Actions.byKey("fx:view"))) (Left(forbidden): Out[Conversion]).pure[ConnectionIO]
        else
          FxRepo.resolveCrossRateOn(Some(p.tenantId), r.from, r.to, on).map {
            case None => Left(noRate)
            case Some(obs) =>
              Right(
                Conversion(
                  amountMinor = r.amountMinor,
                  from = r.from,
                  convertedMinor = FxService.convertMinor(r.amountMinor, obs.rate),
                  to = r.to,
                  rate = obs.rate,
                  asOf = on,
                  label = label(obs.rate, obs.effectiveDate),
                  effectiveDate = Some(obs.effectiveDate),
                  provider = Some(obs.provider),
                  freshness = obs.freshness,
                  isOverride = obs.isOverride
                )
              )
          }
      }
      .transact(xa)
  }

  def rollup(xa: Transactor[IO], p: Principal, r: RollupReq): IO[Out[Rollup]] = {
    val on = r.on.getOrElse(LocalDate.now())
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        if (!a.can(Actions.byKey("fx:view"))) (Left(forbidden): Out[Rollup]).pure[ConnectionIO]
        else {
          val byCcy = r.lines.groupMapReduce(_.currency)(_.amountMinor)(_ + _)
          byCcy.toList
            .traverse { case (ccy, native) =>
              FxRepo.resolveCrossRateOn(Some(p.tenantId), ccy, r.target, on).map(obsOpt => (ccy, native, obsOpt))
            }
            .map { rows =>
              val converted = rows.collect { case (c, n, Some(obs)) =>
                BreakdownRow(
                  currency = c,
                  nativeMinor = n,
                  convertedMinor = FxService.convertMinor(n, obs.rate),
                  rate = obs.rate,
                  effectiveDate = Some(obs.effectiveDate),
                  provider = Some(obs.provider),
                  freshness = obs.freshness,
                  isOverride = obs.isOverride
                )
              }
              val missing = rows.collect { case (c, _, None) => c }.sorted
              val total = converted.map(_.convertedMinor).sum
              val combinedFreshness =
                if (missing.nonEmpty) MarketCalendar.Unavailable
                else converted.map(_.freshness).foldLeft(MarketCalendar.Fresh)(MarketCalendar.combineFreshness)
              Right(
                Rollup(
                  r.target,
                  total,
                  on,
                  s"≈ ${r.target} dated estimate at $on rate",
                  converted.sortBy(_.currency),
                  missing,
                  combinedFreshness
                )
              ): Out[Rollup]
            }
        }
      }
      .transact(xa)
  }

  def refreshRates(xa: Transactor[IO], p: Principal): IO[Out[RefreshResult]] =
    if (p.role != "principal" && p.role != "manager")
      MutationBoundary
        .deny[ApiError, RefreshResult](
          p,
          "fx.refresh_rates",
          "fx_rates",
          err = (StatusCode.Forbidden, ApiError(403, "forbidden", "Only a manager can refresh FX rates."))
        )
        .transact(xa)
    else
      FxRefresher
        .refreshAll(xa, StubFxRates)
        .flatMap { n =>
          MutationBoundary
            .audited(p, "fx.refresh_rates", "fx_rates", None, Json.obj("updated" -> n.asJson))(
              RefreshResult(n).pure[ConnectionIO]
            )
            .transact(xa)
            .map(Right(_): Out[RefreshResult])
        }

  def refreshLive(
      xa: Transactor[IO],
      p: Principal,
      backfillDaysOpt: Option[Int] = None,
      provider: LiveFxProvider = HttpEcbFxProvider.fromEnv()
  ): IO[Out[RefreshResult]] = {
    val days = backfillDaysOpt.getOrElse(1)
    if (days < 1 || days > 365) IO.pure(Left(badReq("backfillDays must be between 1 and 365")))
    else if (p.role != "principal" && p.role != "manager")
      MutationBoundary
        .deny[ApiError, RefreshResult](
          p,
          "fx.refresh",
          "fx_rates",
          detail = Json.obj("backfillDays" -> days.asJson),
          err = (StatusCode.Forbidden, ApiError(403, "forbidden", "Only a manager or principal can refresh FX rates."))
        )
        .transact(xa)
    else
      HttpEcbFxProvider.refreshAndBackfill(xa, provider, days).flatMap {
        case Left(FxProviderError.RateLimited(msg)) => IO.pure(Left(rateLimited(msg)))
        case Left(FxProviderError.ProviderUnavailable(msg)) => IO.pure(Left(badGateway(msg)))
        case Left(FxProviderError.MalformedFeed(msg)) => IO.pure(Left(badGateway(msg)))
        case Right(summary) =>
          MutationBoundary
            .audited(
              p,
              "fx.refresh",
              "fx_rates",
              None,
              Json.obj(
                "provider" -> summary.provider.asJson,
                "backfillDaysRequested" -> days.asJson,
                "daysBackfilled" -> summary.daysBackfilled.asJson,
                "updated" -> summary.updated.asJson
              )
            )(RefreshResult(summary.updated, summary.daysBackfilled, summary.provider).pure[ConnectionIO])
            .transact(xa)
            .map(Right(_): Out[RefreshResult])
      }
  }

  def setOverride(
      xa: Transactor[IO],
      p: Principal,
      req: CreateFxOverrideReq
  ): IO[Out[FxOverrideView]] = {
    val base = req.baseCurrency.trim.toUpperCase
    val quote = req.quoteCurrency.trim.toUpperCase
    val rsn = req.reason.trim
    val eff = req.effectiveDate.getOrElse(LocalDate.now())
    if (base.length != 3 || quote.length != 3)
      IO.pure(Left(badReq("baseCurrency and quoteCurrency must be 3-letter ISO codes")))
    else if (base == quote) IO.pure(Left(badReq("baseCurrency and quoteCurrency must differ")))
    else if (req.rate <= 0.0 || req.rate.isNaN || req.rate.isInfinite) IO.pure(Left(badReq("rate must be > 0")))
    else if (rsn.isEmpty) IO.pure(Left(badReq("reason is required for an FX override")))
    else if (p.role != "principal")
      MutationBoundary
        .deny[ApiError, FxOverrideView](
          p,
          "fx.override.set",
          "tenant_fx_override",
          detail = Json.obj("baseCurrency" -> base.asJson, "quoteCurrency" -> quote.asJson, "rate" -> req.rate.asJson),
          err = principalOnly
        )
        .transact(xa)
    else
      MutationBoundary
        .auditedResult(p, "fx.override.set", "tenant_fx_override")(
          FxRepo.upsertOverride(p.tenantId, base, quote, req.rate, eff, rsn, p.userId).map(ovView)
        )(
          targetIdOf = v => Some(v.id),
          detailOf = v =>
            Json.obj(
              "baseCurrency" -> v.baseCurrency.asJson,
              "quoteCurrency" -> v.quoteCurrency.asJson,
              "rate" -> v.rate.asJson,
              "effectiveDate" -> v.effectiveDate.toString.asJson,
              "reason" -> v.reason.asJson
            )
        )
        .transact(xa)
        .map(Right(_): Out[FxOverrideView])
  }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val currenciesEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "currencies")
    .errorOut(err)
    .out(jsonBody[List[CurrencyView]])
    .summary("Active currencies")

  val ratesEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "fx" / "rates")
    .in(query[Option[LocalDate]]("asOf"))
    .in(query[Option[String]]("target"))
    .errorOut(err)
    .out(jsonBody[FxStatusView])
    .summary("Resolved FX rates with provider, effective date, calendar freshness, and tenant overrides")

  val convertEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "fx" / "convert")
    .in(jsonBody[ConvertReq])
    .errorOut(err)
    .out(jsonBody[Conversion])
    .summary("Convert an amount at the rate on a date")

  val rollupEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "fx" / "rollup")
    .in(jsonBody[RollupReq])
    .errorOut(err)
    .out(jsonBody[Rollup])
    .summary("Roll multi-currency lines up to a target (with per-currency breakdown)")

  val refreshEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "fx" / "refresh-rates")
    .errorOut(err)
    .out(jsonBody[RefreshResult])
    .summary("Refresh today's FX rates from the rate source (Manager+)")

  val liveRefreshEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "fx" / "refresh")
    .in(query[Option[Int]]("backfillDays"))
    .errorOut(err)
    .out(jsonBody[RefreshResult])
    .summary("Refresh ECB daily or 90-day historical FX rates with retry and TTL caching (Manager+)")

  val overrideEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "fx" / "overrides")
    .in(jsonBody[CreateFxOverrideReq])
    .errorOut(err)
    .out(jsonBody[FxOverrideView])
    .summary("Record an audited tenant-scoped manual FX rate override (Principal-only)")

  def serverEndpoints(
      a: Auth,
      xa: Transactor[IO],
      liveProvider: LiveFxProvider = HttpEcbFxProvider.fromEnv()
  ): List[ServerEndpoint[Any, IO]] = List(
    currenciesEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => currencies(xa, p)),
    ratesEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (asOf, tgt) => ratesStatus(xa, p, asOf, tgt) }),
    convertEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: ConvertReq) => convert(xa, p, r)),
    rollupEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: RollupReq) => rollup(xa, p, r)),
    refreshEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => refreshRates(xa, p)),
    liveRefreshEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (days: Option[Int]) => refreshLive(xa, p, days, liveProvider)),
    overrideEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (req: CreateFxOverrideReq) => setOverride(xa, p, req))
  )

  val endpoints: List[AnyEndpoint] = List(
    currenciesEndpoint,
    ratesEndpoint,
    convertEndpoint,
    rollupEndpoint,
    refreshEndpoint,
    liveRefreshEndpoint,
    overrideEndpoint
  )
}
