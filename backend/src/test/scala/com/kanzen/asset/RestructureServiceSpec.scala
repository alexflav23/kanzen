package com.kanzen.asset

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

/** F24 / #30 unit test (FreeSpec): split & proportional reallocation conserve exact integer minor units. */
class RestructureServiceSpec extends AnyFreeSpec with Matchers {
  "RestructureService.splitCost" - {
    "spreads remainder so allocations sum to the total" in {
      val parts = RestructureService.splitCost(100L, 3)
      parts shouldBe List(34L, 33L, 33L)
      parts.sum shouldBe 100L
    }
    "splits evenly when divisible" in {
      RestructureService.splitCost(60L, 6) shouldBe List.fill(6)(10L)
    }
    "always sums to the original (property-ish)" in {
      RestructureService.splitCost(99999L, 7).sum shouldBe 99999L
    }
  }

  "RestructureService.allocateProportional" - {
    "allocates proportionally by weight and conserves exact minor-unit sum" in {
      val parts = RestructureService.allocateProportional(1000L, List(1L, 2L, 3L))
      parts.sum shouldBe 1000L
      parts shouldBe List(167L, 333L, 500L)
    }
    "conserves prime minor-unit totals across arbitrary weights" in {
      val parts = RestructureService.allocateProportional(1234567L, List(3L, 5L, 11L, 2L))
      parts.sum shouldBe 1234567L
    }
  }
}
