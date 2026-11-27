package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.finance.{ExpenseRepo, TaxService}
import com.kanzen.fx.FxRepo
import com.kanzen.tax.UkTaxEngine
import com.kanzen.tax.UkTaxEngine.{ComprehensiveTaxEstimate, ComprehensiveTaxInput}
import com.kanzen.wealth.{InvestmentRepo, WealthRepo}
import doobie.ConnectionIO
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.generic.auto._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.time.LocalDate
import java.util.UUID

/** F38 / #33 — UK tax/VAT/deductibility estimation across selectable UK tax years (`2024-25`, `2025-26`, `2026-27`):
  * Income Tax (incl. £100k–£125,140 taper), Dividend Tax (pulling `investment_distributions` without double-counting),
  * National Insurance (Class 1 / Class 4), Capital Gains Tax (pulling closed FIFO `investment_lots`), and UK
  * Corporation Tax (19% small / 25% main / 3/200 marginal relief).
  *
  * **Estimation only — Kanzen never files returns or moves money.** Principal-private (`ledger:view`).
  */
object Tax {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class IncomeEstimate(grossMinor: Long, estimatedTaxMinor: Long, takeHomeMinor: Long, effectiveRatePct: Int)
  final case class DeductibleReport(deductibleTotalMinor: Long, vatReclaimableTotalMinor: Long, deductibleCount: Int)

  final case class TaxYearMetadataView(
      taxYear: String,
      rulesetVersion: String,
      periodStart: LocalDate,
      periodEnd: LocalDate,
      roundingPolicy: String
  )

  final case class ComprehensiveQuery(
      taxYear: Option[String] = None,
      jurisdiction: Option[String] = None,
      entityId: Option[UUID] = None,
      employmentIncomeMinor: Option[Long] = None,
      selfEmploymentIncomeMinor: Option[Long] = None,
      otherNonSavingsIncomeMinor: Option[Long] = None,
      additionalDividendMinor: Option[Long] = None,
      corporationProfitsMinor: Option[Long] = None,
      associatedCompanies: Option[Int] = None,
      niClass: Option[String] = None
  )

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "tax estimates are Principal-only"))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))

  /** Legacy pure UK income-tax estimate (kept 100% backwards-compatible). */
  def incomeEstimate(xa: Transactor[IO], p: Principal, grossMinor: Long): IO[Out[IncomeEstimate]] = {
    if (grossMinor < 0L) IO.pure(Left(badReq("income must be ≥ 0")))
    else
      Authz
        .forUser(p.userId, p.role, p.tenantId)
        .map { authz =>
          if (!authz.can(Actions.byKey("ledger:view"))) Left(forbidden)
          else {
            val tax = TaxService.estimateIncomeTaxMinor(grossMinor)
            Right(IncomeEstimate(grossMinor, tax, grossMinor - tax, TaxService.effectiveRatePct(grossMinor)))
          }
        }
        .transact(xa)
  }

  def deductibleReport(xa: Transactor[IO], p: Principal): IO[Out[DeductibleReport]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      summary <-
        if (authz.can(Actions.byKey("ledger:view"))) ExpenseRepo.deductibleSummary(p.tenantId)
        else (0L, 0L, 0).pure[ConnectionIO]
    } yield
      if (!authz.can(Actions.byKey("ledger:view"))) Left(forbidden)
      else Right(DeductibleReport(summary._1, summary._2, summary._3))
    tx.transact(xa)
  }

  def taxYears(xa: Transactor[IO], p: Principal): IO[Out[List[TaxYearMetadataView]]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .map { authz =>
        if (!authz.can(Actions.byKey("ledger:view"))) Left(forbidden)
        else {
          val list = UkTaxEngine.Rulesets.values.toList.sortBy(_.taxYear).map { r =>
            TaxYearMetadataView(r.taxYear, r.rulesetVersion, r.periodStart, r.periodEnd, UkTaxEngine.RoundingPolicy)
          }
          Right(list)
        }
      }
      .transact(xa)

  private def toGbpOnOrReason(
      tenantId: UUID,
      amountMinor: Long,
      ccy: String,
      on: LocalDate,
      label: String
  ): ConnectionIO[Either[String, Long]] = {
    val norm = ccy.trim.toUpperCase
    if (amountMinor == 0L || norm == "GBP") amountMinor.asRight[String].pure[ConnectionIO]
    else
      FxRepo.resolveCrossRateOn(Some(tenantId), norm, "GBP", on).map {
        case Some(obs) => Right(math.round(amountMinor.toDouble * obs.rate))
        case None => Left(s"Missing historical FX rate ($norm/GBP on or before $on) for $label")
      }
  }

  /** Comprehensive UK tax-year estimate integrating portfolio dividends (`investment_distributions`), realized FIFO CGT
    * disposals (`investment_lots`), and corporate entity GL net income without double-counting (#33).
    */
  def comprehensiveEstimate(
      xa: Transactor[IO],
      p: Principal,
      q: ComprehensiveQuery
  ): IO[Out[ComprehensiveTaxEstimate]] = {
    val negCheck = List(
      q.employmentIncomeMinor,
      q.selfEmploymentIncomeMinor,
      q.otherNonSavingsIncomeMinor,
      q.additionalDividendMinor,
      q.corporationProfitsMinor
    ).flatten.exists(_ < 0L)
    if (negCheck) IO.pure(Left(badReq("income/profit inputs must be >= 0")))
    else {
      val normYear = UkTaxEngine.normalizeTaxYear(q.taxYear.getOrElse("2025-26"))
      val reqJur = q.jurisdiction.map(_.trim).filter(_.nonEmpty)

      val tx: ConnectionIO[Out[ComprehensiveTaxEstimate]] =
        Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
          if (!authz.can(Actions.byKey("ledger:view")))
            (Left(forbidden): Out[ComprehensiveTaxEstimate]).pure[ConnectionIO]
          else {
            for {
              entityOpt <- q.entityId.flatTraverse(eid => WealthRepo.findEntity(eid, p.userId, p.tenantId))
              entityMissing = q.entityId.isDefined && entityOpt.isEmpty
              res <-
                if (entityMissing)
                  (Left(
                    (StatusCode.NotFound, ApiError(404, "not_found", "Selected entity not found"))
                  ): Out[ComprehensiveTaxEstimate]).pure[ConnectionIO]
                else {
                  val effJur = reqJur
                    .orElse(entityOpt.flatMap(_.jurisdiction))
                    .getOrElse("uk")

                  val missingResidencyReason: List[String] =
                    entityOpt match {
                      case Some(ent) if reqJur.isEmpty && ent.jurisdiction.forall(_.trim.isEmpty) =>
                        List(s"Entity '${ent.name}' has no tax residency/jurisdiction configured.")
                      case _ => Nil
                    }

                  UkTaxEngine.Rulesets.get(normYear) match {
                    case None =>
                      Right(
                        UkTaxEngine.estimate(
                          ComprehensiveTaxInput(
                            taxYear = normYear,
                            jurisdiction = effJur,
                            missingDataReasons = missingResidencyReason
                          )
                        )
                      ).pure[ConnectionIO].widen[Out[ComprehensiveTaxEstimate]]

                    case Some(rs)
                        if !UkTaxEngine.isSupportedUkJurisdiction(effJur) || missingResidencyReason.nonEmpty =>
                      Right(
                        UkTaxEngine.estimate(
                          ComprehensiveTaxInput(
                            taxYear = normYear,
                            jurisdiction = effJur,
                            missingDataReasons = missingResidencyReason
                          )
                        )
                      ).pure[ConnectionIO].widen[Out[ComprehensiveTaxEstimate]]

                    case Some(rs) =>
                      for {
                        // 1. Pull actual dividend distributions in [periodStart, periodEnd] (cash + DRIP, excluding return_of_capital)
                        dists <- InvestmentRepo.listDistributions(
                          ownerId = p.userId,
                          entityId = q.entityId,
                          securityId = None,
                          fromOpt = Some(rs.periodStart),
                          toOpt = Some(rs.periodEnd),
                          tenantId = p.tenantId
                        )
                        taxableDists = dists.filter(d => d.kind == "cash_dividend" || d.kind == "reinvested_dividend")
                        distGbpEithers <- taxableDists.traverse(d =>
                          toGbpOnOrReason(
                            p.tenantId,
                            d.grossAmountMinor,
                            d.currency,
                            d.paidOn,
                            s"dividend distribution ${d.symbol} on ${d.paidOn}"
                          )
                        )

                        // 2. Pull realized FIFO lot disposals in [periodStart, periodEnd] for CGT
                        disposals <- InvestmentRepo.realizedDisposalsInPeriod(
                          ownerId = p.userId,
                          entityId = q.entityId,
                          from = rs.periodStart,
                          to = rs.periodEnd,
                          tenantId = p.tenantId
                        )
                        disposalGbpEithers <- disposals.traverse(disp =>
                          toGbpOnOrReason(
                            p.tenantId,
                            disp.realizedGainMinor,
                            disp.currency,
                            disp.closedOn,
                            s"security disposal ${disp.symbol} on ${disp.closedOn}"
                          )
                        )

                        // 3. Derive corporate entity profits from GL when entity is company/spv and not overridden
                        isCorpEntity = entityOpt.exists(e => e.kind == "company" || e.kind == "spv")
                        derivedCorpProfits <-
                          if (q.corporationProfitsMinor.isDefined)
                            q.corporationProfitsMinor.get.pure[ConnectionIO]
                          else if (isCorpEntity)
                            WealthRepo
                              .flowByType(p.userId, q.entityId, rs.periodStart, rs.periodEnd, p.tenantId)
                              .map { ft =>
                                val inc = -ft.getOrElse("income", 0L)
                                val exp = ft.getOrElse("expense", 0L)
                                math.max(0L, inc - exp)
                              }
                          else 0L.pure[ConnectionIO]
                      } yield {
                        val fxMissingReasons =
                          distGbpEithers.collect { case Left(r) => r } ++
                            disposalGbpEithers.collect { case Left(r) => r }

                        val portfolioDivGbp = distGbpEithers.collect { case Right(v) => v }.sum
                        val totalDivGbp = portfolioDivGbp + q.additionalDividendMinor.getOrElse(0L)

                        val gainsGbp = disposalGbpEithers.collect { case Right(g) if g > 0L => g }.sum
                        val lossesGbp = disposalGbpEithers.collect { case Right(g) if g < 0L => -g }.sum

                        val niMode = q.niClass.map(_.trim.toLowerCase).getOrElse("both")
                        val incC1 = niMode == "class1" || niMode == "both"
                        val incC4 = niMode == "class4" || niMode == "both"

                        Right(
                          UkTaxEngine.estimate(
                            ComprehensiveTaxInput(
                              taxYear = normYear,
                              jurisdiction = effJur,
                              employmentIncomeMinor = q.employmentIncomeMinor.getOrElse(0L),
                              selfEmploymentIncomeMinor = q.selfEmploymentIncomeMinor.getOrElse(0L),
                              otherNonSavingsIncomeMinor = q.otherNonSavingsIncomeMinor.getOrElse(0L),
                              dividendIncomeMinor =
                                if (isCorpEntity && q.additionalDividendMinor.isEmpty) 0L else totalDivGbp,
                              portfolioDistributionsMinor = portfolioDivGbp,
                              realizedGainsMinor = if (isCorpEntity) 0L else gainsGbp,
                              realizedLossesMinor = if (isCorpEntity) 0L else lossesGbp,
                              disposalCount = disposals.size,
                              corporationProfitsMinor = derivedCorpProfits,
                              associatedCompanies = q.associatedCompanies.getOrElse(0),
                              includeClass1Ni = incC1,
                              includeClass4Ni = incC4,
                              missingDataReasons = fxMissingReasons
                            )
                          )
                        ): Out[ComprehensiveTaxEstimate]
                      }
                  }
                }
            } yield res
          }
        }
      tx.transact(xa)
    }
  }

  private val err = statusCode.and(jsonBody[ApiError])

  private val comprehensiveQueryIn: EndpointInput[ComprehensiveQuery] =
    query[Option[String]]("taxYear")
      .and(query[Option[String]]("jurisdiction"))
      .and(query[Option[UUID]]("entityId"))
      .and(query[Option[Long]]("employmentIncomeMinor"))
      .and(query[Option[Long]]("selfEmploymentIncomeMinor"))
      .and(query[Option[Long]]("otherNonSavingsIncomeMinor"))
      .and(query[Option[Long]]("additionalDividendMinor"))
      .and(query[Option[Long]]("corporationProfitsMinor"))
      .and(query[Option[Int]]("associatedCompanies"))
      .and(query[Option[String]]("niClass"))
      .mapTo[ComprehensiveQuery]

  val incomeEndpoint: Endpoint[String, Long, (StatusCode, ApiError), IncomeEstimate, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "tax" / "income-estimate")
      .in(query[Long]("income"))
      .errorOut(err)
      .out(jsonBody[IncomeEstimate])
      .summary("Estimated UK income tax for a gross amount (Principal-only; estimate only)")

  val deductibleEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), DeductibleReport, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "tax" / "deductible-report")
      .errorOut(err)
      .out(jsonBody[DeductibleReport])
      .summary("Deductible + VAT-reclaimable totals across approved expenses (Principal-only)")

  val taxYearsEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[TaxYearMetadataView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "tax" / "tax-years")
      .errorOut(err)
      .out(jsonBody[List[TaxYearMetadataView]])
      .summary("Supported UK HMRC tax years and versioned ruleset metadata (Principal-only)")

  val comprehensiveEndpoint
      : Endpoint[String, ComprehensiveQuery, (StatusCode, ApiError), ComprehensiveTaxEstimate, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "tax" / "comprehensive-estimate")
      .in(comprehensiveQueryIn)
      .errorOut(err)
      .out(jsonBody[ComprehensiveTaxEstimate])
      .summary("Explainable UK Income, Dividend, NI, CGT & Corporation Tax estimate (Principal-only; estimate only)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    incomeEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (income: Long) => incomeEstimate(xa, p, income)),
    deductibleEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => deductibleReport(xa, p)),
    taxYearsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => taxYears(xa, p)),
    comprehensiveEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (q: ComprehensiveQuery) => comprehensiveEstimate(xa, p, q))
  )

  val endpoints: List[AnyEndpoint] =
    List(incomeEndpoint, deductibleEndpoint, taxYearsEndpoint, comprehensiveEndpoint)
}
