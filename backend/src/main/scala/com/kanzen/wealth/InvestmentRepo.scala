package com.kanzen.wealth

import cats.syntax.all._
import com.kanzen.fx.MarketCalendar
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json
import io.circe.syntax._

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
    isOverride: Boolean = false,
    currency: String = "GBP"
)

final case class OpenLot(id: UUID, quantity: Double, costBasisMinor: Long, acquiredOn: LocalDate)

final case class InvestmentDistribution(
    id: UUID,
    tenantId: UUID,
    ownerId: Option[UUID],
    entityId: UUID,
    securityId: UUID,
    symbol: String,
    kind: String,
    grossAmountMinor: Long,
    withholdingTaxMinor: Long,
    netAmountMinor: Long,
    currency: String,
    reinvestedQuantity: Option[Double],
    reinvestedLotId: Option[UUID],
    exDate: Option[LocalDate],
    paidOn: LocalDate,
    notes: Option[String],
    createdAt: Instant
)

final case class LotAdjustmentAudit(
    lotId: UUID,
    acquiredOn: LocalDate,
    oldQuantity: Double,
    newQuantity: Double,
    oldCostBasisMinor: Long,
    newCostBasisMinor: Long,
    spawnedChildLotId: Option[UUID]
)

final case class CorporateActionRecord(
    id: UUID,
    tenantId: UUID,
    ownerId: Option[UUID],
    entityId: UUID,
    securityId: UUID,
    symbol: String,
    targetSecurityId: Option[UUID],
    actionType: String,
    effectiveDate: LocalDate,
    ratioNumerator: Double,
    ratioDenominator: Double,
    cashAmountMinor: Long,
    basisAllocationPct: Option[Double],
    lotAdjustments: Json,
    notes: Option[String],
    createdAt: Instant
)

final case class RealizedLotDisposal(
    lotId: UUID,
    entityId: Option[UUID],
    securityId: UUID,
    symbol: String,
    currency: String,
    acquiredOn: LocalDate,
    closedOn: LocalDate,
    costBasisClosedMinor: Long,
    proceedsMinor: Long,
    realizedGainMinor: Long
)

/** F40 / #16 / #21 — cost-basis lot accounting, FIFO closes, dividends/DRIP, corporate actions (`stock_split`,
  * `reverse_split`, `return_of_capital`, `spin_off`), time-series security prices with provenance + calendar-aware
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

  /** Pure calculation of lot quantity & cost-basis adjustments for a corporate action (#21). */
  def computeLotAdjustments(
      lots: List[OpenLot],
      actionType: String,
      ratioNumerator: Double,
      ratioDenominator: Double,
      cashAmountMinor: Long,
      basisAllocationPct: Option[Double]
  ): Either[String, List[(OpenLot, Double, Long, Option[(Double, Long)])]] = {
    if (ratioNumerator <= 0.0 || ratioDenominator <= 0.0)
      Left("ratioNumerator and ratioDenominator must be > 0")
    else if (lots.isEmpty)
      Right(Nil)
    else {
      val totalQty = lots.map(_.quantity).sum
      val factor = ratioNumerator / ratioDenominator
      actionType match {
        case "stock_split" | "reverse_split" =>
          Right(lots.map { l =>
            val cashShare =
              if (totalQty > 0 && cashAmountMinor > 0) math.round(cashAmountMinor * (l.quantity / totalQty)) else 0L
            val newQty = l.quantity * factor
            val newBasis = math.max(0L, l.costBasisMinor - cashShare)
            (l, newQty, newBasis, None)
          })
        case "return_of_capital" =>
          if (cashAmountMinor <= 0L) Left("return_of_capital requires positive cashAmountMinor")
          else
            Right(lots.map { l =>
              val rocShare = if (totalQty > 0) math.round(cashAmountMinor * (l.quantity / totalQty)) else 0L
              val newBasis = math.max(0L, l.costBasisMinor - rocShare)
              (l, l.quantity, newBasis, None)
            })
        case "spin_off" =>
          basisAllocationPct match {
            case Some(pct) if pct > 0.0 && pct <= 100.0 =>
              Right(lots.map { l =>
                val childBasis = math.round(l.costBasisMinor * (pct / 100.0))
                val parentBasis = math.max(0L, l.costBasisMinor - childBasis)
                val childQty = l.quantity * factor
                (l, l.quantity, parentBasis, Some((childQty, childBasis)))
              })
            case _ =>
              Left("spin_off requires basisAllocationPct in (0, 100]")
          }
        case other =>
          Left(s"unsupported corporate actionType '$other'")
      }
    }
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

  def securities(tenantId: UUID): ConnectionIO[List[Security]] =
    sql"""select id, symbol, name, currency, asset_class from securities
          where tenant_id is null or tenant_id = $tenantId order by symbol"""
      .query[Security]
      .to[List]

  def securities: ConnectionIO[List[Security]] =
    sql"select id, symbol, name, currency, asset_class from securities order by symbol".query[Security].to[List]

  def findSecurity(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[Security]] =
    sql"""select id, symbol, name, currency, asset_class from securities
          where id = $id and (tenant_id is null or tenant_id = $tenantId)"""
      .query[Security]
      .option

  def findSecurityBySymbol(symbol: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[Security]] =
    sql"""select id, symbol, name, currency, asset_class from securities
          where upper(symbol) = ${symbol.trim.toUpperCase}
            and (tenant_id = $tenantId or tenant_id is null)
          order by tenant_id nulls last limit 1"""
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
    sql"""insert into investment_lots (
            tenant_id, owner_id, entity_id, security_id, quantity, cost_basis_minor,
            initial_quantity, initial_cost_basis_minor, acquired_on
          )
          values (
            $tenantId, $ownerId, $entityId, $securityId, $quantity, $costBasisMinor,
            $quantity, $costBasisMinor, $acquiredOn
          )
          returning id"""
      .query[UUID]
      .unique

  def openLots(entityId: UUID, securityId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[OpenLot]] =
    sql"""select id, quantity::double precision, cost_basis_minor, acquired_on from investment_lots
          where entity_id = $entityId and security_id = $securityId and tenant_id = $tenantId and status = 'open'
          order by acquired_on, created_at"""
      .query[OpenLot]
      .to[List]

  /** Close (or partially close!) a FIFO lot while preserving remaining open shares & cost basis accurately! */
  def closeLot(
      lotId: UUID,
      qtyClosed: Double,
      proceedsMinor: Long,
      realizedGainMinor: Long,
      on: LocalDate,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""select quantity::double precision, cost_basis_minor from investment_lots
          where id = $lotId and tenant_id = $tenantId"""
      .query[(Double, Long)]
      .option
      .flatMap {
        case None => 0.pure[ConnectionIO]
        case Some((curQty, curBasis)) =>
          val remQty = curQty - qtyClosed
          val closedCost = proceedsMinor - realizedGainMinor
          if (remQty <= 1e-9) {
            sql"""update investment_lots
                  set status = 'closed',
                      closed_on = $on,
                      quantity = 0,
                      proceeds_minor = coalesce(proceeds_minor, 0) + $proceedsMinor,
                      realized_gain_minor = coalesce(realized_gain_minor, 0) + $realizedGainMinor
                  where id = $lotId and tenant_id = $tenantId""".update.run
          } else {
            // Partial FIFO close: reduce open lot's quantity & cost basis, and insert an immutable closed lot record for the sold slice!
            val remBasis = math.max(0L, curBasis - closedCost)
            for {
              n <- sql"""update investment_lots
                         set quantity = $remQty,
                             cost_basis_minor = $remBasis
                         where id = $lotId and tenant_id = $tenantId""".update.run
              _ <- sql"""insert into investment_lots (
                           tenant_id, owner_id, entity_id, security_id, quantity, cost_basis_minor,
                           initial_quantity, initial_cost_basis_minor, acquired_on, status, closed_on,
                           proceeds_minor, realized_gain_minor
                         )
                         select tenant_id, owner_id, entity_id, security_id, 0, $closedCost,
                                $qtyClosed, $closedCost, acquired_on, 'closed', $on,
                                $proceedsMinor, $realizedGainMinor
                         from investment_lots
                         where id = $lotId and tenant_id = $tenantId""".update.run
            } yield n
          }
      }

  /** Record a cash dividend, DRIP reinvested dividend, interest distribution, or return of capital (#21, #33). */
  def recordDistribution(
      ownerId: UUID,
      entityId: UUID,
      securityId: UUID,
      kind: String,
      grossAmountMinor: Long,
      withholdingTaxMinor: Long,
      currency: String,
      reinvestedQuantity: Option[Double],
      exDate: Option[LocalDate],
      paidOn: LocalDate,
      notes: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[InvestmentDistribution] = {
    val net = math.max(0L, grossAmountMinor - withholdingTaxMinor)
    val ccy = currency.trim.toUpperCase
    for {
      dripLotOpt <-
        if (kind == "reinvested_dividend" && reinvestedQuantity.exists(_ > 0.0))
          buy(ownerId, entityId, securityId, reinvestedQuantity.get, net, paidOn, tenantId).map(Option(_))
        else Option.empty[UUID].pure[ConnectionIO]
      _ <-
        if (kind == "return_of_capital" && net > 0L)
          openLots(entityId, securityId, tenantId).flatMap { lots =>
            val totalQty = lots.map(_.quantity).sum
            if (totalQty <= 0.0) ().pure[ConnectionIO]
            else
              lots.traverse_ { l =>
                val shareRoc = math.round(net * (l.quantity / totalQty))
                val nextBasis = math.max(0L, l.costBasisMinor - shareRoc)
                sql"update investment_lots set cost_basis_minor = $nextBasis where id = ${l.id} and tenant_id = $tenantId".update.run
              }
          }
        else ().pure[ConnectionIO]
      distId <- sql"""insert into investment_distributions (
                        tenant_id, owner_id, entity_id, security_id, kind, gross_amount_minor,
                        withholding_tax_minor, net_amount_minor, currency, reinvested_quantity,
                        reinvested_lot_id, ex_date, paid_on, notes
                      )
                      values (
                        $tenantId, $ownerId, $entityId, $securityId, $kind, $grossAmountMinor,
                        $withholdingTaxMinor, $net, $ccy, $reinvestedQuantity,
                        $dripLotOpt, $exDate, $paidOn, $notes
                      )
                      returning id""".query[UUID].unique
      created <- findDistribution(distId, tenantId)
    } yield created
  }

  private def findDistribution(id: UUID, tenantId: UUID): ConnectionIO[InvestmentDistribution] =
    sql"""select d.id, d.tenant_id, d.owner_id, d.entity_id, d.security_id, s.symbol, d.kind,
                 d.gross_amount_minor, d.withholding_tax_minor, d.net_amount_minor, d.currency,
                 d.reinvested_quantity::double precision, d.reinvested_lot_id, d.ex_date, d.paid_on,
                 d.notes, d.created_at
          from investment_distributions d
          join securities s on s.id = d.security_id
          where d.id = $id and d.tenant_id = $tenantId"""
      .query[InvestmentDistribution]
      .unique

  def listDistributions(
      ownerId: UUID,
      entityId: Option[UUID],
      securityId: Option[UUID] = None,
      fromOpt: Option[LocalDate] = None,
      toOpt: Option[LocalDate] = None,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[InvestmentDistribution]] = {
    val eCond = entityId.fold(Fragment.empty)(e => fr"and d.entity_id = $e")
    val sCond = securityId.fold(Fragment.empty)(s => fr"and d.security_id = $s")
    val fCond = fromOpt.fold(Fragment.empty)(f => fr"and d.paid_on >= $f")
    val tCond = toOpt.fold(Fragment.empty)(t => fr"and d.paid_on <= $t")
    (fr"""select d.id, d.tenant_id, d.owner_id, d.entity_id, d.security_id, s.symbol, d.kind,
                 d.gross_amount_minor, d.withholding_tax_minor, d.net_amount_minor, d.currency,
                 d.reinvested_quantity::double precision, d.reinvested_lot_id, d.ex_date, d.paid_on,
                 d.notes, d.created_at
          from investment_distributions d
          join securities s on s.id = d.security_id
          where d.owner_id = $ownerId and d.tenant_id = $tenantId""" ++ eCond ++ sCond ++ fCond ++ tCond ++
      fr"order by d.paid_on desc, d.created_at desc")
      .query[InvestmentDistribution]
      .to[List]
  }

  /** Apply a corporate action (`stock_split`, `reverse_split`, `return_of_capital`, `spin_off`) deterministically to
    * open FIFO lots held on or before `effectiveDate`, preserving audit history (#21).
    */
  def applyCorporateAction(
      ownerId: UUID,
      entityId: UUID,
      securityId: UUID,
      targetSecurityId: Option[UUID],
      actionType: String,
      effectiveDate: LocalDate,
      ratioNumerator: Double,
      ratioDenominator: Double,
      cashAmountMinor: Long,
      basisAllocationPct: Option[Double],
      notes: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Either[String, CorporateActionRecord]] = {
    val openOnDateQ =
      sql"""select id, quantity::double precision, cost_basis_minor, acquired_on
            from investment_lots
            where entity_id = $entityId and security_id = $securityId and tenant_id = $tenantId
              and status = 'open' and acquired_on <= $effectiveDate
            order by acquired_on, created_at"""
        .query[OpenLot]
        .to[List]

    openOnDateQ.flatMap { lots =>
      if (actionType == "spin_off" && targetSecurityId.isEmpty)
        "spin_off requires targetSecurityId".asLeft[CorporateActionRecord].pure[ConnectionIO]
      else
        InvestmentService.computeLotAdjustments(
          lots,
          actionType,
          ratioNumerator,
          ratioDenominator,
          cashAmountMinor,
          basisAllocationPct
        ) match {
          case Left(err) => err.asLeft[CorporateActionRecord].pure[ConnectionIO]
          case Right(plan) =>
            for {
              audits <- plan.traverse { case (lot, newQty, newBasis, childSpecOpt) =>
                for {
                  _ <- sql"""update investment_lots
                             set quantity = $newQty,
                                 cost_basis_minor = $newBasis
                             where id = ${lot.id} and tenant_id = $tenantId""".update.run
                  childLotIdOpt <- childSpecOpt match {
                    case Some((childQty, childBasis)) if targetSecurityId.isDefined =>
                      buy(ownerId, entityId, targetSecurityId.get, childQty, childBasis, lot.acquiredOn, tenantId)
                        .map(Option(_))
                    case _ => Option.empty[UUID].pure[ConnectionIO]
                  }
                } yield Json.obj(
                  "lotId" -> lot.id.asJson,
                  "acquiredOn" -> lot.acquiredOn.toString.asJson,
                  "oldQuantity" -> lot.quantity.asJson,
                  "newQuantity" -> newQty.asJson,
                  "oldCostBasisMinor" -> lot.costBasisMinor.asJson,
                  "newCostBasisMinor" -> newBasis.asJson,
                  "spawnedChildLotId" -> childLotIdOpt.asJson
                )
              }
              auditJson = Json.fromValues(audits)
              caId <- sql"""insert into corporate_actions (
                              tenant_id, owner_id, entity_id, security_id, target_security_id,
                              action_type, effective_date, ratio_numerator, ratio_denominator,
                              cash_amount_minor, basis_allocation_pct, lot_adjustments, notes
                            )
                            values (
                              $tenantId, $ownerId, $entityId, $securityId, $targetSecurityId,
                              $actionType, $effectiveDate, $ratioNumerator, $ratioDenominator,
                              $cashAmountMinor, $basisAllocationPct, $auditJson, $notes
                            )
                            returning id""".query[UUID].unique
              rec <- findCorporateAction(caId, tenantId)
            } yield rec.asRight[String]
        }
    }
  }

  private def findCorporateAction(id: UUID, tenantId: UUID): ConnectionIO[CorporateActionRecord] =
    sql"""select ca.id, ca.tenant_id, ca.owner_id, ca.entity_id, ca.security_id, s.symbol,
                 ca.target_security_id, ca.action_type, ca.effective_date,
                 ca.ratio_numerator::double precision, ca.ratio_denominator::double precision,
                 ca.cash_amount_minor, ca.basis_allocation_pct::double precision,
                 ca.lot_adjustments, ca.notes, ca.created_at
          from corporate_actions ca
          join securities s on s.id = ca.security_id
          where ca.id = $id and ca.tenant_id = $tenantId"""
      .query[CorporateActionRecord]
      .unique

  def listCorporateActions(
      ownerId: UUID,
      entityId: Option[UUID],
      securityId: Option[UUID] = None,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[CorporateActionRecord]] = {
    val eCond = entityId.fold(Fragment.empty)(e => fr"and ca.entity_id = $e")
    val sCond = securityId.fold(Fragment.empty)(s => fr"and ca.security_id = $s")
    (fr"""select ca.id, ca.tenant_id, ca.owner_id, ca.entity_id, ca.security_id, s.symbol,
                 ca.target_security_id, ca.action_type, ca.effective_date,
                 ca.ratio_numerator::double precision, ca.ratio_denominator::double precision,
                 ca.cash_amount_minor, ca.basis_allocation_pct::double precision,
                 ca.lot_adjustments, ca.notes, ca.created_at
          from corporate_actions ca
          join securities s on s.id = ca.security_id
          where ca.owner_id = $ownerId and ca.tenant_id = $tenantId""" ++ eCond ++ sCond ++
      fr"order by ca.effective_date desc, ca.created_at desc")
      .query[CorporateActionRecord]
      .to[List]
  }

  /** Closed FIFO lot disposals within `[from, to]` for CGT & TWR reporting (#21, #33). */
  def realizedDisposalsInPeriod(
      ownerId: UUID,
      entityId: Option[UUID],
      from: LocalDate,
      to: LocalDate,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[RealizedLotDisposal]] = {
    val eCond = entityId.fold(Fragment.empty)(e => fr"and l.entity_id = $e")
    (fr"""select l.id, l.entity_id, l.security_id, s.symbol, s.currency,
                 l.acquired_on, l.closed_on,
                 coalesce(l.proceeds_minor, 0) - coalesce(l.realized_gain_minor, 0),
                 coalesce(l.proceeds_minor, 0),
                 coalesce(l.realized_gain_minor, 0)
          from investment_lots l
          join securities s on s.id = l.security_id
          where l.owner_id = $ownerId and l.tenant_id = $tenantId
            and l.status = 'closed' and l.closed_on between $from and $to""" ++ eCond ++
      fr"order by l.closed_on asc, l.created_at asc")
      .query[RealizedLotDisposal]
      .to[List]
  }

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
            isOverride = q.isOverride,
            currency = ccy
          )
        }
      }
    }
  }

  /** Open holdings grouped by `(entityId, security)` for ownership-weighted consolidated reporting (#21, #37). */
  def holdingsWithEntity(
      ownerId: UUID,
      entityId: Option[UUID],
      tenantId: UUID = Tenant.DefaultId,
      asOf: LocalDate = LocalDate.now()
  ): ConnectionIO[List[(Option[UUID], Holding)]] = {
    val ent = entityId.map(e => fr"and l.entity_id = $e").getOrElse(Fragment.empty)
    val baseQ =
      (fr"""select l.entity_id, l.security_id, sec.symbol, sec.name, sec.currency, sec.asset_class,
                   sum(l.quantity)::double precision, sum(l.cost_basis_minor)::bigint
            from investment_lots l join securities sec on sec.id = l.security_id
            where l.status = 'open' and l.owner_id = $ownerId and l.tenant_id = $tenantId""" ++ ent ++
        fr"group by l.entity_id, l.security_id, sec.symbol, sec.name, sec.currency, sec.asset_class order by sec.symbol")
        .query[(Option[UUID], UUID, String, String, String, String, Double, Long)]
        .to[List]

    baseQ.flatMap { rows =>
      rows.traverse { case (eidOpt, sid, sym, nm, ccy, ac, qty, cost) =>
        resolveQuoteForSecurity(Security(sid, sym, nm, ccy, ac), tenantId, asOf).map { q =>
          val mkt = q.priceMinor.map(p => math.round(qty * p)).getOrElse(0L)
          eidOpt -> Holding(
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
            isOverride = q.isOverride,
            currency = ccy
          )
        }
      }
    }
  }

  /** Total market value of open holdings within `tenantId` (feeds net worth). */
  def holdingsValue(ownerId: UUID, entityId: Option[UUID], tenantId: UUID = Tenant.DefaultId): ConnectionIO[Long] =
    holdings(ownerId, entityId, tenantId).map(_.map(_.marketValueMinor).sum)
}
