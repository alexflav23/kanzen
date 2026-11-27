package com.kanzen.ledger

import com.kanzen.ledger.TradingAccountHelper.{CanonicalAccountSpec, EconomicLeg}
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

/** Issue #32 — Unit tests for Peter Selinger multi-currency double-entry trading-account balancing. */
class TradingAccountHelperSpec extends AnyFreeSpec with Matchers {

  private def bank(ccy: String) = CanonicalAccountSpec(s"1010:BANK:$ccy", s"Bank ($ccy)", "asset", ccy, Some("cash"))
  private def sec(ccy: String) = CanonicalAccountSpec(s"1500:SEC:$ccy", s"Sec ($ccy)", "asset", ccy, Some("security"))

  "TradingAccountHelper.balance" - {
    "balances single-currency legs without generating Trading:<CCY> splits" in {
      val plan = TradingAccountHelper
        .balance(
          List(
            EconomicLeg(sec("GBP"), 250_000L),
            EconomicLeg(bank("GBP"), -250_000L)
          )
        )
        .toOption
        .get

      plan.isMultiCurrency shouldBe false
      plan.splits.exists(_.isTradingSplit) shouldBe false
      plan.splits.map(_.amountMinor).sum shouldBe 0L
    }

    "generates explicit Trading:USD and Trading:GBP splits so every currency bucket sums to zero independently" in {
      // Buy $1,000 (100_000 USD minor) funded by £800 (-80_000 GBP minor)
      val plan = TradingAccountHelper
        .balance(
          List(
            EconomicLeg(sec("USD"), 100_000L, valueMinorOpt = Some(100_000L), fxRateOpt = Some(1.0)),
            EconomicLeg(bank("GBP"), -80_000L, valueMinorOpt = Some(-100_000L), fxRateOpt = Some(1.25))
          ),
          preferredTransactionCurrency = Some("USD")
        )
        .toOption
        .get

      plan.isMultiCurrency shouldBe true
      plan.currenciesInvolved shouldBe List("GBP", "USD")
      plan.splits.count(_.isTradingSplit) shouldBe 2

      val byCcy = plan.splits.groupBy(_.account.currency)
      byCcy("USD").map(_.amountMinor).sum shouldBe 0L
      byCcy("GBP").map(_.amountMinor).sum shouldBe 0L
      plan.splits.map(_.valueMinor).sum shouldBe 0L
      plan.splits.find(s => s.isTradingSplit && s.account.currency == "USD").get.amountMinor shouldBe -100_000L
      plan.splits.find(s => s.isTradingSplit && s.account.currency == "GBP").get.amountMinor shouldBe 80_000L
    }

    "absorbs tiny FX rounding dust (<= 5 minor units) into FX-ROUNDING while rejecting genuinely unbalanced cross-currency values" in {
      val roundedOk = TradingAccountHelper.balance(
        List(
          EconomicLeg(sec("USD"), 33_333L, valueMinorOpt = Some(33_333L)),
          EconomicLeg(bank("GBP"), -26_666L, valueMinorOpt = Some(-33_332L)) // 1 cent FX rounding dust
        ),
        preferredTransactionCurrency = Some("USD")
      )
      roundedOk.isRight shouldBe true
      val p = roundedOk.toOption.get
      p.splits.groupBy(_.account.currency).foreach { case (_, sp) =>
        sp.map(_.amountMinor).sum shouldBe 0L
      }
      p.splits.map(_.valueMinor).sum shouldBe 0L

      val unbalanced = TradingAccountHelper.balance(
        List(
          EconomicLeg(sec("USD"), 100_000L, valueMinorOpt = Some(100_000L)),
          EconomicLeg(bank("GBP"), -50_000L, valueMinorOpt = Some(-62_500L)) // $375 gap!
        ),
        preferredTransactionCurrency = Some("USD")
      )
      unbalanced.isLeft shouldBe true
    }
  }
}
