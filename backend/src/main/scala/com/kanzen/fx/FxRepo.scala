package com.kanzen.fx

import cats.syntax.all._
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.{Instant, LocalDate}
import java.util.UUID

final case class Currency(code: String, symbol: Option[String], decimals: Int)

final case class FxObservation(
    baseCurrency: String,
    quoteCurrency: String,
    rate: Double,
    effectiveDate: LocalDate,
    observedAt: Instant,
    provider: String,
    freshness: String,
    isOverride: Boolean,
    overrideReason: Option[String] = None
)

final case class TenantFxOverride(
    id: UUID,
    tenantId: UUID,
    baseCurrency: String,
    quoteCurrency: String,
    rate: Double,
    effectiveDate: LocalDate,
    reason: String,
    createdBy: UUID,
    createdAt: Instant
)

/** F37 / #16 — convert at the rate on the transaction's own date (rounded; native stays truth), with provenance
  * (`provider`, `observed_at`, `effective_date`), calendar-aware freshness, and tenant-scoped Principal overrides.
  */
object FxService {

  /** Our reporting/base currency (configurable; default GBP). */
  val Base = "GBP"

  def convertMinor(amountMinor: Long, rate: Double): Long = math.round(amountMinor * rate)

  /** Cross rate from→to via the base: 1 from = (fromToBase / toToBase) to. (`*ToBase` = 1 unit of that currency
    * expressed in base; base→base = 1.0.)
    */
  def cross(fromToBase: Double, toToBase: Double): Double = fromToBase / toToBase
}

object FxRepo {
  import FxService.Base

  private val overrideCols =
    fr"id, tenant_id, base_currency, quote_currency, rate, effective_date, reason, created_by, created_at"

  def addRate(
      base: String,
      quote: String,
      rate: Double,
      asOf: LocalDate,
      source: String = "manual"
  ): ConnectionIO[Int] =
    sql"""insert into fx_rates (base, quote, rate, as_of, effective_date, source, provider, observed_at)
          values ($base, $quote, $rate, $asOf, $asOf, $source, $source, now())
          on conflict (base, quote, as_of) do update set
            rate = excluded.rate,
            effective_date = excluded.effective_date,
            source = excluded.source,
            provider = excluded.provider,
            observed_at = now()""".update.run

  def upsertObservation(
      base: String,
      quote: String,
      rate: Double,
      effectiveDate: LocalDate,
      observedAt: Instant,
      provider: String
  ): ConnectionIO[Int] =
    sql"""insert into fx_rates (base, quote, rate, as_of, effective_date, source, provider, observed_at)
          values ($base, $quote, $rate, $effectiveDate, $effectiveDate, $provider, $provider, $observedAt)
          on conflict (base, quote, as_of) do update set
            rate = excluded.rate,
            effective_date = excluded.effective_date,
            source = excluded.source,
            provider = excluded.provider,
            observed_at = excluded.observed_at""".update.run

  /** The rate effective ON a given date = the latest snapshot on-or-before it (nearest prior). */
  def rateOn(base: String, quote: String, on: LocalDate): ConnectionIO[Option[Double]] =
    sql"select rate from fx_rates where base = $base and quote = $quote and as_of <= $on order by as_of desc limit 1"
      .query[Double]
      .option

  /** 1 unit of `currency` expressed in our base, on a date (base→base = 1.0). */
  def toBaseOn(currency: String, on: LocalDate): ConnectionIO[Option[Double]] =
    if (currency == Base) Option(1.0).pure[ConnectionIO] else rateOn(currency, Base, on)

  /** The rate to convert `amount in from` → `to` on a date (triangulated via base). */
  def crossRateOn(from: String, to: String, on: LocalDate): ConnectionIO[Option[Double]] =
    if (from == to) Option(1.0).pure[ConnectionIO]
    else (toBaseOn(from, on), toBaseOn(to, on)).mapN((f, t) => (f, t).mapN(FxService.cross))

  def upsertOverride(
      tenantId: UUID,
      baseCurrency: String,
      quoteCurrency: String,
      rate: Double,
      effectiveDate: LocalDate,
      reason: String,
      createdBy: UUID
  ): ConnectionIO[TenantFxOverride] = {
    val b = baseCurrency.trim.toUpperCase
    val q = quoteCurrency.trim.toUpperCase
    (fr"""insert into tenant_fx_overrides (
            tenant_id, base_currency, quote_currency, rate, effective_date, reason, created_by
          )
          values ($tenantId, $b, $q, $rate, $effectiveDate, ${reason.trim}, $createdBy)
          on conflict (tenant_id, base_currency, quote_currency, effective_date) do update set
            rate = excluded.rate,
            reason = excluded.reason,
            created_by = excluded.created_by,
            created_at = now()
          returning""" ++ overrideCols).query[TenantFxOverride].unique
  }

  def listOverrides(tenantId: UUID): ConnectionIO[List[TenantFxOverride]] =
    (fr"select" ++ overrideCols ++ fr"from tenant_fx_overrides where tenant_id = $tenantId order by effective_date desc, base_currency, quote_currency")
      .query[TenantFxOverride]
      .to[List]

  private def findOverrideOn(
      tenantId: UUID,
      base: String,
      quote: String,
      on: LocalDate
  ): ConnectionIO[Option[FxObservation]] = {
    val directQ =
      sql"""select rate, effective_date, created_at, reason
            from tenant_fx_overrides
            where tenant_id = $tenantId and base_currency = $base and quote_currency = $quote and effective_date <= $on
            order by effective_date desc limit 1"""
        .query[(Double, LocalDate, Instant, String)]
        .option
    val inverseQ =
      sql"""select rate, effective_date, created_at, reason
            from tenant_fx_overrides
            where tenant_id = $tenantId and base_currency = $quote and quote_currency = $base and effective_date <= $on
            order by effective_date desc limit 1"""
        .query[(Double, LocalDate, Instant, String)]
        .option
    (directQ, inverseQ).mapN { (dOpt, invOpt) =>
      val chosen = (dOpt, invOpt) match {
        case (Some(d), Some(inv)) =>
          if (!d._2.isBefore(inv._2)) Some((d._1, d._2, d._3, d._4))
          else Some((1.0 / inv._1, inv._2, inv._3, inv._4))
        case (Some(d), None) => Some((d._1, d._2, d._3, d._4))
        case (None, Some(inv)) if inv._1 > 0.0 => Some((1.0 / inv._1, inv._2, inv._3, inv._4))
        case _ => None
      }
      chosen.map { case (r, eff, obsAt, rsn) =>
        FxObservation(
          baseCurrency = base,
          quoteCurrency = quote,
          rate = r,
          effectiveDate = eff,
          observedAt = obsAt,
          provider = "tenant_override",
          freshness = MarketCalendar.freshness(Some(eff), on),
          isOverride = true,
          overrideReason = Some(rsn)
        )
      }
    }
  }

  private def findMarketOn(base: String, quote: String, on: LocalDate): ConnectionIO[Option[FxObservation]] =
    sql"""select rate, effective_date, observed_at, provider
          from fx_rates
          where base = $base and quote = $quote and as_of <= $on
          order by as_of desc limit 1"""
      .query[(Double, LocalDate, Instant, String)]
      .option
      .map(_.map { case (r, eff, obsAt, prov) =>
        FxObservation(
          baseCurrency = base,
          quoteCurrency = quote,
          rate = r,
          effectiveDate = eff,
          observedAt = obsAt,
          provider = prov,
          freshness = MarketCalendar.freshness(Some(eff), on),
          isOverride = false,
          overrideReason = None
        )
      })

  def resolveDirectOn(
      tenantId: Option[UUID],
      base: String,
      quote: String,
      on: LocalDate
  ): ConnectionIO[Option[FxObservation]] = {
    val b = base.trim.toUpperCase
    val q = quote.trim.toUpperCase
    if (b == q)
      Option(
        FxObservation(b, q, 1.0, on, Instant.EPOCH, "identity", MarketCalendar.Fresh, isOverride = false)
      ).pure[ConnectionIO]
    else
      for {
        ovOpt <- tenantId.fold(Option.empty[FxObservation].pure[ConnectionIO])(tid => findOverrideOn(tid, b, q, on))
        mktOpt <- findMarketOn(b, q, on)
      } yield (ovOpt, mktOpt) match {
        case (Some(ov), Some(mkt)) => if (!ov.effectiveDate.isBefore(mkt.effectiveDate)) Some(ov) else Some(mkt)
        case (Some(ov), None) => Some(ov)
        case (None, Some(mkt)) => Some(mkt)
        case (None, None) => None
      }
  }

  /** Resolve `from -> to` rate as of `on` (`effective_date <= on`), preferring tenant overrides for `tenantId` when
    * present, triangulating via `GBP` when needed, and NEVER fabricating a rate when no observation exists.
    */
  def resolveCrossRateOn(
      tenantId: Option[UUID],
      from: String,
      to: String,
      on: LocalDate
  ): ConnectionIO[Option[FxObservation]] = {
    val f = from.trim.toUpperCase
    val t = to.trim.toUpperCase
    if (f == t)
      Option(
        FxObservation(f, t, 1.0, on, Instant.EPOCH, "identity", MarketCalendar.Fresh, isOverride = false)
      ).pure[ConnectionIO]
    else
      for {
        directOv <- tenantId.fold(Option.empty[FxObservation].pure[ConnectionIO])(tid => findOverrideOn(tid, f, t, on))
        fromLeg <- resolveDirectOn(tenantId, f, Base, on)
        toLeg <- resolveDirectOn(tenantId, t, Base, on)
      } yield {
        val triangulatedOpt = (fromLeg, toLeg).mapN { (fl, tl) =>
          val eff =
            if (fl.provider == "identity") tl.effectiveDate
            else if (tl.provider == "identity") fl.effectiveDate
            else if (fl.effectiveDate.isBefore(tl.effectiveDate)) fl.effectiveDate
            else tl.effectiveDate
          val obs =
            if (fl.observedAt.isAfter(tl.observedAt)) fl.observedAt else tl.observedAt
          val prov =
            if (fl.isOverride || tl.isOverride) "tenant_override"
            else if (fl.provider == "identity") tl.provider
            else fl.provider
          FxObservation(
            baseCurrency = f,
            quoteCurrency = t,
            rate = FxService.cross(fl.rate, tl.rate),
            effectiveDate = eff,
            observedAt = obs,
            provider = prov,
            freshness = MarketCalendar.combineFreshness(fl.freshness, tl.freshness),
            isOverride = fl.isOverride || tl.isOverride,
            overrideReason = fl.overrideReason.orElse(tl.overrideReason)
          )
        }
        (directOv, triangulatedOpt) match {
          case (Some(dov), Some(tri)) => if (!dov.effectiveDate.isBefore(tri.effectiveDate)) Some(dov) else Some(tri)
          case (Some(dov), None) => Some(dov)
          case (None, Some(tri)) => Some(tri)
          case (None, None) => None
        }
      }
  }

  def currencies: ConnectionIO[List[Currency]] =
    sql"select code, symbol, decimals from currencies where active order by code".query[Currency].to[List]
}
