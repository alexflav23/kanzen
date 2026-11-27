package com.kanzen.tax

import java.time.LocalDate

/** Issue #33 — Explainable, versioned UK HMRC tax estimation engine across selectable UK tax years (`2024-25`,
  * `2025-26`, `2026-27`, 6 April – 5 April boundaries).
  *
  * **Estimation only — Kanzen never files returns, moves money, or provides regulated tax advice.**
  *
  * Covers:
  *   1. UK Income Tax (England/Wales/NI non-savings bands + £100,000–£125,140 Personal Allowance taper) 2. UK Dividend
  *      Tax (ITA 2007 s.13A nil-rate allowance consuming band space + basic/higher/additional dividend bands, including
  *      the 2026-27 statutory +2pp basic/higher rate change) 3. National Insurance (Class 1 Primary Employee 8%/2% &
  *      Class 4 Self-Employed 6%/2%) 4. Capital Gains Tax (`CGT`) on realized FIFO security disposals less £3,000
  *      Annual Exempt Amount (10%/20% in 2024-25; 18%/24% in 2025-26 and 2026-27) 5. UK Corporation Tax (19% small
  *      profits rate <= £50k, 25% main rate >= £250k, 3/200 marginal relief between £50k–£250k adjusted for associated
  *      companies)
  */
object UkTaxEngine {

  val RoundingPolicy: String = "HMRC whole-pound favorable/half-down"
  val Disclaimer: String =
    "Indicative UK HMRC ruleset estimate only — not professional tax advice and never submitted to HMRC."

  final case class UkTaxRuleset(
      taxYear: String,
      rulesetVersion: String,
      periodStart: LocalDate,
      periodEnd: LocalDate,
      personalAllowanceMinor: Long,
      taperThresholdMinor: Long,
      basicBandWidthMinor: Long,
      additionalRateThresholdMinor: Long,
      incomeBasicBps: Long,
      incomeHigherBps: Long,
      incomeAdditionalBps: Long,
      dividendAllowanceMinor: Long,
      dividendBasicBps: Long,
      dividendHigherBps: Long,
      dividendAdditionalBps: Long,
      niPrimaryThresholdMinor: Long,
      niUpperLimitMinor: Long,
      niClass1MainBps: Long,
      niClass1UpperBps: Long,
      niClass4MainBps: Long,
      niClass4UpperBps: Long,
      cgtAnnualExemptMinor: Long,
      cgtBasicBps: Long,
      cgtHigherBps: Long,
      corpSmallProfitsLimitMinor: Long,
      corpMainRateLimitMinor: Long,
      corpSmallRateBps: Long,
      corpMainRateBps: Long,
      corpMarginalReliefNum: Long,
      corpMarginalReliefDen: Long
  )

  val Rulesets: Map[String, UkTaxRuleset] = List(
    UkTaxRuleset(
      taxYear = "2024-25",
      rulesetVersion = "uk-hmrc-2024-25.v1",
      periodStart = LocalDate.of(2024, 4, 6),
      periodEnd = LocalDate.of(2025, 4, 5),
      personalAllowanceMinor = 1_257_000L,
      taperThresholdMinor = 10_000_000L,
      basicBandWidthMinor = 3_770_000L,
      additionalRateThresholdMinor = 12_514_000L,
      incomeBasicBps = 2000L,
      incomeHigherBps = 4000L,
      incomeAdditionalBps = 4500L,
      dividendAllowanceMinor = 50_000L,
      dividendBasicBps = 875L,
      dividendHigherBps = 3375L,
      dividendAdditionalBps = 3935L,
      niPrimaryThresholdMinor = 1_257_000L,
      niUpperLimitMinor = 5_027_000L,
      niClass1MainBps = 800L,
      niClass1UpperBps = 200L,
      niClass4MainBps = 600L,
      niClass4UpperBps = 200L,
      cgtAnnualExemptMinor = 300_000L,
      cgtBasicBps = 1000L,
      cgtHigherBps = 2000L,
      corpSmallProfitsLimitMinor = 5_000_000L,
      corpMainRateLimitMinor = 25_000_000L,
      corpSmallRateBps = 1900L,
      corpMainRateBps = 2500L,
      corpMarginalReliefNum = 3L,
      corpMarginalReliefDen = 200L
    ),
    UkTaxRuleset(
      taxYear = "2025-26",
      rulesetVersion = "uk-hmrc-2025-26.v1",
      periodStart = LocalDate.of(2025, 4, 6),
      periodEnd = LocalDate.of(2026, 4, 5),
      personalAllowanceMinor = 1_257_000L,
      taperThresholdMinor = 10_000_000L,
      basicBandWidthMinor = 3_770_000L,
      additionalRateThresholdMinor = 12_514_000L,
      incomeBasicBps = 2000L,
      incomeHigherBps = 4000L,
      incomeAdditionalBps = 4500L,
      dividendAllowanceMinor = 50_000L,
      dividendBasicBps = 875L,
      dividendHigherBps = 3375L,
      dividendAdditionalBps = 3935L,
      niPrimaryThresholdMinor = 1_257_000L,
      niUpperLimitMinor = 5_027_000L,
      niClass1MainBps = 800L,
      niClass1UpperBps = 200L,
      niClass4MainBps = 600L,
      niClass4UpperBps = 200L,
      cgtAnnualExemptMinor = 300_000L,
      cgtBasicBps = 1800L,
      cgtHigherBps = 2400L,
      corpSmallProfitsLimitMinor = 5_000_000L,
      corpMainRateLimitMinor = 25_000_000L,
      corpSmallRateBps = 1900L,
      corpMainRateBps = 2500L,
      corpMarginalReliefNum = 3L,
      corpMarginalReliefDen = 200L
    ),
    UkTaxRuleset(
      taxYear = "2026-27",
      rulesetVersion = "uk-hmrc-2026-27.v1",
      periodStart = LocalDate.of(2026, 4, 6),
      periodEnd = LocalDate.of(2027, 4, 5),
      personalAllowanceMinor = 1_257_000L,
      taperThresholdMinor = 10_000_000L,
      basicBandWidthMinor = 3_770_000L,
      additionalRateThresholdMinor = 12_514_000L,
      incomeBasicBps = 2000L,
      incomeHigherBps = 4000L,
      incomeAdditionalBps = 4500L,
      dividendAllowanceMinor = 50_000L,
      dividendBasicBps = 1075L,
      dividendHigherBps = 3575L,
      dividendAdditionalBps = 3935L,
      niPrimaryThresholdMinor = 1_257_000L,
      niUpperLimitMinor = 5_027_000L,
      niClass1MainBps = 800L,
      niClass1UpperBps = 200L,
      niClass4MainBps = 600L,
      niClass4UpperBps = 200L,
      cgtAnnualExemptMinor = 300_000L,
      cgtBasicBps = 1800L,
      cgtHigherBps = 2400L,
      corpSmallProfitsLimitMinor = 5_000_000L,
      corpMainRateLimitMinor = 25_000_000L,
      corpSmallRateBps = 1900L,
      corpMainRateBps = 2500L,
      corpMarginalReliefNum = 3L,
      corpMarginalReliefDen = 200L
    )
  ).map(r => r.taxYear -> r).toMap

  def normalizeTaxYear(raw: String): String = {
    val cleaned = raw.trim.replace('/', '-')
    cleaned match {
      case "2024-2025" => "2024-25"
      case "2025-2026" => "2025-26"
      case "2026-2027" => "2026-27"
      case other => other
    }
  }

  def isSupportedUkJurisdiction(raw: String): Boolean = {
    val j = raw.trim.toLowerCase
    j == "uk" || j == "gb" || j == "gbr" || j == "england" || j == "wales" || j == "united_kingdom"
  }

  /** Half-down favorable rounding on `amountMinor * bps / 10000`: exact `.5` rounds down in taxpayer's favor. */
  def applyBpsHalfDown(amountMinor: Long, bps: Long): Long =
    if (amountMinor <= 0L || bps <= 0L) 0L
    else {
      val prod = BigInt(amountMinor) * BigInt(bps)
      val quot = prod / 10000
      val rem = prod % 10000
      if (rem > 5000) (quot + 1).toLong else quot.toLong
    }

  private def overlap(startA: Long, endA: Long, startB: Long, endB: Long): Long =
    math.max(0L, math.min(endA, endB) - math.max(startA, startB))

  final case class BandLine(
      band: String,
      ratePct: Double,
      taxableAmountMinor: Long,
      taxMinor: Long
  )

  final case class IncomeTaxBreakdown(
      grossNonSavingsMinor: Long,
      effectivePersonalAllowanceMinor: Long,
      personalAllowanceTaperedMinor: Long,
      taxableNonSavingsMinor: Long,
      totalIncomeTaxMinor: Long,
      bands: List[BandLine]
  )

  final case class DividendTaxBreakdown(
      grossDividendsMinor: Long,
      shelteredByPersonalAllowanceMinor: Long,
      dividendAllowanceUsedMinor: Long,
      taxableDividendsMinor: Long,
      totalDividendTaxMinor: Long,
      fromPortfolioDistributionsMinor: Long,
      bands: List[BandLine]
  )

  final case class NationalInsuranceBreakdown(
      employmentEarningsMinor: Long,
      selfEmploymentProfitsMinor: Long,
      class1Minor: Long,
      class4Minor: Long,
      totalNiMinor: Long,
      bands: List[BandLine]
  )

  final case class CapitalGainsBreakdown(
      realizedGainsMinor: Long,
      realizedLossesMinor: Long,
      netGainsBeforeExemptionMinor: Long,
      annualExemptUsedMinor: Long,
      taxableGainsMinor: Long,
      totalCgtMinor: Long,
      disposalCount: Int,
      bands: List[BandLine]
  )

  final case class CorporationTaxBreakdown(
      taxableProfitsMinor: Long,
      associatedCompanies: Int,
      effectiveLowerLimitMinor: Long,
      effectiveUpperLimitMinor: Long,
      marginalReliefMinor: Long,
      totalCorporationTaxMinor: Long,
      effectiveRatePct: Double,
      rateRegime: String // "none" | "small_profits_19" | "marginal_relief" | "main_rate_25"
  )

  final case class ComprehensiveTaxInput(
      taxYear: String,
      jurisdiction: String = "uk",
      employmentIncomeMinor: Long = 0L,
      selfEmploymentIncomeMinor: Long = 0L,
      otherNonSavingsIncomeMinor: Long = 0L,
      dividendIncomeMinor: Long = 0L,
      portfolioDistributionsMinor: Long = 0L,
      realizedGainsMinor: Long = 0L,
      realizedLossesMinor: Long = 0L,
      disposalCount: Int = 0,
      corporationProfitsMinor: Long = 0L,
      associatedCompanies: Int = 0,
      includeClass1Ni: Boolean = true,
      includeClass4Ni: Boolean = true,
      missingDataReasons: List[String] = Nil
  )

  final case class ComprehensiveTaxEstimate(
      status: String, // "complete" | "incomplete_or_unsupported"
      jurisdiction: String,
      taxYear: String,
      periodStart: Option[LocalDate],
      periodEnd: Option[LocalDate],
      rulesetVersion: Option[String],
      roundingPolicy: String,
      disclaimer: String,
      assumptions: List[String],
      missingOrUnsupportedReasons: List[String],
      incomeTax: Option[IncomeTaxBreakdown],
      dividendTax: Option[DividendTaxBreakdown],
      nationalInsurance: Option[NationalInsuranceBreakdown],
      capitalGainsTax: Option[CapitalGainsBreakdown],
      corporationTax: Option[CorporationTaxBreakdown],
      totalPersonalTaxAndNiMinor: Long,
      totalEstimatedLiabilityMinor: Long
  )

  def estimate(in: ComprehensiveTaxInput): ComprehensiveTaxEstimate = {
    val normYear = normalizeTaxYear(in.taxYear)
    val jurOk = isSupportedUkJurisdiction(in.jurisdiction)
    val rulesetOpt = Rulesets.get(normYear)

    val structuralReasons = List(
      if (!jurOk)
        Some(
          s"Unsupported tax jurisdiction '${in.jurisdiction}': Kanzen M4 tax rulesets cover UK (England/Wales/NI) only; non-UK jurisdictions are visibly marked unsupported rather than guessed."
        )
      else None,
      if (rulesetOpt.isEmpty)
        Some(
          s"Unsupported UK tax year '${in.taxYear}': supported rulesets are ${Rulesets.keys.toList.sorted.mkString(", ")}."
        )
      else None
    ).flatten ++ in.missingDataReasons

    if (structuralReasons.nonEmpty) {
      ComprehensiveTaxEstimate(
        status = "incomplete_or_unsupported",
        jurisdiction = in.jurisdiction.trim.toLowerCase,
        taxYear = normYear,
        periodStart = rulesetOpt.map(_.periodStart),
        periodEnd = rulesetOpt.map(_.periodEnd),
        rulesetVersion = rulesetOpt.map(_.rulesetVersion),
        roundingPolicy = RoundingPolicy,
        disclaimer = Disclaimer,
        assumptions = Nil,
        missingOrUnsupportedReasons = structuralReasons,
        incomeTax = None,
        dividendTax = None,
        nationalInsurance = None,
        capitalGainsTax = None,
        corporationTax = None,
        totalPersonalTaxAndNiMinor = 0L,
        totalEstimatedLiabilityMinor = 0L
      )
    } else {
      val rs = rulesetOpt.get
      val nonSavingsGross =
        math.max(0L, in.employmentIncomeMinor) +
          math.max(0L, in.selfEmploymentIncomeMinor) +
          math.max(0L, in.otherNonSavingsIncomeMinor)
      val divGross = math.max(0L, in.dividendIncomeMinor)
      val adjustedNetIncome = nonSavingsGross + divGross

      // 1. Personal Allowance & Taper (£1 per £2 above £100,000)
      val overTaper = math.max(0L, adjustedNetIncome - rs.taperThresholdMinor)
      val paReduction = math.min(rs.personalAllowanceMinor, overTaper / 2L)
      val effectivePa = rs.personalAllowanceMinor - paReduction

      val paUsedNonSavings = math.min(nonSavingsGross, effectivePa)
      val taxableNonSavings = nonSavingsGross - paUsedNonSavings
      val remainingPaForDivs = effectivePa - paUsedNonSavings

      val addlLimitTaxable = math.max(rs.basicBandWidthMinor, rs.additionalRateThresholdMinor - effectivePa)

      val nsBasic = overlap(0L, taxableNonSavings, 0L, rs.basicBandWidthMinor)
      val nsHigher = overlap(0L, taxableNonSavings, rs.basicBandWidthMinor, addlLimitTaxable)
      val nsAddl =
        if (taxableNonSavings > addlLimitTaxable) taxableNonSavings - addlLimitTaxable else 0L

      val nsBasicTax = applyBpsHalfDown(nsBasic, rs.incomeBasicBps)
      val nsHigherTax = applyBpsHalfDown(nsHigher, rs.incomeHigherBps)
      val nsAddlTax = applyBpsHalfDown(nsAddl, rs.incomeAdditionalBps)
      val totalIncomeTax = nsBasicTax + nsHigherTax + nsAddlTax

      val incomeBreakdown = IncomeTaxBreakdown(
        grossNonSavingsMinor = nonSavingsGross,
        effectivePersonalAllowanceMinor = effectivePa,
        personalAllowanceTaperedMinor = paReduction,
        taxableNonSavingsMinor = taxableNonSavings,
        totalIncomeTaxMinor = totalIncomeTax,
        bands = List(
          BandLine("Personal Allowance (0%)", 0.0, paUsedNonSavings, 0L),
          BandLine("Basic Rate", rs.incomeBasicBps / 100.0, nsBasic, nsBasicTax),
          BandLine("Higher Rate", rs.incomeHigherBps / 100.0, nsHigher, nsHigherTax),
          BandLine("Additional Rate", rs.incomeAdditionalBps / 100.0, nsAddl, nsAddlTax)
        )
      )

      // 2. Dividend Tax (stacked above taxableNonSavings; nil-rate allowance consumes band space per ITA 2007 s.13A)
      val divShelteredByPa = math.min(divGross, remainingPaForDivs)
      val divAfterPa = divGross - divShelteredByPa
      val divAllowanceUsed = math.min(divAfterPa, rs.dividendAllowanceMinor)
      val divChargeable = divAfterPa - divAllowanceUsed

      val divChargeStart = taxableNonSavings + divAllowanceUsed
      val divChargeEnd = taxableNonSavings + divAfterPa

      val divBasic = overlap(divChargeStart, divChargeEnd, 0L, rs.basicBandWidthMinor)
      val divHigher = overlap(divChargeStart, divChargeEnd, rs.basicBandWidthMinor, addlLimitTaxable)
      val divAddl =
        if (divChargeEnd > addlLimitTaxable)
          math.max(0L, divChargeEnd - math.max(divChargeStart, addlLimitTaxable))
        else 0L

      val divBasicTax = applyBpsHalfDown(divBasic, rs.dividendBasicBps)
      val divHigherTax = applyBpsHalfDown(divHigher, rs.dividendHigherBps)
      val divAddlTax = applyBpsHalfDown(divAddl, rs.dividendAdditionalBps)
      val totalDivTax = divBasicTax + divHigherTax + divAddlTax

      val divBreakdown = DividendTaxBreakdown(
        grossDividendsMinor = divGross,
        shelteredByPersonalAllowanceMinor = divShelteredByPa,
        dividendAllowanceUsedMinor = divAllowanceUsed,
        taxableDividendsMinor = divChargeable,
        totalDividendTaxMinor = totalDivTax,
        fromPortfolioDistributionsMinor = math.max(0L, in.portfolioDistributionsMinor),
        bands = List(
          BandLine("Dividend Allowance (0%)", 0.0, divAllowanceUsed, 0L),
          BandLine("Dividend Ordinary (Basic)", rs.dividendBasicBps / 100.0, divBasic, divBasicTax),
          BandLine("Dividend Upper (Higher)", rs.dividendHigherBps / 100.0, divHigher, divHigherTax),
          BandLine("Dividend Additional", rs.dividendAdditionalBps / 100.0, divAddl, divAddlTax)
        )
      )

      // 3. National Insurance (Class 1 Employee & Class 4 Self-Employed)
      val emp = if (in.includeClass1Ni) math.max(0L, in.employmentIncomeMinor) else 0L
      val c1MainBand = overlap(0L, emp, rs.niPrimaryThresholdMinor, rs.niUpperLimitMinor)
      val c1UpperBand = math.max(0L, emp - rs.niUpperLimitMinor)
      val c1MainTax = applyBpsHalfDown(c1MainBand, rs.niClass1MainBps)
      val c1UpperTax = applyBpsHalfDown(c1UpperBand, rs.niClass1UpperBps)
      val totalC1 = c1MainTax + c1UpperTax

      val selfEmp = if (in.includeClass4Ni) math.max(0L, in.selfEmploymentIncomeMinor) else 0L
      val c4MainBand = overlap(0L, selfEmp, rs.niPrimaryThresholdMinor, rs.niUpperLimitMinor)
      val c4UpperBand = math.max(0L, selfEmp - rs.niUpperLimitMinor)
      val c4MainTax = applyBpsHalfDown(c4MainBand, rs.niClass4MainBps)
      val c4UpperTax = applyBpsHalfDown(c4UpperBand, rs.niClass4UpperBps)
      val totalC4 = c4MainTax + c4UpperTax

      val niBreakdown = NationalInsuranceBreakdown(
        employmentEarningsMinor = math.max(0L, in.employmentIncomeMinor),
        selfEmploymentProfitsMinor = math.max(0L, in.selfEmploymentIncomeMinor),
        class1Minor = totalC1,
        class4Minor = totalC4,
        totalNiMinor = totalC1 + totalC4,
        bands = List(
          BandLine("Class 1 Main Band", rs.niClass1MainBps / 100.0, c1MainBand, c1MainTax),
          BandLine("Class 1 Upper Band", rs.niClass1UpperBps / 100.0, c1UpperBand, c1UpperTax),
          BandLine("Class 4 Main Band", rs.niClass4MainBps / 100.0, c4MainBand, c4MainTax),
          BandLine("Class 4 Upper Band", rs.niClass4UpperBps / 100.0, c4UpperBand, c4UpperTax)
        )
      )

      // 4. Capital Gains Tax (stacked above taxable income for remaining basic-band allocation)
      val gains = math.max(0L, in.realizedGainsMinor)
      val losses = math.max(0L, in.realizedLossesMinor)
      val netGains = math.max(0L, gains - losses)
      val aeaUsed = math.min(netGains, rs.cgtAnnualExemptMinor)
      val taxableGains = netGains - aeaUsed
      val usedIncomeBand = taxableNonSavings + divAfterPa
      val unusedBasicBand = math.max(0L, rs.basicBandWidthMinor - usedIncomeBand)
      val cgtBasicSlice = math.min(taxableGains, unusedBasicBand)
      val cgtHigherSlice = taxableGains - cgtBasicSlice
      val cgtBasicTax = applyBpsHalfDown(cgtBasicSlice, rs.cgtBasicBps)
      val cgtHigherTax = applyBpsHalfDown(cgtHigherSlice, rs.cgtHigherBps)
      val totalCgt = cgtBasicTax + cgtHigherTax

      val cgtBreakdown = CapitalGainsBreakdown(
        realizedGainsMinor = gains,
        realizedLossesMinor = losses,
        netGainsBeforeExemptionMinor = netGains,
        annualExemptUsedMinor = aeaUsed,
        taxableGainsMinor = taxableGains,
        totalCgtMinor = totalCgt,
        disposalCount = in.disposalCount,
        bands = List(
          BandLine("Annual Exempt Amount (0%)", 0.0, aeaUsed, 0L),
          BandLine("CGT Basic Band (Securities)", rs.cgtBasicBps / 100.0, cgtBasicSlice, cgtBasicTax),
          BandLine("CGT Higher Band (Securities)", rs.cgtHigherBps / 100.0, cgtHigherSlice, cgtHigherTax)
        )
      )

      // 5. UK Corporation Tax (19% small profits, 25% main, 3/200 marginal relief)
      val assoc = math.max(0, in.associatedCompanies)
      val divisor = (assoc + 1).toLong
      val effLower = rs.corpSmallProfitsLimitMinor / divisor
      val effUpper = rs.corpMainRateLimitMinor / divisor
      val corpProfits = math.max(0L, in.corporationProfitsMinor)

      val (corpTax, margRelief, regime) =
        if (corpProfits <= 0L) (0L, 0L, "none")
        else if (corpProfits <= effLower)
          (applyBpsHalfDown(corpProfits, rs.corpSmallRateBps), 0L, "small_profits_19")
        else if (corpProfits >= effUpper)
          (applyBpsHalfDown(corpProfits, rs.corpMainRateBps), 0L, "main_rate_25")
        else {
          val mainGross = applyBpsHalfDown(corpProfits, rs.corpMainRateBps)
          val mrNum = BigInt(effUpper - corpProfits) * BigInt(rs.corpMarginalReliefNum)
          val mrDen = BigInt(rs.corpMarginalReliefDen)
          val mrQuot = mrNum / mrDen
          val mrRem = mrNum % mrDen
          // Marginal relief reduces tax; favorable rounding rounds relief up on >= half
          val mr = (if (mrRem * 2 >= mrDen) mrQuot + 1 else mrQuot).toLong
          (math.max(0L, mainGross - mr), mr, "marginal_relief")
        }

      val corpEffPct =
        if (corpProfits <= 0L) 0.0
        else
          BigDecimal(corpTax.toDouble * 100.0 / corpProfits.toDouble)
            .setScale(2, BigDecimal.RoundingMode.HALF_UP)
            .toDouble

      val corpBreakdown = CorporationTaxBreakdown(
        taxableProfitsMinor = corpProfits,
        associatedCompanies = assoc,
        effectiveLowerLimitMinor = effLower,
        effectiveUpperLimitMinor = effUpper,
        marginalReliefMinor = margRelief,
        totalCorporationTaxMinor = corpTax,
        effectiveRatePct = corpEffPct,
        rateRegime = regime
      )

      val personalTotal = totalIncomeTax + totalDivTax + niBreakdown.totalNiMinor + totalCgt
      val combinedTotal = personalTotal + corpTax

      val assumptions = List(
        s"UK (${normYear}) England, Wales & Northern Ireland non-savings income tax bands (${rs.periodStart} to ${rs.periodEnd}).",
        "Personal Allowance (£12,570) tapers by £1 for every £2 of Adjusted Net Income above £100,000.",
        s"Dividend Nil-Rate Allowance (£${rs.dividendAllowanceMinor / 100}) taxed at 0% and consumes basic/higher band capacity per ITA 2007 s.13A.",
        s"Securities CGT Annual Exempt Amount (£${rs.cgtAnnualExemptMinor / 100}) applied against net FIFO realized gains (${rs.cgtBasicBps / 100.0}% / ${rs.cgtHigherBps / 100.0}%).",
        s"Corporation Tax thresholds (£50,000 / £250,000) divided across ${assoc + 1} company(ies) with 3/200 marginal relief."
      )

      ComprehensiveTaxEstimate(
        status = "complete",
        jurisdiction = "uk",
        taxYear = normYear,
        periodStart = Some(rs.periodStart),
        periodEnd = Some(rs.periodEnd),
        rulesetVersion = Some(rs.rulesetVersion),
        roundingPolicy = RoundingPolicy,
        disclaimer = Disclaimer,
        assumptions = assumptions,
        missingOrUnsupportedReasons = Nil,
        incomeTax = Some(incomeBreakdown),
        dividendTax = Some(dividendBreakdownFix(divBreakdown)),
        nationalInsurance = Some(niBreakdown),
        capitalGainsTax = Some(cgtBreakdown),
        corporationTax = Some(corpBreakdown),
        totalPersonalTaxAndNiMinor = personalTotal,
        totalEstimatedLiabilityMinor = combinedTotal
      )
    }
  }

  private def dividendBreakdownFix(d: DividendTaxBreakdown): DividendTaxBreakdown = d
}
