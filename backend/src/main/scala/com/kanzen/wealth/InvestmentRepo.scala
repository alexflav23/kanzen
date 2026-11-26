package com.kanzen.wealth

import cats.syntax.all._
import com.kanzen.fx.MarketCalendar
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.{Instant, LocalDate}
import java.util.UUID

final case class Security(id: UUID, symbol: String, name: String, currency: String, assetClass: String)

final case class ResolvedSecurityQuote(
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

final case class TenantSecurityPriceOverride(
    id: UUID,
    tenantId: UUID,
    securityId: UUID,
    priceMinor: Long,
    currency: String,
    effectiveDate: LocalDate,
    reason: String,
    createdBy: UUID,
    createdAt: Instant
)

final case class Holding(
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

final case class OpenLot(id: UUID, quantity: Double, costBasisMinor: Long, acquiredOn: LocalDate)

/** F40 / #16 — cost-basis lot accounting, FIFO closes, time-series security prices with provenance + calendar-aware
  * staleness, and Principal-only tenant-scoped price overrides. Records investments; never executes trades.
  */
object InvestmentService {

  /** Allocate `sellQty` across FIFO-ordered open lots → (lotId, qtyClosed, costOfClosed) per touched lot. */
  def fifoClose(lots: List[OpenLot], sellQty: Double): List[(UUID, Double, Long)] = {
    def go(remaining: Double, ls: List[OpenLot], acc: List[(UUID, Double, Long)]): List[(UUID, Double, Long)] =
      if (remaining <= 1e-9 || ls.isEmpty) acc.reverse
      else {
        val lot = ls.head
        val take = math.min(remaining, lot.quantity)
        val cost = math.round(lot.costBasisMinor * (take / lot.quantity))
        go(remaining - take, ls.tail, (lot.id, take, cost) :: acc)
      }
    go(sellQty, lots.sortBy(_.acquiredOn.toEpochDay), Nil)
  }
}

object InvestmentRepo {
  private val overrideCols =
    fr"id, tenant_id, security_id, price_minor, currency, effective_date, reason, created_by, created_at"

  def createSecurity(
      symbol: String,
      name: String,
      currency: String,
      assetClass: String,
      tenantId: Option[UUID] = None
  ): ConnectionIO[UUID] =
    sql"""insert into securities (tenant_id, symbol, name, currency, asset_class)
          values ($tenantId, $symbol, $name, $currency, $assetClass) returning id"""
      .query[UUID]
      .unique

  /** Securities visible to `tenantId`: shared market tickers (`tenant_id is null`) plus custom securities created in
    * `tenantId`.
    */
  def securities(tenantId: UUID): ConnectionIO[List[Security]] =
    sql"""select id, symbol, name, currency, asset_class from securities
          where tenant_id is null or tenant_id = $tenantId order by symbol"""
      .query[Security]
      .to[List]

  /** Background quote-refresh worker iterates all registered tickers. */
  def securities: ConnectionIO[List[Security]] =
    sql"select id, symbol, name, currency, asset_class from securities order by symbol".query[Security].to[List]

  def findSecurity(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[Security]] =
    sql"""select id, symbol, name, currency, asset_class from securities
          where id = $id and (tenant_id is null or tenant_id = $tenantId)"""
      .query[Security]
      .option

  def securityExists(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from securities where id = $id and (tenant_id is null or tenant_id = $tenantId))"
      .query[Boolean]
      .unique

  def setPrice(securityId: UUID, priceMinor: Long, asOf: LocalDate, source: String = "manual"): ConnectionIO[Int] =
    sql"""insert into security_prices (security_id, price_minor, as_of, effective_date, source, provider, observed_at)
          values ($securityId, $priceMinor, $asOf, $asOf, $source, $source, now())
          on conflict (security_id, as_of) do update set
            price_minor = excluded.price_minor,
            effective_date = excluded.effective_date,
            source = excluded.source,
            provider = excluded.provider,
            observed_at = now()""".update.run

  def upsertPriceObservation(
      securityId: UUID,
      priceMinor: Long,
      effectiveDate: LocalDate,
      observedAt: Instant,
      provider: String,
      source: String = "market"
  ): ConnectionIO[Int] =
    sql"""insert into security_prices (security_id, price_minor, as_of, effective_date, source, provider, observed_at)
          values ($securityId, $priceMinor, $effectiveDate, $effectiveDate, $source, $provider, $observedAt)
          on conflict (security_id, as_of) do update set
            price_minor = excluded.price_minor,
            effective_date = excluded.effective_date,
            source = excluded.source,
            provider = excluded.provider,
            observed_at = excluded.observed_at""".update.run

  def latestPrice(securityId: UUID): ConnectionIO[Option[Long]] =
    sql"select price_minor from security_prices where security_id = $securityId order by as_of desc limit 1"
      .query[Long]
      .option

  def upsertPriceOverride(
      tenantId: UUID,
      securityId: UUID,
      priceMinor: Long,
      currency: String,
      effectiveDate: LocalDate,
      reason: String,
      createdBy: UUID
  ): ConnectionIO[TenantSecurityPriceOverride] =
    (fr"""insert into tenant_security_price_overrides (
            tenant_id, security_id, price_minor, currency, effective_date, reason, created_by
          )
          values ($tenantId, $securityId, $priceMinor, ${currency.trim.toUpperCase}, $effectiveDate, ${reason.trim}, $createdBy)
          on conflict (tenant_id, security_id, effective_date) do update set
            price_minor = excluded.price_minor,
            currency = excluded.currency,
            reason = excluded.reason,
            created_by = excluded.created_by,
            created_at = now()
          returning""" ++ overrideCols).query[TenantSecurityPriceOverride].unique

  def resolveQuoteForSecurity(
      sec: Security,
      tenantId: UUID,
      asOf: LocalDate = LocalDate.now()
  ): ConnectionIO[ResolvedSecurityQuote] = {
    val ovQ =
      sql"""select price_minor, effective_date, created_at, reason
            from tenant_security_price_overrides
            where tenant_id = $tenantId and security_id = ${sec.id} and effective_date <= $asOf
            order by effective_date desc limit 1"""
        .query[(Long, LocalDate, Instant, String)]
        .option
    val mktQ =
      sql"""select price_minor, effective_date, observed_at, provider
            from security_prices
            where security_id = ${sec.id} and as_of <= $asOf
            order by as_of desc limit 1"""
        .query[(Long, LocalDate, Instant, String)]
        .option

    (ovQ, mktQ).mapN { (ovOpt, mktOpt) =>
      val chosen: Option[(Long, LocalDate, Instant, String, Boolean, Option[String])] = (ovOpt, mktOpt) match {
        case (Some((op, od, oa, orsn)), Some((mp, md, ma, mprov))) =>
          if (!od.isBefore(md)) Some((op, od, oa, "tenant_override", true, Some(orsn)))
          else Some((mp, md, ma, mprov, false, None))
        case (Some((op, od, oa, orsn)), None) =>
          Some((op, od, oa, "tenant_override", true, Some(orsn)))
        case (None, Some((mp, md, ma, mprov))) =>
          Some((mp, md, ma, mprov, false, None))
        case (None, None) => None
      }
      chosen match {
        case None =>
          ResolvedSecurityQuote(
            securityId = sec.id,
            symbol = sec.symbol,
            name = sec.name,
            currency = sec.currency,
            priceMinor = None,
            effectiveDate = None,
            observedAt = None,
            provider = None,
            freshness = MarketCalendar.Unavailable,
            isOverride = false,
            overrideReason = None
          )
        case Some((pm, eff, obsAt, prov, isOv, rsnOpt)) =>
          ResolvedSecurityQuote(
            securityId = sec.id,
            symbol = sec.symbol,
            name = sec.name,
            currency = sec.currency,
            priceMinor = Some(pm),
            effectiveDate = Some(eff),
            observedAt = Some(obsAt),
            provider = Some(prov),
            freshness = MarketCalendar.freshness(Some(eff), asOf),
            isOverride = isOv,
            overrideReason = rsnOpt
          )
      }
    }
  }

  def resolveAllQuotes(tenantId: UUID, asOf: LocalDate = LocalDate.now()): ConnectionIO[List[ResolvedSecurityQuote]] =
    securities(tenantId).flatMap(_.traverse(sec => resolveQuoteForSecurity(sec, tenantId, asOf)))

  def buy(
      ownerId: UUID,
      entityId: UUID,
      securityId: UUID,
      quantity: Double,
      costBasisMinor: Long,
      acquiredOn: LocalDate,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into investment_lots (tenant_id, owner_id, entity_id, security_id, quantity, cost_basis_minor, acquired_on)
          values ($tenantId, $ownerId, $entityId, $securityId, $quantity, $costBasisMinor, $acquiredOn) returning id"""
      .query[UUID]
      .unique

  def openLots(entityId: UUID, securityId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[OpenLot]] =
    sql"""select id, quantity, cost_basis_minor, acquired_on from investment_lots
          where entity_id = $entityId and security_id = $securityId and tenant_id = $tenantId and status = 'open'
          order by acquired_on"""
      .query[OpenLot]
      .to[List]

  def closeLot(
      lotId: UUID,
      qtyClosed: Double,
      proceedsMinor: Long,
      realizedGainMinor: Long,
      on: LocalDate,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""update investment_lots set status = 'closed', closed_on = $on, quantity = quantity - $qtyClosed,
            proceeds_minor = coalesce(proceeds_minor,0) + $proceedsMinor,
            realized_gain_minor = coalesce(realized_gain_minor,0) + $realizedGainMinor
          where id = $lotId and tenant_id = $tenantId""".update.run

  /** Open holdings per security for an entity within `tenantId`, valued at the resolved observation `<= asOf`
    * (preferring tenant-scoped Principal override when present; never fabricating a quote when unavailable).
    */
  def holdings(
      ownerId: UUID,
      entityId: Option[UUID],
      tenantId: UUID = Tenant.DefaultId,
      asOf: LocalDate = LocalDate.now()
  ): ConnectionIO[List[Holding]] = {
    val ent = entityId.map(e => fr"and l.entity_id = $e").getOrElse(Fragment.empty)
    val baseQ =
      (fr"""select l.security_id, sec.symbol, sec.name, sec.currency, sec.asset_class,
                   sum(l.quantity)::double precision, sum(l.cost_basis_minor)::bigint
            from investment_lots l join securities sec on sec.id = l.security_id
            where l.status = 'open' and l.owner_id = $ownerId and l.tenant_id = $tenantId""" ++ ent ++
        fr"group by l.security_id, sec.symbol, sec.name, sec.currency, sec.asset_class order by sec.symbol")
        .query[(UUID, String, String, String, String, Double, Long)]
        .to[List]

    baseQ.flatMap { rows =>
      rows.traverse { case (sid, sym, nm, ccy, ac, qty, cost) =>
        resolveQuoteForSecurity(Security(sid, sym, nm, ccy, ac), tenantId, asOf).map { q =>
          val mkt = q.priceMinor.map(p => math.round(qty * p)).getOrElse(0L)
          Holding(
            securityId = sid,
            symbol = sym,
            quantity = qty,
            costBasisMinor = cost,
            marketValueMinor = mkt,
            unrealizedGainMinor = mkt - cost,
            priceMinor = q.priceMinor,
            priceEffectiveDate = q.effectiveDate,
            priceObservedAt = q.observedAt,
            priceProvider = q.provider,
            freshness = q.freshness,
            isOverride = q.isOverride
          )
        }
      }
    }
  }

  /** Total market value of open holdings within `tenantId` (feeds net worth). */
  def holdingsValue(ownerId: UUID, entityId: Option[UUID], tenantId: UUID = Tenant.DefaultId): ConnectionIO[Long] =
    holdings(ownerId, entityId, tenantId).map(_.map(_.marketValueMinor).sum)
}
