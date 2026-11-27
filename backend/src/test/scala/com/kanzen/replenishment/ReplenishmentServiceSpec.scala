package com.kanzen.replenishment

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDate
import java.util.UUID

/** F36 / Issue #18 unit tests (FreeSpec): explainable cadence across regular, sparse, outlier, seasonal, and
  * user-corrected/dismissed regimes.
  */
class ReplenishmentServiceSpec extends AnyFreeSpec with Matchers {
  private def obs(dates: LocalDate*): List[PurchaseObservation] =
    dates.toList.map(d => PurchaseObservation(Some(UUID.randomUUID()), d, 1.0))

  "ReplenishmentService" - {
    "learns a weekly cadence" in {
      val weekly =
        List(LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 8), LocalDate.of(2026, 5, 15), LocalDate.of(2026, 5, 22))
      ReplenishmentService.avgIntervalDays(weekly) shouldBe Some(7.0)
    }
    "predicts the next purchase" in {
      ReplenishmentService.predictedNext(LocalDate.of(2026, 5, 22), 7.0) shouldBe LocalDate.of(2026, 5, 29)
    }
    "needs >= 2 data points" in {
      ReplenishmentService.avgIntervalDays(List(LocalDate.of(2026, 5, 1))) shouldBe None
    }
    "flags due soon within the lead" in {
      ReplenishmentService.dueSoon(LocalDate.of(2026, 5, 24), LocalDate.of(2026, 5, 22), 3) shouldBe true
    }

    "sparse history without manual cadence reports insufficient_history and invents no fake date" in {
      val single = obs(LocalDate.of(2026, 5, 1))
      val res = ReplenishmentService.analyze(single, LocalDate.of(2026, 5, 10))
      res.evidence.regime shouldBe "insufficient_history"
      res.cadenceDays shouldBe None
      res.predictedDueOn shouldBe None
      res.dueSoon shouldBe false
      res.confidence shouldBe 0.0
    }

    "sparse history with manual cadence falls back transparently with low confidence" in {
      val single = obs(LocalDate.of(2026, 5, 1))
      val res =
        ReplenishmentService.analyze(single, LocalDate.of(2026, 5, 12), leadDays = 5, manualCadenceDays = Some(14.0))
      res.evidence.regime shouldBe "sparse_manual_fallback"
      res.cadenceDays shouldBe Some(14.0)
      res.predictedDueOn shouldBe Some(LocalDate.of(2026, 5, 15))
      res.dueSoon shouldBe true
      res.confidence should (be > 0.0 and be <= 0.40)
    }

    "trims a 6-month vacation gap so weekly milk cadence is preserved" in {
      val history = obs(
        LocalDate.of(2026, 1, 1),
        LocalDate.of(2026, 1, 8),
        LocalDate.of(2026, 1, 15),
        LocalDate.of(2026, 1, 22),
        LocalDate.of(2026, 7, 21), // 180-day summer travel gap
        LocalDate.of(2026, 7, 28)
      )
      val res = ReplenishmentService.analyze(history, LocalDate.of(2026, 8, 2), leadDays = 4)
      res.evidence.regime shouldBe "outlier_trimmed"
      res.evidence.outlierIntervalsDays should contain(180.0)
      res.cadenceDays.get shouldBe (7.0 +- 0.5)
      res.predictedDueOn shouldBe Some(LocalDate.of(2026, 8, 4))
      res.dueSoon shouldBe true
      res.confidence should be >= 0.70
    }

    "detects multi-year seasonal clustering and rolls off-season predictions to the next season window" in {
      val poolSeason = obs(
        LocalDate.of(2024, 6, 5),
        LocalDate.of(2024, 6, 22),
        LocalDate.of(2024, 7, 10),
        LocalDate.of(2025, 6, 8),
        LocalDate.of(2025, 6, 25),
        LocalDate.of(2025, 8, 25)
      )
      val res = ReplenishmentService.analyze(poolSeason, LocalDate.of(2025, 11, 1), leadDays = 14)
      res.evidence.regime shouldBe "seasonal"
      res.evidence.seasonalMonths should contain allOf (6, 7, 8)
      res.evidence.seasonalNote.isDefined shouldBe true
      // Predicted next purchase after late Aug rolls out of autumn into next summer season (June 2026)
      res.predictedDueOn shouldBe Some(LocalDate.of(2026, 6, 1))
      res.dueSoon shouldBe false
    }

    "respects explicit user cadence corrections and adapts to dismissals" in {
      val biweekly = obs(
        LocalDate.of(2026, 3, 1),
        LocalDate.of(2026, 3, 15),
        LocalDate.of(2026, 3, 29),
        LocalDate.of(2026, 4, 12)
      )
      val dismissed = ReplenishmentService.analyze(biweekly, LocalDate.of(2026, 4, 20), dismissalCount = 2)
      dismissed.cadenceDays.get shouldBe (18.2 +- 0.2) // +30% stretch from 2 dismissals
      dismissed.evidence.dismissalFactor shouldBe 1.30

      val corrected =
        ReplenishmentService.analyze(biweekly, LocalDate.of(2026, 4, 20), overrideCadenceDays = Some(21.0))
      corrected.evidence.regime shouldBe "user_corrected"
      corrected.cadenceDays shouldBe Some(21.0)
      corrected.predictedDueOn shouldBe Some(LocalDate.of(2026, 5, 3))
      corrected.confidence shouldBe 0.90
    }
  }
}
