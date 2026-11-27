package com.kanzen.ledger

import java.util.UUID

/** Issue #32 & #37 — Peter Selinger multi-currency double-entry accounting helper.
  *
  * For single-currency transactions, validates that signed `amountMinor` splits sum to zero. For cross-currency
  * transactions (e.g., GBP bank account funding a USD security purchase or an SGD inter-account transfer), validates
  * economic value balance in `transactionCurrency` (posting at most minor-unit rounding dust to `FX-Rounding`) and
  * generates explicit `Trading:<CCY>` splits so **every currency bucket within a transaction sums to zero
  * independently** (`sum_{s in CCY} s.amountMinor == 0` for all `CCY`, AND `sum_s s.valueMinor == 0`).
  */
object TradingAccountHelper {

  final case class CanonicalAccountSpec(
      codeSuffix: String,
      name: String,
      accountType: String,
      currency: String,
      subkind: Option[String] = None
  )

  final case class EconomicLeg(
      account: CanonicalAccountSpec,
      amountMinor: Long,
      valueMinorOpt: Option[Long] = None,
      fxRateOpt: Option[Double] = None,
      memo: Option[String] = None,
      interEntityCounterpartyId: Option[UUID] = None
  ) {
    def normalizedCurrency: String = account.currency.trim.toUpperCase
  }

  final case class BalancedSplitPlan(
      account: CanonicalAccountSpec,
      amountMinor: Long,
      valueMinor: Long,
      fxRate: Option[Double],
      memo: Option[String],
      interEntityCounterpartyId: Option[UUID],
      isTradingSplit: Boolean
  )

  final case class BalancedTransactionPlan(
      transactionCurrency: String,
      splits: List[BalancedSplitPlan],
      currenciesInvolved: List[String],
      isMultiCurrency: Boolean
  )

  /** Maximum allowed minor-unit rounding residual across FX-converted legs before rejecting as unbalanced. */
  val MaxRoundingResidualMinor: Long = 5L

  def tradingAccountSpec(currency: String): CanonicalAccountSpec = {
    val ccy = currency.trim.toUpperCase
    CanonicalAccountSpec(
      codeSuffix = s"TRADING:$ccy",
      name = s"Trading:$ccy",
      accountType = "equity",
      currency = ccy,
      subkind = Some("trading")
    )
  }

  def roundingAccountSpec(currency: String): CanonicalAccountSpec = {
    val ccy = currency.trim.toUpperCase
    CanonicalAccountSpec(
      codeSuffix = s"3950:FX-ROUNDING:$ccy",
      name = s"FX Rounding ($ccy)",
      accountType = "equity",
      currency = ccy,
      subkind = Some("fx_rounding")
    )
  }

  def balance(
      legs: List[EconomicLeg],
      preferredTransactionCurrency: Option[String] = None,
      maxRoundingResidualMinor: Long = MaxRoundingResidualMinor
  ): Either[String, BalancedTransactionPlan] = {
    val nonZeroLegs = legs.filter(_.amountMinor != 0L)
    if (nonZeroLegs.isEmpty) Left("transaction has no non-zero economic splits")
    else {
      val distinctCurrencies = nonZeroLegs.map(_.normalizedCurrency).distinct.sorted
      if (distinctCurrencies.size == 1) {
        val ccy = distinctCurrencies.head
        if (nonZeroLegs.size < 2)
          Left(s"single-currency ($ccy) transaction requires at least 2 non-zero splits")
        else {
          val total = nonZeroLegs.map(_.amountMinor).sum
          if (total != 0L)
            Left(s"single-currency ($ccy) splits do not balance: signed sum is $total minor units")
          else {
            val planned = nonZeroLegs.map { leg =>
              BalancedSplitPlan(
                account = leg.account.copy(currency = ccy),
                amountMinor = leg.amountMinor,
                valueMinor = leg.amountMinor,
                fxRate = Some(1.0),
                memo = leg.memo,
                interEntityCounterpartyId = leg.interEntityCounterpartyId,
                isTradingSplit = false
              )
            }
            Right(
              BalancedTransactionPlan(
                transactionCurrency = ccy,
                splits = planned,
                currenciesInvolved = List(ccy),
                isMultiCurrency = false
              )
            )
          }
        }
      } else {
        val txCcy = preferredTransactionCurrency
          .map(_.trim.toUpperCase)
          .filter(_.nonEmpty)
          .getOrElse(nonZeroLegs.head.normalizedCurrency)

        val resolvedEither: Either[String, List[BalancedSplitPlan]] =
          nonZeroLegs.foldLeft[Either[String, List[BalancedSplitPlan]]](Right(Nil)) { (accE, leg) =>
            accE.flatMap { acc =>
              val ccy = leg.normalizedCurrency
              if (ccy == txCcy) {
                Right(
                  acc :+ BalancedSplitPlan(
                    account = leg.account.copy(currency = ccy),
                    amountMinor = leg.amountMinor,
                    valueMinor = leg.amountMinor,
                    fxRate = Some(1.0),
                    memo = leg.memo,
                    interEntityCounterpartyId = leg.interEntityCounterpartyId,
                    isTradingSplit = false
                  )
                )
              } else {
                (leg.valueMinorOpt, leg.fxRateOpt) match {
                  case (Some(v), rateOpt) =>
                    if ((v > 0 && leg.amountMinor < 0) || (v < 0 && leg.amountMinor > 0))
                      Left(
                        s"cross-currency leg ($ccy) has mismatched sign between amountMinor (${leg.amountMinor}) and valueMinor ($v)"
                      )
                    else {
                      val derivedRate = rateOpt.orElse {
                        if (leg.amountMinor != 0L) Some(math.abs(v.toDouble / leg.amountMinor.toDouble)) else None
                      }
                      Right(
                        acc :+ BalancedSplitPlan(
                          account = leg.account.copy(currency = ccy),
                          amountMinor = leg.amountMinor,
                          valueMinor = v,
                          fxRate = derivedRate,
                          memo = leg.memo,
                          interEntityCounterpartyId = leg.interEntityCounterpartyId,
                          isTradingSplit = false
                        )
                      )
                    }
                  case (None, Some(rate)) if rate > 0.0 =>
                    val v = math.round(leg.amountMinor.toDouble * rate)
                    Right(
                      acc :+ BalancedSplitPlan(
                        account = leg.account.copy(currency = ccy),
                        amountMinor = leg.amountMinor,
                        valueMinor = v,
                        fxRate = Some(rate),
                        memo = leg.memo,
                        interEntityCounterpartyId = leg.interEntityCounterpartyId,
                        isTradingSplit = false
                      )
                    )
                  case _ =>
                    Left(
                      s"cross-currency leg in $ccy requires an explicit FX rate or settled value in $txCcy"
                    )
                }
              }
            }
          }

        resolvedEither.flatMap { basePlans =>
          val valueSum = basePlans.map(_.valueMinor).sum
          if (math.abs(valueSum) > maxRoundingResidualMinor) {
            Left(
              s"cross-currency economic values do not balance in $txCcy (signed residual = $valueSum minor units exceeds rounding tolerance $maxRoundingResidualMinor)"
            )
          } else {
            val withRounding: List[BalancedSplitPlan] =
              if (valueSum == 0L) basePlans
              else
                basePlans :+ BalancedSplitPlan(
                  account = roundingAccountSpec(txCcy),
                  amountMinor = -valueSum,
                  valueMinor = -valueSum,
                  fxRate = Some(1.0),
                  memo = Some(s"Cross-currency rounding adjustment ($txCcy)"),
                  interEntityCounterpartyId = None,
                  isTradingSplit = false
                )

            val allCurrencies = withRounding.map(_.account.currency).distinct.sorted
            val tradingSplits: List[BalancedSplitPlan] = allCurrencies.flatMap { ccy =>
              val bucket = withRounding.filter(_.account.currency == ccy)
              val amtSum = bucket.map(_.amountMinor).sum
              val valSum = bucket.map(_.valueMinor).sum
              if (amtSum == 0L && valSum == 0L) None
              else {
                val effRate =
                  if (ccy == txCcy) Some(1.0)
                  else if (amtSum != 0L) Some(math.abs(valSum.toDouble / amtSum.toDouble))
                  else None
                Some(
                  BalancedSplitPlan(
                    account = tradingAccountSpec(ccy),
                    amountMinor = -amtSum,
                    valueMinor = -valSum,
                    fxRate = effRate,
                    memo = Some(s"Peter Selinger multi-currency trading split ($ccy)"),
                    interEntityCounterpartyId = None,
                    isTradingSplit = true
                  )
                )
              }
            }

            val finalSplits = withRounding ++ tradingSplits
            val perCurrencyOk = GeneralLedger.balancedPerCurrency(
              finalSplits.map(s => s.account.currency -> s.amountMinor)
            )
            val totalValueOk = finalSplits.map(_.valueMinor).sum == 0L
            if (!perCurrencyOk || !totalValueOk)
              Left("internal invariant failure: trading-account splits failed per-currency or value balance check")
            else
              Right(
                BalancedTransactionPlan(
                  transactionCurrency = txCcy,
                  splits = finalSplits,
                  currenciesInvolved = allCurrencies,
                  isMultiCurrency = true
                )
              )
          }
        }
      }
    }
  }
}
