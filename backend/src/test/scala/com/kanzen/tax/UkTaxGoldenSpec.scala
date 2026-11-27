package com.kanzen.tax

import com.kanzen.tax.UkTaxEngine.ComprehensiveTaxInput
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

/** Issue #33 — Authoritative HMRC golden fixture unit tests across UK tax years `2024-25`, `2025-26`, and `2026-27` in
  * integer minor units (pence).
  */
class UkTaxGoldenSpec extends AnyFreeSpec with Matchers {

  "UkTaxEngine — Income Tax & £100k–£125,140 Personal Allowance Taper" - {
    "£12,570 gross employment income is fully sheltered by Personal Allowance (£0 tax, £0 NI)" in {
      val est = UkTaxEngine.estimate(ComprehensiveTaxInput(taxYear = "2025-26", employmentIncomeMinor = 1_257_000L))
      est.status shouldBe "complete"
      est.rulesetVersion should contain("uk-hmrc-2025-26.v1")
      est.roundingPolicy shouldBe "HMRC whole-pound favorable/half-down"
      est.incomeTax.get.totalIncomeTaxMinor shouldBe 0L
      est.nationalInsurance.get.totalNiMinor shouldBe 0L
    }

    "£50,000 salary: £37,430 @ 20% = £7,486.00 Income Tax; £37,430 @ 8% = £2,994.40 Class 1 NI" in {
      val est = UkTaxEngine.estimate(ComprehensiveTaxInput(taxYear = "2025-26", employmentIncomeMinor = 5_000_000L))
      est.incomeTax.get.totalIncomeTaxMinor shouldBe 748_600L
      est.nationalInsurance.get.class1Minor shouldBe 299_440L
      est.nationalInsurance.get.class4Minor shouldBe 0L
    }

    "£110,000 salary triggers £5,000 PA reduction (effective PA £7,570) → effective 60% marginal slice" in {
      // PA = £12,570 - (£10,000 / 2) = £7,570 (757_000p)
      // Taxable = £110,000 - £7,570 = £102,430:
      //   Basic £37,700 @ 20% = £7,540.00 (754_000p)
      //   Higher £64,730 @ 40% = £25,892.00 (2_589_200p)
      //   Total Income Tax = £33,432.00 (3_343_200p) — £6,000 more than £27,432 at £100k (= 60% on the £10k!)
      val at100k = UkTaxEngine.estimate(ComprehensiveTaxInput(taxYear = "2025-26", employmentIncomeMinor = 10_000_000L))
      val at110k = UkTaxEngine.estimate(ComprehensiveTaxInput(taxYear = "2025-26", employmentIncomeMinor = 11_000_000L))

      at100k.incomeTax.get.totalIncomeTaxMinor shouldBe 2_743_200L
      at110k.incomeTax.get.effectivePersonalAllowanceMinor shouldBe 757_000L
      at110k.incomeTax.get.personalAllowanceTaperedMinor shouldBe 500_000L
      at110k.incomeTax.get.totalIncomeTaxMinor shouldBe 3_343_200L
      (at110k.incomeTax.get.totalIncomeTaxMinor - at100k.incomeTax.get.totalIncomeTaxMinor) shouldBe 600_000L
    }

    "£150,000 salary tapers PA to £0 and reaches 45% Additional Rate → £53,703.00 Income Tax" in {
      val est = UkTaxEngine.estimate(ComprehensiveTaxInput(taxYear = "2024-25", employmentIncomeMinor = 15_000_000L))
      est.incomeTax.get.effectivePersonalAllowanceMinor shouldBe 0L
      est.incomeTax.get.totalIncomeTaxMinor shouldBe 5_370_300L
    }
  }

  "UkTaxEngine — Dividend Tax Band Stacking & 2026-27 Statutory Rate Change" - {
    "£30,000 salary + £25,000 dividends in 2025-26 stacks £500 nil-rate + basic 8.75% + higher 33.75%" in {
      // Taxable salary = £30,000 - £12,570 = £17,430 (occupies [0, £17,430) of £37,700 basic band)
      // Dividends = £25,000 occupy [£17,430, £42,430):
      //   Nil-rate £500 occupies [£17,430, £17,930) -> £0
      //   Basic dividend slice [£17,930, £37,700) = £19,770 @ 8.75% = £1,729.875 -> half-down = 172_987p
      //   Higher dividend slice [£37,700, £42,430) = £4,730 @ 33.75% = £1,596.375 -> half-down = 159_637p
      //   Total Dividend Tax = 332_624p
      val est25 = UkTaxEngine.estimate(
        ComprehensiveTaxInput(
          taxYear = "2025-26",
          employmentIncomeMinor = 3_000_000L,
          dividendIncomeMinor = 2_500_000L
        )
      )
      val div25 = est25.dividendTax.get
      div25.dividendAllowanceUsedMinor shouldBe 50_000L
      div25.totalDividendTaxMinor shouldBe (172_987L + 159_637L)

      // In 2026-27, statutory dividend ordinary/upper rates are 10.75% / 35.75% (+2pp):
      //   Basic £19,770 @ 10.75% = £2,125.275 -> half-down = 212_527p
      //   Higher £4,730 @ 35.75% = £1,690.975 -> half-down = 169_097p
      val est26 = UkTaxEngine.estimate(
        ComprehensiveTaxInput(
          taxYear = "2026-27",
          employmentIncomeMinor = 3_000_000L,
          dividendIncomeMinor = 2_500_000L
        )
      )
      est26.rulesetVersion should contain("uk-hmrc-2026-27.v1")
      est26.dividendTax.get.totalDividendTaxMinor shouldBe (212_527L + 169_097L)
    }
  }

  "UkTaxEngine — National Insurance (Class 1 & Class 4)" - {
    "£70,000 Class 1 employment + £60,000 Class 4 self-employment computes exact 8%/2% and 6%/2% bands" in {
      // Class 1 on £70,000:
      //   Main (£50,270 - £12,570) = £37,700 @ 8% = £3,016.00 (301_600p)
      //   Upper (£70,000 - £50,270) = £19,730 @ 2% = £394.60 (39_460p) -> Total Class 1 = 341_060p
      // Class 4 on £60,000:
      //   Main £37,700 @ 6% = £2,262.00 (226_200p)
      //   Upper (£60,000 - £50,270) = £9,730 @ 2% = £194.60 (19_460p) -> Total Class 4 = 245_660p
      val est = UkTaxEngine.estimate(
        ComprehensiveTaxInput(
          taxYear = "2025-26",
          employmentIncomeMinor = 7_000_000L,
          selfEmploymentIncomeMinor = 6_000_000L
        )
      )
      val ni = est.nationalInsurance.get
      ni.class1Minor shouldBe 341_060L
      ni.class4Minor shouldBe 245_660L
      ni.totalNiMinor shouldBe 586_720L
    }
  }

  "UkTaxEngine — Capital Gains Tax (2024-25 10%/20% vs 2025-26/2026-27 18%/24%)" - {
    "applies £3,000 Annual Exempt Amount, offsets losses, and fills unused basic band before higher band" in {
      // Salary £40,000 -> taxable salary = £27,430 -> unused basic band = £37,700 - £27,430 = £10,270
      // Realized gains £25,000, realized losses £2,000 -> net gains = £23,000
      // Less £3,000 AEA -> taxable gains = £20,000:
      //   Basic slice = £10,270; Higher slice = £9,730
      //   2024-25 (10% / 20%): £1,027.00 + £1,946.00 = £2,973.00 (297_300p)
      //   2025-26 (18% / 24%): £1,848.60 + £2,335.20 = £4,183.80 (418_380p)
      val baseIn = ComprehensiveTaxInput(
        taxYear = "2024-25",
        employmentIncomeMinor = 4_000_000L,
        realizedGainsMinor = 2_500_000L,
        realizedLossesMinor = 200_000L,
        disposalCount = 3
      )
      val est24 = UkTaxEngine.estimate(baseIn)
      val est25 = UkTaxEngine.estimate(baseIn.copy(taxYear = "2025-26"))

      est24.capitalGainsTax.get.annualExemptUsedMinor shouldBe 300_000L
      est24.capitalGainsTax.get.taxableGainsMinor shouldBe 2_000_000L
      est24.capitalGainsTax.get.totalCgtMinor shouldBe 297_300L
      est25.capitalGainsTax.get.totalCgtMinor shouldBe 418_380L
    }
  }

  "UkTaxEngine — UK Corporation Tax (19% Small, 25% Main, 3/200 Marginal Relief & Associated Companies)" - {
    "computes exact 19% at £40k, 3/200 marginal relief at £100k (£22,750), and 25% at £300k" in {
      val small = UkTaxEngine
        .estimate(ComprehensiveTaxInput(taxYear = "2025-26", corporationProfitsMinor = 4_000_000L))
        .corporationTax
        .get
      small.rateRegime shouldBe "small_profits_19"
      small.totalCorporationTaxMinor shouldBe 760_000L // £7,600

      val marginal = UkTaxEngine
        .estimate(ComprehensiveTaxInput(taxYear = "2025-26", corporationProfitsMinor = 10_000_000L))
        .corporationTax
        .get
      marginal.rateRegime shouldBe "marginal_relief"
      marginal.marginalReliefMinor shouldBe 225_000L // (£250k - £100k) * 3/200 = £2,250
      marginal.totalCorporationTaxMinor shouldBe 2_275_000L // £25,000 - £2,250 = £22,750
      marginal.effectiveRatePct shouldBe 22.75

      val main = UkTaxEngine
        .estimate(ComprehensiveTaxInput(taxYear = "2025-26", corporationProfitsMinor = 30_000_000L))
        .corporationTax
        .get
      main.rateRegime shouldBe "main_rate_25"
      main.totalCorporationTaxMinor shouldBe 7_500_000L // £75,000

      // With 1 associated company, upper limit halves to £125,000, so £150,000 pays full 25% main rate!
      val assoc = UkTaxEngine
        .estimate(
          ComprehensiveTaxInput(
            taxYear = "2025-26",
            corporationProfitsMinor = 15_000_000L,
            associatedCompanies = 1
          )
        )
        .corporationTax
        .get
      assoc.effectiveLowerLimitMinor shouldBe 2_500_000L
      assoc.effectiveUpperLimitMinor shouldBe 12_500_000L
      assoc.rateRegime shouldBe "main_rate_25"
      assoc.totalCorporationTaxMinor shouldBe 3_750_000L
    }
  }

  "UkTaxEngine — Incomplete or Unsupported Jurisdictions & Tax Years" - {
    "returns status = incomplete_or_unsupported with explicit reasons instead of guessing" in {
      val sg = UkTaxEngine.estimate(
        ComprehensiveTaxInput(taxYear = "2025-26", jurisdiction = "sg", employmentIncomeMinor = 10_000_000L)
      )
      sg.status shouldBe "incomplete_or_unsupported"
      sg.incomeTax shouldBe None
      sg.missingOrUnsupportedReasons.exists(_.contains("Unsupported tax jurisdiction 'sg'")) shouldBe true

      val badYr = UkTaxEngine.estimate(ComprehensiveTaxInput(taxYear = "2020-21", jurisdiction = "uk"))
      badYr.status shouldBe "incomplete_or_unsupported"
      badYr.missingOrUnsupportedReasons.exists(_.contains("2020-21")) shouldBe true
    }
  }
}
