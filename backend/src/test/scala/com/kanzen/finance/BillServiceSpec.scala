package com.kanzen.finance

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.time.{Instant, LocalDate}

/** F15 / Issue #31 unit tests: ±15% variance detection, baseline recalibration, schedule roll-forward, and property TZ.
  */
class BillServiceSpec extends AnyFreeSpec with Matchers {
  "BillService" - {
    "flags the SP Group +59.6% jump (S$384.20 -> S$612.80)" in {
      BillService.isVariance(38420L, 61280L) shouldBe true
    }
    "does not flag a small +1.5% change" in {
      BillService.isVariance(38420L, 39000L) shouldBe false
    }
    "flags a -20% drop too (absolute)" in {
      BillService.isVariance(100000L, 80000L) shouldBe true
    }
    "computes the signed percentage" in {
      BillService.variancePct(100000L, 159600L) shouldBe (0.596 +- 0.001)
    }
    "treats a zero baseline as no variance" in {
      BillService.isVariance(0L, 50000L) shouldBe false
    }
    "#31 recalibrateBaseline resets last_seen_minor & clears variance_flag when expected amount is edited" in {
      val (prev, last, flag) =
        BillService.recalibrateBaseline(
          oldAmountMinor = 10000L,
          newAmountMinor = 15000L,
          oldLastSeenMinor = Some(10200L),
          oldPrevSeenMinor = Some(10000L),
          oldVarianceFlag = true
        )
      prev shouldBe Some(10200L)
      last shouldBe Some(15000L)
      flag shouldBe false
      BillService.isVariance(last.get, 15200L) shouldBe false
      BillService.isVariance(last.get, 18000L) shouldBe true
    }
    "#31 advanceDueDate rolls weekly, monthly (clamping month-end), quarterly, semi-annually, and annually" in {
      val jan31 = LocalDate.of(2026, 1, 31)
      BillService.advanceDueDate(jan31, Some("monthly")) shouldBe LocalDate.of(2026, 2, 28)
      BillService.advanceDueDate(jan31, Some("quarterly")) shouldBe LocalDate.of(2026, 4, 30)
      BillService.advanceDueDate(jan31, Some("semi_annually")) shouldBe LocalDate.of(2026, 7, 31)
      BillService.advanceDueDate(jan31, Some("annually")) shouldBe LocalDate.of(2027, 1, 31)
      BillService.advanceDueDate(LocalDate.of(2026, 11, 1), Some("weekly")) shouldBe LocalDate.of(2026, 11, 8)
    }
    "#31 propertyLocalDate resolves timezone boundary accurately between Europe/London and Asia/Singapore" in {
      val lateUtc = Instant.parse("2026-11-30T22:30:00Z")
      BillService.propertyLocalDate(lateUtc, "Europe/London") shouldBe LocalDate.of(2026, 11, 30)
      BillService.propertyLocalDate(lateUtc, "Asia/Singapore") shouldBe LocalDate.of(2026, 12, 1)
    }
  }
}
