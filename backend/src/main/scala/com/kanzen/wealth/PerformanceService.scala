package com.kanzen.wealth

import cats.syntax.all._
import com.kanzen.fx.FxRepo
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Issue #21 — Time-Weighted Return (`TWR`) portfolio performance calculator with external cash-flow isolation
  * (`lot_acquired` contributions, `disposal` withdrawals, `dividend` distributions) and optional benchmark comparison.
  */
object PerformanceService {

  final case class CashFlowEvent(
      date: LocalDate,
      kind: String, // "contribution" | "withdrawal" | "distribution"
      amountMinor: Long // positive minor units in reporting currency
  )

  final case class ValuationCheckpoint(
      date: LocalDate,
      preCashFlowValueMinor: Long,
      postCashFlowValueMinor: Long,
      distributionsMinor: Long,
      externalCashFlowMinor: Long
  )

  final case class TwrSubPeriodView(
      from: LocalDate,
      to: LocalDate,
      startValueMinor: Long,
      endPreFlowValueMinor: Long,
      distributionsMinor: Long,
      returnPct: Double
  )

  final case class BenchmarkComparisonView(
      symbol: String,
      startPriceMinor: Long,
      endPriceMinor: Long,
      benchmarkReturnPct: Double,
      alphaPct: Double
  )

  final case class PerformanceReport(
      entityId: Option[UUID],
      from: LocalDate,
      to: LocalDate,
      currency: String,
      startValueMinor: Long,
      endValueMinor: Long,
      netContributionsMinor: Long,
      distributionsMinor: Long,
      twrPct: Double,
      annualizedTwrPct: Option[Double],
      subPeriods: List[TwrSubPeriodView],
      benchmark: Option[BenchmarkComparisonView],
      methodology: String = "GIPS exact sub-period geometric chain-linked Time-Weighted Return (TWR)"
  )

  private def round4(v: Double): Double =
    if (v.isNaN || v.isInfinite) 0.0
    else BigDecimal(v).setScale(4, BigDecimal.RoundingMode.HALF_UP).toDouble

  /** Pure GIPS sub-period geometric chain-linking TWR calculator.
    *
    * Each checkpoint `i` (`i >= 1`) forms a sub-period from `checkpoints(i - 1).date` to `checkpoints(i).date`:
    *   - Denominator = `checkpoints(i - 1).postCashFlowValueMinor`
    *   - Numerator = `checkpoints(i).preCashFlowValueMinor + checkpoints(i).distributionsMinor`
    *   - Sub-period growth factor = `Numerator / Denominator` (when `Denominator > 0`, else `1.0`).
    *
    * External capital injections/withdrawals change `postCashFlowValueMinor` at the boundary without distorting the
    * sub-period return factor!
    */
  def computeFromCheckpoints(
      entityId: Option[UUID],
      from: LocalDate,
      to: LocalDate,
      currency: String,
      checkpoints: List[ValuationCheckpoint],
      benchmark: Option[(String, Long, Long)] = None
  ): PerformanceReport = {
    val ordered = checkpoints.sortBy(_.date.toEpochDay)
    if (ordered.size < 2) {
      val v = ordered.headOption.map(_.postCashFlowValueMinor).getOrElse(0L)
      val benchView = benchmark.collect {
        case (sym, p0, p1) if p0 > 0L =>
          val bPct = round4(((p1.toDouble / p0.toDouble) - 1.0) * 100.0)
          BenchmarkComparisonView(sym, p0, p1, bPct, round4(0.0 - bPct))
      }
      PerformanceReport(
        entityId = entityId,
        from = from,
        to = to,
        currency = currency,
        startValueMinor = v,
        endValueMinor = v,
        netContributionsMinor = 0L,
        distributionsMinor = 0L,
        twrPct = 0.0,
        annualizedTwrPct = None,
        subPeriods = Nil,
        benchmark = benchView
      )
    } else {
      val pairs = ordered.sliding(2).toList
      val subPeriods: List[(Double, TwrSubPeriodView)] = pairs.flatMap {
        case List(prev, curr) =>
          val startVal = prev.postCashFlowValueMinor
          if (startVal <= 0L) None
          else {
            val endNumerator = curr.preCashFlowValueMinor + curr.distributionsMinor
            val factor = endNumerator.toDouble / startVal.toDouble
            val pct = round4((factor - 1.0) * 100.0)
            Some(
              factor -> TwrSubPeriodView(
                from = prev.date,
                to = curr.date,
                startValueMinor = startVal,
                endPreFlowValueMinor = curr.preCashFlowValueMinor,
                distributionsMinor = curr.distributionsMinor,
                returnPct = pct
              )
            )
          }
        case _ => None
      }

      val cumulativeFactor = subPeriods.foldLeft(1.0)((acc, sp) => acc * sp._1)
      val twrPct = round4((cumulativeFactor - 1.0) * 100.0)

      val days = ChronoUnit.DAYS.between(from, to)
      val annualizedOpt =
        if (days >= 30L && cumulativeFactor > 0.0) {
          val ann = (math.pow(cumulativeFactor, 365.25 / days.toDouble) - 1.0) * 100.0
          Some(round4(ann))
        } else None

      val netFlows = ordered.tail.map(_.externalCashFlowMinor).sum
      val totalDist = ordered.tail.map(_.distributionsMinor).sum

      val benchView = benchmark.collect {
        case (sym, p0, p1) if p0 > 0L =>
          val bPct = round4(((p1.toDouble / p0.toDouble) - 1.0) * 100.0)
          BenchmarkComparisonView(sym, p0, p1, bPct, round4(twrPct - bPct))
      }

      PerformanceReport(
        entityId = entityId,
        from = from,
        to = to,
        currency = currency,
        startValueMinor = ordered.head.postCashFlowValueMinor,
        endValueMinor = ordered.last.postCashFlowValueMinor,
        netContributionsMinor = netFlows,
        distributionsMinor = totalDist,
        twrPct = twrPct,
        annualizedTwrPct = annualizedOpt,
        subPeriods = subPeriods.map(_._2),
        benchmark = benchView
      )
    }
  }

  private final case class LotTimelineRow(
      id: UUID,
      securityId: UUID,
      symbol: String,
      name: String,
      currency: String,
      assetClass: String,
      currentQty: Double,
      initialQty: Double,
      initialCostMinor: Long,
      acquiredOn: LocalDate,
      status: String,
      closedOn: Option[LocalDate],
      proceedsMinor: Long
  )

  private def convertToDisplay(
      tenantId: UUID,
      amountMinor: Long,
      fromCcy: String,
      toCcy: String,
      on: LocalDate
  ): ConnectionIO[Long] =
    if (fromCcy.equalsIgnoreCase(toCcy) || amountMinor == 0L) amountMinor.pure[ConnectionIO]
    else
      FxRepo.resolveCrossRateOn(Some(tenantId), fromCcy, toCcy, on).map {
        case Some(obs) => math.round(amountMinor.toDouble * obs.rate)
        case None => amountMinor
      }

  /** Compute DB-backed portfolio TWR over `[from, to]` in `displayCurrency` across open & closed investment lots and
    * cash/reinvested distributions, plus optional benchmark security comparison.
    */
  def portfolioPerformance(
      ownerId: UUID,
      entityId: Option[UUID],
      from: LocalDate,
      to: LocalDate,
      displayCurrency: String = "GBP",
      benchmarkSymbol: Option[String] = None,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[PerformanceReport] = {
    val entCond = entityId.fold(Fragment.empty)(e => fr"and l.entity_id = $e")
    val lotsQ =
      (fr"""select l.id, l.security_id, s.symbol, s.name, s.currency, s.asset_class,
                   l.quantity::double precision,
                   coalesce(l.initial_quantity, l.quantity)::double precision,
                   coalesce(l.initial_cost_basis_minor, l.cost_basis_minor),
                   l.acquired_on, l.status, l.closed_on, coalesce(l.proceeds_minor, 0)
            from investment_lots l
            join securities s on s.id = l.security_id
            where l.owner_id = $ownerId and l.tenant_id = $tenantId
              and l.acquired_on <= $to""" ++ entCond)
        .query[LotTimelineRow]
        .to[List]

    val distsQ = InvestmentRepo.listDistributions(ownerId, entityId, None, Some(from), Some(to), tenantId)

    val benchQ: ConnectionIO[Option[(String, Long, Long)]] =
      benchmarkSymbol.map(_.trim).filter(_.nonEmpty) match {
        case None => Option.empty[(String, Long, Long)].pure[ConnectionIO]
        case Some(sym) =>
          InvestmentRepo.findSecurityBySymbol(sym, tenantId).flatMap {
            case None => Option.empty[(String, Long, Long)].pure[ConnectionIO]
            case Some(sec) =>
              (
                InvestmentRepo.resolveQuoteForSecurity(sec, tenantId, from),
                InvestmentRepo.resolveQuoteForSecurity(sec, tenantId, to)
              ).mapN { (q0, q1) =>
                for {
                  p0 <- q0.priceMinor if p0 > 0L
                  p1 <- q1.priceMinor if p1 > 0L
                } yield (sec.symbol, p0, p1)
              }
          }
      }

    for {
      lots <- lotsQ
      dists <- distsQ
      bench <- benchQ
      flowDates = (
        List(from, to) ++
          lots.map(_.acquiredOn).filter(d => !d.isBefore(from) && !d.isAfter(to)) ++
          lots.flatMap(_.closedOn).filter(d => !d.isBefore(from) && !d.isAfter(to)) ++
          dists.filter(_.kind != "reinvested_dividend").map(_.paidOn).filter(d => !d.isBefore(from) && !d.isAfter(to))
      ).distinct.sortBy(_.toEpochDay)

      checkpoints <- flowDates.traverse { d =>
        // Pre-flow holdings on date d: lots acquired strictly BEFORE d and not closed strictly before d
        // (for the initial start boundary `d == from`, pre-flow = post-flow at start of period)
        def qtyHeld(lot: LotTimelineRow, includeSameDayBuys: Boolean, excludeSameDaySells: Boolean): Double = {
          val acquiredOk = if (includeSameDayBuys) !lot.acquiredOn.isAfter(d) else lot.acquiredOn.isBefore(d)
          if (!acquiredOk) 0.0
          else
            lot.closedOn match {
              case None => lot.currentQty
              case Some(cd) =>
                val stillOpen = if (excludeSameDaySells) cd.isAfter(d) else !cd.isBefore(d)
                if (stillOpen) (if (lot.currentQty > 0.0) lot.currentQty else lot.initialQty)
                else 0.0
            }
        }

        def valuePortfolio(includeBuys: Boolean, excludeSells: Boolean): ConnectionIO[Long] =
          lots
            .traverse { lot =>
              val q = qtyHeld(lot, includeBuys, excludeSells)
              if (q <= 1e-9) 0L.pure[ConnectionIO]
              else {
                val sec = Security(lot.securityId, lot.symbol, lot.name, lot.currency, lot.assetClass)
                InvestmentRepo.resolveQuoteForSecurity(sec, tenantId, d).flatMap { quote =>
                  val nativeVal = quote.priceMinor match {
                    case Some(px) => math.round(q * px)
                    case None =>
                      val unitBasis = if (lot.initialQty > 0) lot.initialCostMinor.toDouble / lot.initialQty else 0.0
                      math.round(q * unitBasis)
                  }
                  convertToDisplay(tenantId, nativeVal, lot.currency, displayCurrency, d)
                }
              }
            }
            .map(_.sum)

        for {
          preVal <-
            if (d == from) valuePortfolio(includeBuys = true, excludeSells = true)
            else valuePortfolio(includeBuys = false, excludeSells = false)
          postVal <- valuePortfolio(includeBuys = true, excludeSells = true)
          sameDayBuys <-
            if (d == from) 0L.pure[ConnectionIO]
            else
              lots
                .filter(_.acquiredOn == d)
                .traverse(l => convertToDisplay(tenantId, l.initialCostMinor, l.currency, displayCurrency, d))
                .map(_.sum)
          sameDaySells <-
            if (d == from) 0L.pure[ConnectionIO]
            else
              lots
                .filter(_.closedOn.contains(d))
                .traverse(l => convertToDisplay(tenantId, l.proceedsMinor, l.currency, displayCurrency, d))
                .map(_.sum)
          sameDayDist <-
            if (d == from) 0L.pure[ConnectionIO]
            else
              dists
                .filter(di => di.paidOn == d && di.kind != "reinvested_dividend")
                .traverse(di => convertToDisplay(tenantId, di.netAmountMinor, di.currency, displayCurrency, d))
                .map(_.sum)
        } yield ValuationCheckpoint(
          date = d,
          preCashFlowValueMinor = preVal,
          postCashFlowValueMinor = postVal,
          distributionsMinor = sameDayDist,
          externalCashFlowMinor = sameDayBuys - sameDaySells
        )
      }
    } yield computeFromCheckpoints(entityId, from, to, displayCurrency.trim.toUpperCase, checkpoints, bench)
  }
}
