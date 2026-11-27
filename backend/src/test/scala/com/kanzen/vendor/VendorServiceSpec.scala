package com.kanzen.vendor

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDate

/** F09 / Issue #35 unit tests (FreeSpec): insurance-currency gating + connected-history pagination & query helpers. */
class VendorServiceSpec extends AnyFreeSpec with Matchers {
  val today: LocalDate = LocalDate.of(2026, 5, 23)

  "VendorService.insured" - {
    "true when insurance is valid in the future" in {
      VendorService.insured(Some(today.plusDays(30)), today) shouldBe true
    }
    "false when expired" in {
      VendorService.insured(Some(today.minusDays(1)), today) shouldBe false
    }
    "false when unknown" in {
      VendorService.insured(None, today) shouldBe false
    }
    "true on the exact expiry day" in {
      VendorService.insured(Some(today), today) shouldBe true
    }
  }

  "VendorService history helpers" - {
    "normalizes valid history kinds and aliases" in {
      VendorService.normalizeHistoryKind(None) shouldBe Right("all")
      VendorService.normalizeHistoryKind(Some("bills")) shouldBe Right("finance")
      VendorService.normalizeHistoryKind(Some("asset_roles")) shouldBe Right("assets")
      VendorService.normalizeHistoryKind(Some("maintenance")) shouldBe Right("maintenance")
      VendorService.normalizeHistoryKind(Some("bogus")).isLeft shouldBe true
    }
    "clamps pagination bounds and slices pages accurately" in {
      VendorService.clampLimit(Some(0)) shouldBe 1
      VendorService.clampLimit(Some(500)) shouldBe 100
      VendorService.clampOffset(Some(-5)) shouldBe 0
      VendorService.slicePage(List("a", "b", "c", "d", "e"), limit = 2, offset = 1) shouldBe (List("b", "c"), 5)
    }
    "matches case-insensitive search terms across optional fields" in {
      VendorService.matchesQuery(Some("boiler"), None, Some("Annual Boiler Service")) shouldBe true
      VendorService.matchesQuery(Some("chiller"), None, Some("Annual Boiler Service")) shouldBe false
      VendorService.matchesQuery(Some("   "), None) shouldBe true
    }
  }
}
