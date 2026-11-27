package com.kanzen.finance

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.time.{Instant, LocalDate}
import java.util.UUID

/** F14 / Issue #19 unit tests: transfer detection, split conservation, allocation state, and explainable scoring. */
class ReconciliationServiceSpec extends AnyFreeSpec with Matchers {
  "ReconciliationService.isTransferPair" - {
    "equal-and-opposite amounts are a transfer" in {
      ReconciliationService.isTransferPair(-100000L, 100000L) shouldBe true
      ReconciliationService.isTransferPair(100000L, -100000L) shouldBe true
    }
    "same-sign amounts are not a transfer" in {
      ReconciliationService.isTransferPair(-100000L, -100000L) shouldBe false
    }
    "zero is not a transfer" in {
      ReconciliationService.isTransferPair(0L, 0L) shouldBe false
    }
  }

  "ReconciliationService.scoreMatch (auto-suggest)" - {
    "exact amount + merchant + currency scores highest and is suggestable" in {
      val (score, reasons) =
        ReconciliationService.scoreMatch(184000L, Some("Hudson Sandler"), "GBP", 184000L, Some("Hudson Sandler"), "GBP")
      score shouldBe 100
      reasons should contain("amount matches exactly")
      reasons should contain("merchant matches")
      (score >= ReconciliationService.suggestThreshold) shouldBe true
    }
    "near amount (within 2%) on its own is below the suggest threshold" in {
      val (score, _) = ReconciliationService.scoreMatch(10000L, None, "GBP", 10100L, None, "USD")
      score shouldBe 35
      (score >= ReconciliationService.suggestThreshold) shouldBe false
    }
    "amount sign is ignored (a debit matches a positive receipt total)" in {
      val (score, _) = ReconciliationService.scoreMatch(-4250L, Some("Waitrose"), "GBP", 4250L, Some("Waitrose"), "GBP")
      score shouldBe 100
    }
    "unrelated amounts + merchants score zero" in {
      val (score, _) = ReconciliationService.scoreMatch(50000L, Some("Selfridges"), "GBP", 999L, Some("Bonhams"), "USD")
      score shouldBe 0
    }
  }

  "ReconciliationService.validateSplits (#19 conservation invariant)" - {
    "accepts >= 2 positive split lines summing to abs(txAmountMinor)" in {
      val lines = List(
        SplitLineIn(6000L, categoryLabel = Some("Groceries")),
        SplitLineIn(4000L, categoryLabel = Some("Household"))
      )
      val res = ReconciliationService.validateSplits(-10000L, "debit", lines)
      res.map(_.map(_.amountMinor)) shouldBe Right(List(6000L, 4000L))
    }

    "normalizes all-negative lines on a debit transaction when magnitudes conserve total" in {
      val lines = List(SplitLineIn(-3500L), SplitLineIn(-6500L))
      val res = ReconciliationService.validateSplits(10000L, "debit", lines)
      res.map(_.map(_.amountMinor)) shouldBe Right(List(3500L, 6500L))
    }

    "rejects non-conserving sums or single-line splits" in {
      ReconciliationService.validateSplits(10000L, "debit", List(SplitLineIn(10000L))).isLeft shouldBe true
      val badSum = ReconciliationService.validateSplits(10000L, "debit", List(SplitLineIn(5000L), SplitLineIn(4999L)))
      badSum.left.exists(_.contains("Split conservation violated")) shouldBe true
    }
  }

  "ReconciliationService partial & explainable candidate scoring (#19)" - {
    "transitions unreconciled -> partially_reconciled -> reconciled" in {
      ReconciliationService.allocationState(0L, 10000L) shouldBe "unreconciled"
      ReconciliationService.allocationState(4000L, 10000L) shouldBe "partially_reconciled"
      ReconciliationService.allocationState(10000L, 10000L) shouldBe "reconciled"
    }

    "explains exact amount + ±Nd date match to a recurring Bill" in {
      val bid = UUID.randomUUID()
      val cand = ReconciliationService.scoreBillCandidate(
        txAmountMinor = 14500L,
        txDirection = "debit",
        txBookedOn = Some(LocalDate.of(2026, 11, 12)),
        txLabel = Some("THAMES WATER DD"),
        txCurrency = "GBP",
        billId = bid,
        payee = "Thames Water",
        billAmountMinor = 14500L,
        billCurrency = "GBP",
        nextDue = Some(LocalDate.of(2026, 11, 10))
      )
      cand.isDefined shouldBe true
      cand.get.score shouldBe 100
      cand.get.explanation should include("Exact amount")
      cand.get.explanation should include("±2d date match")
      cand.get.explanation should include("Bill 'Thames Water'")
    }

    "explains opposite-sign cross-account transfer candidates and CategorizationLearner evidence" in {
      val acctA = UUID.randomUUID()
      val acctB = UUID.randomUUID()
      val d = LocalDate.of(2026, 11, 20)
      val outTx = RichBankTx(
        UUID.randomUUID(),
        acctA,
        None,
        Some(d),
        250000L,
        "GBP",
        "debit",
        Some("Transfer"),
        None,
        "unmatched",
        "standard",
        None,
        None,
        0L
      )
      val inTx = RichBankTx(
        UUID.randomUUID(),
        acctB,
        None,
        Some(d),
        250000L,
        "GBP",
        "credit",
        Some("Transfer"),
        None,
        "unmatched",
        "standard",
        None,
        None,
        0L
      )
      val xfer = ReconciliationService.scoreTransferCandidate(outTx, "Coutts Current", inTx, "DBS Reserve")
      xfer.isDefined shouldBe true
      xfer.get.explanation should include("Opposite-sign same-day match across accounts")
      xfer.get.explanation should include("Internal transfer")

      val rule = CategoryRule(
        id = UUID.randomUUID(),
        tenantId = UUID.randomUUID(),
        patternKind = "merchant",
        normalizedPattern = "waitrose",
        displayPattern = "Waitrose",
        categoryId = None,
        categoryLabel = "Groceries",
        confirmationCount = 4,
        correctionCount = 0,
        lastTxId = None,
        updatedBy = None,
        updatedAt = Instant.EPOCH
      )
      val sug = CategorizationLearner.suggestFromTenantRules(Some("WAITROSE CANARY WHARF"), None, List(rule), Nil)
      sug.map(_.explanation) shouldBe Some(
        "Matched 4 prior confirmed categorizations of 'WAITROSE' -> Groceries in this workspace"
      )
    }
  }
}
