package com.kanzen.ledger

import cats.syntax.all._
import com.kanzen.events.{Consumer, EventRepo}
import com.kanzen.fx.FxRepo
import com.kanzen.ledger.TradingAccountHelper.{BalancedTransactionPlan, CanonicalAccountSpec, EconomicLeg}
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json
import io.circe.syntax._

import java.time.LocalDate
import java.util.UUID

/** Issue #32 — Deterministic, balanced, idempotent domain-event double-entry ledger posting cookbook (`gl_transactions`
  * + `gl_splits`) with Peter Selinger multi-currency `Trading:<CCY>` splits and reviewable `ledger_posting_failures`
  * queue for unsupported, ambiguous, closed-period, or unbalanced events.
  */
object LedgerPostingCookbook extends Consumer {
  override val name: String = "LedgerPostingCookbook"

  sealed trait PostingOutcome
  object PostingOutcome {
    final case class Posted(
        transactionId: UUID,
        kind: String,
        splitCount: Int,
        currencies: List[String],
        multiCurrency: Boolean
    ) extends PostingOutcome
    final case class AlreadyPosted(transactionId: UUID) extends PostingOutcome
    final case class QueuedForReview(failure: LedgerPostingFailure) extends PostingOutcome
  }

  final case class DomainEventCommand(
      tenantId: UUID,
      ownerId: UUID,
      entityId: Option[UUID],
      eventType: String,
      occurredOn: LocalDate,
      sourceEventId: Option[UUID],
      idempotencyKey: Option[String],
      payload: Json
  )

  private final case class RecipeDraft(
      kind: String,
      description: String,
      transactionCurrency: String,
      legs: List[EconomicLeg]
  )

  private def okDraft(d: RecipeDraft): ConnectionIO[Either[String, RecipeDraft]] =
    d.asRight[String].pure[ConnectionIO]

  private def errDraft(msg: String): ConnectionIO[Either[String, RecipeDraft]] =
    msg.asLeft[RecipeDraft].pure[ConnectionIO]

  private def okLeg(l: EconomicLeg): ConnectionIO[Either[String, EconomicLeg]] =
    l.asRight[String].pure[ConnectionIO]

  private def errLeg(msg: String): ConnectionIO[Either[String, EconomicLeg]] =
    msg.asLeft[EconomicLeg].pure[ConnectionIO]

  private def sanitizeCategory(raw: Option[String]): String =
    raw
      .map(_.trim.toUpperCase.replaceAll("[^A-Z0-9_]", "_").replaceAll("_+", "_").stripPrefix("_").stripSuffix("_"))
      .filter(_.nonEmpty)
      .getOrElse("GENERAL")

  def canonicalAccountCode(entityId: Option[UUID], spec: CanonicalAccountSpec): String =
    entityId match {
      case Some(eid) => s"ent-${eid.toString.take(8)}:${spec.codeSuffix}"
      case None => s"gl:${spec.codeSuffix}"
    }

  private def cashSpec(ccy: String, label: Option[String] = None): CanonicalAccountSpec = {
    val c = ccy.trim.toUpperCase
    val suffix = label.map(l => s"1010:${sanitizeCategory(Some(l))}:$c").getOrElse(s"1010:BANK:$c")
    val nm = label.map(l => s"$l ($c)").getOrElse(s"Cash & Bank ($c)")
    CanonicalAccountSpec(suffix, nm, "asset", c, Some("cash"))
  }

  private def clearingSpec(ccy: String): CanonicalAccountSpec = {
    val c = ccy.trim.toUpperCase
    CanonicalAccountSpec(s"1020:CLEARING:$c", s"Reconciliation Clearing ($c)", "asset", c, Some("clearing"))
  }

  private def inputVatSpec(ccy: String): CanonicalAccountSpec = {
    val c = ccy.trim.toUpperCase
    CanonicalAccountSpec(s"1200:INPUT-VAT:$c", s"Input VAT Receivable ($c)", "asset", c, Some("tax_receivable"))
  }

  private def registryAssetSpec(ccy: String): CanonicalAccountSpec = {
    val c = ccy.trim.toUpperCase
    CanonicalAccountSpec(s"1400:ASSETS:$c", s"Registry & Collectible Assets ($c)", "asset", c, Some("registry_asset"))
  }

  private def securityAssetSpec(ccy: String): CanonicalAccountSpec = {
    val c = ccy.trim.toUpperCase
    CanonicalAccountSpec(s"1500:SECURITIES:$c", s"Investment Securities at Cost ($c)", "asset", c, Some("security"))
  }

  private def payableSpec(ccy: String): CanonicalAccountSpec = {
    val c = ccy.trim.toUpperCase
    CanonicalAccountSpec(s"2000:AP:$c", s"Accounts Payable ($c)", "liability", c, Some("payable"))
  }

  private def liabilitySpec(ccy: String): CanonicalAccountSpec = {
    val c = ccy.trim.toUpperCase
    CanonicalAccountSpec(s"2100:BORROWINGS:$c", s"Liabilities & Borrowings ($c)", "liability", c, Some("loan"))
  }

  private def taxPayableSpec(ccy: String): CanonicalAccountSpec = {
    val c = ccy.trim.toUpperCase
    CanonicalAccountSpec(s"2200:TAX-PAYABLE:$c", s"Tax Provision Payable ($c)", "liability", c, Some("tax_payable"))
  }

  private def revaluationReserveSpec(ccy: String): CanonicalAccountSpec = {
    val c = ccy.trim.toUpperCase
    CanonicalAccountSpec(
      s"3100:REVALUATION:$c",
      s"Asset Revaluation Reserve ($c)",
      "equity",
      c,
      Some("revaluation_reserve")
    )
  }

  private def dividendIncomeSpec(ccy: String): CanonicalAccountSpec = {
    val c = ccy.trim.toUpperCase
    CanonicalAccountSpec(s"4100:DIVIDENDS:$c", s"Dividend & Distribution Income ($c)", "income", c, Some("dividend"))
  }

  private def capitalGainSpec(ccy: String): CanonicalAccountSpec = {
    val c = ccy.trim.toUpperCase
    CanonicalAccountSpec(s"4200:CAPITAL-GAINS:$c", s"Realized Capital Gains ($c)", "income", c, Some("capital_gain"))
  }

  private def expenseSpec(ccy: String, category: Option[String]): CanonicalAccountSpec = {
    val c = ccy.trim.toUpperCase
    val cat = sanitizeCategory(category)
    CanonicalAccountSpec(s"5000:EXPENSE:$cat:$c", s"Operating Expense — $cat ($c)", "expense", c, Some("operating"))
  }

  private def interestExpenseSpec(ccy: String): CanonicalAccountSpec = {
    val c = ccy.trim.toUpperCase
    CanonicalAccountSpec(s"5200:INTEREST:$c", s"Interest & Finance Expense ($c)", "expense", c, Some("interest"))
  }

  private def capitalLossSpec(ccy: String): CanonicalAccountSpec = {
    val c = ccy.trim.toUpperCase
    CanonicalAccountSpec(
      s"5300:CAPITAL-LOSSES:$c",
      s"Realized Capital & Asset Losses ($c)",
      "expense",
      c,
      Some("capital_loss")
    )
  }

  private def taxExpenseSpec(ccy: String): CanonicalAccountSpec = {
    val c = ccy.trim.toUpperCase
    CanonicalAccountSpec(s"5400:TAX-EXPENSE:$c", s"Tax Provision Expense ($c)", "expense", c, Some("tax"))
  }

  private def strOpt(j: Json, keys: String*): Option[String] =
    keys.iterator
      .flatMap(k => j.hcursor.get[Option[String]](k).toOption.flatten)
      .map(_.trim)
      .find(_.nonEmpty)

  private def longOpt(j: Json, keys: String*): Option[Long] =
    keys.iterator.flatMap(k => j.hcursor.get[Option[Long]](k).toOption.flatten).nextOption()

  private def doubleOpt(j: Json, keys: String*): Option[Double] =
    keys.iterator.flatMap(k => j.hcursor.get[Option[Double]](k).toOption.flatten).nextOption()

  private def boolOpt(j: Json, keys: String*): Option[Boolean] =
    keys.iterator.flatMap(k => j.hcursor.get[Option[Boolean]](k).toOption.flatten).nextOption()

  private def uuidOpt(j: Json, keys: String*): Option[UUID] =
    keys.iterator
      .flatMap(k => j.hcursor.get[Option[String]](k).toOption.flatten)
      .flatMap(s => scala.util.Try(UUID.fromString(s.trim)).toOption)
      .nextOption()

  private def resolveSettlementCreditLeg(
      tenantId: UUID,
      occurredOn: LocalDate,
      primaryCcy: String,
      primaryAmountMinor: Long,
      payload: Json,
      bankAccountLabel: Option[String] = None,
      memo: Option[String] = None,
      interEntityCounterpartyId: Option[UUID] = None
  ): ConnectionIO[Either[String, EconomicLeg]] = {
    val pCcy = primaryCcy.trim.toUpperCase
    val settledCcy = strOpt(payload, "settledCurrency", "settled_currency", "fundingCurrency", "funding_currency")
      .map(_.toUpperCase)
      .getOrElse(pCcy)
    if (settledCcy == pCcy) {
      okLeg(
        EconomicLeg(
          account = cashSpec(pCcy, bankAccountLabel),
          amountMinor = -primaryAmountMinor,
          valueMinorOpt = Some(-primaryAmountMinor),
          fxRateOpt = Some(1.0),
          memo = memo,
          interEntityCounterpartyId = interEntityCounterpartyId
        )
      )
    } else {
      val settledMinorOpt =
        longOpt(payload, "settledAmountMinor", "settled_amount_minor", "fundingAmountMinor", "funding_amount_minor")
      val explicitRateOpt = doubleOpt(payload, "fxRate", "fx_rate")
      settledMinorOpt match {
        case Some(sm) if sm > 0L =>
          okLeg(
            EconomicLeg(
              account = cashSpec(settledCcy, bankAccountLabel),
              amountMinor = -sm,
              valueMinorOpt = Some(-primaryAmountMinor),
              fxRateOpt = explicitRateOpt.orElse(Some(primaryAmountMinor.toDouble / sm.toDouble)),
              memo = memo,
              interEntityCounterpartyId = interEntityCounterpartyId
            )
          )
        case _ =>
          explicitRateOpt match {
            case Some(r) if r > 0.0 =>
              val settledMinor = math.round(primaryAmountMinor.toDouble / r)
              if (settledMinor <= 0L) errLeg(s"computed settled amount in $settledCcy is non-positive")
              else
                okLeg(
                  EconomicLeg(
                    account = cashSpec(settledCcy, bankAccountLabel),
                    amountMinor = -settledMinor,
                    valueMinorOpt = Some(-primaryAmountMinor),
                    fxRateOpt = Some(r),
                    memo = memo,
                    interEntityCounterpartyId = interEntityCounterpartyId
                  )
                )
            case _ =>
              FxRepo.resolveCrossRateOn(Some(tenantId), pCcy, settledCcy, occurredOn).map {
                case None =>
                  Left(
                    s"no historical FX rate available for $pCcy -> $settledCcy on or before $occurredOn to balance cross-currency settlement"
                  )
                case Some(obs) =>
                  val settledMinor = math.round(primaryAmountMinor.toDouble * obs.rate)
                  if (settledMinor <= 0L)
                    Left(s"converted amount in $settledCcy is zero for $primaryAmountMinor $pCcy")
                  else
                    Right(
                      EconomicLeg(
                        account = cashSpec(settledCcy, bankAccountLabel),
                        amountMinor = -settledMinor,
                        valueMinorOpt = Some(-primaryAmountMinor),
                        fxRateOpt = Some(1.0 / obs.rate),
                        memo = memo,
                        interEntityCounterpartyId = interEntityCounterpartyId
                      )
                    )
              }
          }
      }
    }
  }

  private def enrichReconciliationPayload(tenantId: UUID, payload: Json): ConnectionIO[Json] = {
    val hasAmount = longOpt(payload, "amountMinor", "amount_minor").isDefined
    if (hasAmount) payload.pure[ConnectionIO]
    else {
      uuidOpt(payload, "txnId", "txn_id") match {
        case None => payload.pure[ConnectionIO]
        case Some(tid) =>
          sql"""select bt.amount_minor, fa.currency, bt.description
                from bank_transactions bt
                join financial_accounts fa on fa.id = bt.account_id
                where bt.id = $tid and bt.tenant_id = $tenantId and fa.tenant_id = $tenantId"""
            .query[(Long, String, Option[String])]
            .option
            .map {
              case Some((amt, ccy, desc)) =>
                payload.deepMerge(
                  Json.obj(
                    "amountMinor" -> math.abs(amt).asJson,
                    "currency" -> ccy.asJson,
                    "description" -> desc.asJson
                  )
                )
              case None => payload
            }
      }
    }
  }

  private def buildRecipe(cmd: DomainEventCommand): ConnectionIO[Either[String, RecipeDraft]] = {
    val p = cmd.payload
    val interEntityOpt = uuidOpt(p, "interEntityCounterpartyId", "inter_entity_counterparty_id")

    cmd.eventType match {
      case "bill.paid" | "bill.paid_marked" | "payment.recorded" =>
        (longOpt(p, "amountMinor", "amount_minor"), strOpt(p, "currency")) match {
          case (Some(amt), Some(ccy)) if amt > 0L =>
            val settleAp = boolOpt(p, "settlePayable", "settle_payable").getOrElse(false)
            val cat = strOpt(p, "category")
            val payee = strOpt(p, "payee", "description").getOrElse("Bill payment")
            val debitSpec = if (settleAp) payableSpec(ccy) else expenseSpec(ccy, cat)
            val debitLeg = EconomicLeg(
              account = debitSpec,
              amountMinor = amt,
              valueMinorOpt = Some(amt),
              fxRateOpt = Some(1.0),
              memo = Some(payee),
              interEntityCounterpartyId = interEntityOpt
            )
            resolveSettlementCreditLeg(
              cmd.tenantId,
              cmd.occurredOn,
              ccy,
              amt,
              p,
              memo = Some(payee),
              interEntityCounterpartyId = interEntityOpt
            ).map(_.map { creditLeg =>
              RecipeDraft(
                kind = "expense",
                description = s"Payment recorded — $payee",
                transactionCurrency = ccy.toUpperCase,
                legs = List(debitLeg, creditLeg)
              )
            })
          case _ =>
            errDraft(s"${cmd.eventType} requires positive amountMinor and currency")
        }

      case "expense.approved" | "expense.recorded" =>
        (longOpt(p, "amountMinor", "amount_minor"), strOpt(p, "currency")) match {
          case (Some(amt), Some(ccy)) if amt > 0L =>
            val vatReclaimable = boolOpt(p, "vatReclaimable", "vat_reclaimable").getOrElse(false)
            val rawVat = longOpt(p, "vatMinor", "vat_minor").getOrElse(0L)
            if (rawVat < 0L || rawVat >= amt)
              errDraft(s"${cmd.eventType} has invalid vatMinor ($rawVat) relative to amountMinor ($amt)")
            else {
              val reclaimableVat = if (vatReclaimable) rawVat else 0L
              val netExpense = amt - reclaimableVat
              val cat = strOpt(p, "category", "taxCategory", "tax_category")
              val payee = strOpt(p, "payee", "description").getOrElse("Approved expense")
              val creditTarget = strOpt(p, "creditAccount", "credit_account").getOrElse("payable")
              val debitLegs = List(
                Some(
                  EconomicLeg(
                    account = expenseSpec(ccy, cat),
                    amountMinor = netExpense,
                    valueMinorOpt = Some(netExpense),
                    fxRateOpt = Some(1.0),
                    memo = Some(payee),
                    interEntityCounterpartyId = interEntityOpt
                  )
                ),
                if (reclaimableVat > 0L)
                  Some(
                    EconomicLeg(
                      account = inputVatSpec(ccy),
                      amountMinor = reclaimableVat,
                      valueMinorOpt = Some(reclaimableVat),
                      fxRateOpt = Some(1.0),
                      memo = Some(s"Input VAT — $payee")
                    )
                  )
                else None
              ).flatten

              if (creditTarget.equalsIgnoreCase("bank") || creditTarget.equalsIgnoreCase("cash")) {
                resolveSettlementCreditLeg(
                  cmd.tenantId,
                  cmd.occurredOn,
                  ccy,
                  amt,
                  p,
                  memo = Some(payee),
                  interEntityCounterpartyId = interEntityOpt
                ).map(_.map { creditLeg =>
                  RecipeDraft("expense", s"Expense — $payee", ccy.toUpperCase, debitLegs :+ creditLeg)
                })
              } else {
                val apLeg = EconomicLeg(
                  account = payableSpec(ccy),
                  amountMinor = -amt,
                  valueMinorOpt = Some(-amt),
                  fxRateOpt = Some(1.0),
                  memo = Some(payee),
                  interEntityCounterpartyId = interEntityOpt
                )
                okDraft(RecipeDraft("expense", s"Expense accrued — $payee", ccy.toUpperCase, debitLegs :+ apLeg))
              }
            }
          case _ =>
            errDraft(s"${cmd.eventType} requires positive amountMinor and currency")
        }

      case "reconciliation.matched" | "reconciliation.confirmed" =>
        enrichReconciliationPayload(cmd.tenantId, p).flatMap { enriched =>
          (longOpt(enriched, "amountMinor", "amount_minor"), strOpt(enriched, "currency")) match {
            case (Some(amt), Some(ccy)) if amt > 0L =>
              val desc = strOpt(enriched, "description", "merchant").getOrElse("Bank reconciliation settlement")
              val settleAp = boolOpt(enriched, "settlePayable", "settle_payable").getOrElse(true)
              val debitSpec = if (settleAp) payableSpec(ccy) else clearingSpec(ccy)
              val debitLeg = EconomicLeg(
                account = debitSpec,
                amountMinor = amt,
                valueMinorOpt = Some(amt),
                fxRateOpt = Some(1.0),
                memo = Some(desc),
                interEntityCounterpartyId = interEntityOpt
              )
              resolveSettlementCreditLeg(cmd.tenantId, cmd.occurredOn, ccy, amt, enriched, memo = Some(desc)).map(
                _.map { creditLeg =>
                  RecipeDraft("transfer", s"Reconciliation — $desc", ccy.toUpperCase, List(debitLeg, creditLeg))
                }
              )
            case _ =>
              errDraft(s"${cmd.eventType} requires resolvable positive amountMinor and currency")
          }
        }

      case "transfer.linked" =>
        val fromCcyOpt = strOpt(p, "fromCurrency", "from_currency", "currency")
        val fromAmtOpt = longOpt(p, "fromAmountMinor", "from_amount_minor", "amountMinor", "amount_minor")
        val toCcyOpt = strOpt(p, "toCurrency", "to_currency").orElse(fromCcyOpt)
        val toAmtOpt = longOpt(p, "toAmountMinor", "to_amount_minor").orElse(fromAmtOpt)
        (fromCcyOpt, fromAmtOpt, toCcyOpt, toAmtOpt) match {
          case (Some(fCcy), Some(fAmt), Some(tCcy), Some(tAmt)) if fAmt > 0L && tAmt > 0L =>
            val fromLabel = strOpt(p, "fromAccountLabel", "from_account_label").getOrElse("SOURCE_BANK")
            val toLabel = strOpt(p, "toAccountLabel", "to_account_label").getOrElse("DEST_BANK")
            val desc = strOpt(p, "description").getOrElse(s"Transfer $fromLabel -> $toLabel")
            val fUpper = fCcy.toUpperCase
            val tUpper = tCcy.toUpperCase
            if (fUpper == tUpper && fAmt != tAmt)
              errDraft(
                s"same-currency transfer ($fUpper) has unequal fromAmountMinor ($fAmt) and toAmountMinor ($tAmt)"
              )
            else {
              val creditFrom = EconomicLeg(
                account = cashSpec(fUpper, Some(fromLabel)),
                amountMinor = -fAmt,
                valueMinorOpt = Some(-fAmt),
                fxRateOpt = Some(1.0),
                memo = Some(desc),
                interEntityCounterpartyId = interEntityOpt
              )
              val debitTo = EconomicLeg(
                account = cashSpec(tUpper, Some(toLabel)),
                amountMinor = tAmt,
                valueMinorOpt = Some(fAmt),
                fxRateOpt = Some(fAmt.toDouble / tAmt.toDouble),
                memo = Some(desc),
                interEntityCounterpartyId = interEntityOpt
              )
              okDraft(RecipeDraft("transfer", desc, fUpper, List(debitTo, creditFrom)))
            }
          case _ =>
            errDraft("transfer.linked requires positive fromAmountMinor/toAmountMinor and currency")
        }

      case "asset.acquired" =>
        (longOpt(p, "amountMinor", "costMinor", "cost_minor"), strOpt(p, "currency")) match {
          case (Some(cost), Some(ccy)) if cost > 0L =>
            val title = strOpt(p, "title", "description").getOrElse("Registry asset acquisition")
            val debitAsset = EconomicLeg(
              account = registryAssetSpec(ccy),
              amountMinor = cost,
              valueMinorOpt = Some(cost),
              fxRateOpt = Some(1.0),
              memo = Some(title)
            )
            resolveSettlementCreditLeg(cmd.tenantId, cmd.occurredOn, ccy, cost, p, memo = Some(title)).map(_.map {
              creditBank =>
                RecipeDraft("acquisition", s"Asset acquired — $title", ccy.toUpperCase, List(debitAsset, creditBank))
            })
          case _ =>
            errDraft("asset.acquired requires positive costMinor/amountMinor and currency")
        }

      case "asset.revalued" =>
        val priorOpt = longOpt(p, "priorMinor", "prior_minor")
        val nextOpt = longOpt(p, "newMinor", "new_minor", "amountMinor")
        val deltaDirect = longOpt(p, "deltaMinor", "delta_minor")
        val resolvedDelta = deltaDirect.orElse((priorOpt, nextOpt).mapN((pr, nx) => nx - pr))
        (resolvedDelta, strOpt(p, "currency")) match {
          case (Some(delta), Some(ccy)) if delta != 0L =>
            val title = strOpt(p, "title", "description").getOrElse("Asset revaluation")
            val assetLeg = EconomicLeg(
              account = registryAssetSpec(ccy),
              amountMinor = delta,
              valueMinorOpt = Some(delta),
              fxRateOpt = Some(1.0),
              memo = Some(title)
            )
            val reserveLeg = EconomicLeg(
              account = revaluationReserveSpec(ccy),
              amountMinor = -delta,
              valueMinorOpt = Some(-delta),
              fxRateOpt = Some(1.0),
              memo = Some(title)
            )
            okDraft(
              RecipeDraft("adjustment", s"Asset revaluation — $title", ccy.toUpperCase, List(assetLeg, reserveLeg))
            )
          case _ =>
            errDraft("asset.revalued requires non-zero deltaMinor (or priorMinor & newMinor) and currency")
        }

      case "asset.disposed" =>
        (
          longOpt(p, "costBasisMinor", "cost_basis_minor", "carryingMinor"),
          longOpt(p, "proceedsMinor", "proceeds_minor"),
          strOpt(p, "currency")
        ) match {
          case (Some(cost), Some(proceeds), Some(ccy))
              if cost >= 0L && proceeds >= 0L && (cost > 0L || proceeds > 0L) =>
            val title = strOpt(p, "title", "description").getOrElse("Asset disposal")
            val gainOrLoss = proceeds - cost
            val baseLegs = List(
              if (proceeds > 0L)
                Some(
                  EconomicLeg(
                    account = cashSpec(ccy),
                    amountMinor = proceeds,
                    valueMinorOpt = Some(proceeds),
                    fxRateOpt = Some(1.0),
                    memo = Some(s"Disposal proceeds — $title")
                  )
                )
              else None,
              if (cost > 0L)
                Some(
                  EconomicLeg(
                    account = registryAssetSpec(ccy),
                    amountMinor = -cost,
                    valueMinorOpt = Some(-cost),
                    fxRateOpt = Some(1.0),
                    memo = Some(s"Derecognize basis — $title")
                  )
                )
              else None,
              if (gainOrLoss > 0L)
                Some(
                  EconomicLeg(
                    account = capitalGainSpec(ccy),
                    amountMinor = -gainOrLoss,
                    valueMinorOpt = Some(-gainOrLoss),
                    fxRateOpt = Some(1.0),
                    memo = Some(s"Realized gain — $title")
                  )
                )
              else if (gainOrLoss < 0L)
                Some(
                  EconomicLeg(
                    account = capitalLossSpec(ccy),
                    amountMinor = -gainOrLoss,
                    valueMinorOpt = Some(-gainOrLoss),
                    fxRateOpt = Some(1.0),
                    memo = Some(s"Realized loss — $title")
                  )
                )
              else None
            ).flatten
            okDraft(RecipeDraft("adjustment", s"Asset disposed — $title", ccy.toUpperCase, baseLegs))
          case _ =>
            errDraft("asset.disposed requires non-negative costBasisMinor, proceedsMinor, and currency")
        }

      case "investment.lot_acquired" =>
        (longOpt(p, "costBasisMinor", "cost_basis_minor", "amountMinor"), strOpt(p, "currency")) match {
          case (Some(cost), Some(secCcy)) if cost > 0L =>
            val feeMinor = longOpt(p, "feeMinor", "fee_minor").getOrElse(0L)
            if (feeMinor < 0L) errDraft("investment.lot_acquired feeMinor cannot be negative")
            else {
              val sym = strOpt(p, "symbol", "description").getOrElse("Security lot")
              val totalOutflowInSecCcy = cost + feeMinor
              val secLeg = EconomicLeg(
                account = securityAssetSpec(secCcy),
                amountMinor = cost,
                valueMinorOpt = Some(cost),
                fxRateOpt = Some(1.0),
                memo = Some(s"Acquire $sym")
              )
              val feeLegOpt =
                if (feeMinor > 0L)
                  Some(
                    EconomicLeg(
                      account = expenseSpec(secCcy, Some("BROKERAGE_FEES")),
                      amountMinor = feeMinor,
                      valueMinorOpt = Some(feeMinor),
                      fxRateOpt = Some(1.0),
                      memo = Some(s"Brokerage fee — $sym")
                    )
                  )
                else None
              resolveSettlementCreditLeg(
                cmd.tenantId,
                cmd.occurredOn,
                secCcy,
                totalOutflowInSecCcy,
                p,
                memo = Some(s"Fund purchase — $sym")
              ).map(_.map { bankLeg =>
                RecipeDraft(
                  kind = "acquisition",
                  description = s"Security lot acquired — $sym",
                  transactionCurrency = secCcy.toUpperCase,
                  legs = List(Some(secLeg), feeLegOpt, Some(bankLeg)).flatten
                )
              })
            }
          case _ =>
            errDraft("investment.lot_acquired requires positive costBasisMinor and currency")
        }

      case "investment.dividend" =>
        val grossOpt = longOpt(p, "grossAmountMinor", "gross_amount_minor", "amountMinor", "amount_minor")
        val wht = longOpt(p, "withholdingTaxMinor", "withholding_tax_minor").getOrElse(0L)
        val ccyOpt = strOpt(p, "currency")
        (grossOpt, ccyOpt) match {
          case (Some(gross), Some(ccy)) if gross > 0L && wht >= 0L && wht <= gross =>
            val net = longOpt(p, "netAmountMinor", "net_amount_minor").getOrElse(gross - wht)
            if (net + wht != gross)
              errDraft(s"investment.dividend net ($net) + withholding ($wht) != gross ($gross)")
            else {
              val reinvested = boolOpt(p, "reinvested").getOrElse(
                strOpt(p, "kind").exists(_.equalsIgnoreCase("reinvested_dividend"))
              )
              val sym = strOpt(p, "symbol", "description").getOrElse("Security dividend")
              val debitTarget = if (reinvested) securityAssetSpec(ccy) else cashSpec(ccy)
              val legs = List(
                if (net > 0L)
                  Some(
                    EconomicLeg(
                      account = debitTarget,
                      amountMinor = net,
                      valueMinorOpt = Some(net),
                      fxRateOpt = Some(1.0),
                      memo = Some(s"Dividend — $sym")
                    )
                  )
                else None,
                if (wht > 0L)
                  Some(
                    EconomicLeg(
                      account = taxExpenseSpec(ccy),
                      amountMinor = wht,
                      valueMinorOpt = Some(wht),
                      fxRateOpt = Some(1.0),
                      memo = Some(s"Dividend withholding tax — $sym")
                    )
                  )
                else None,
                Some(
                  EconomicLeg(
                    account = dividendIncomeSpec(ccy),
                    amountMinor = -gross,
                    valueMinorOpt = Some(-gross),
                    fxRateOpt = Some(1.0),
                    memo = Some(s"Dividend income — $sym")
                  )
                )
              ).flatten
              okDraft(RecipeDraft("income", s"Dividend — $sym", ccy.toUpperCase, legs))
            }
          case _ =>
            errDraft("investment.dividend requires positive grossAmountMinor, valid withholdingTaxMinor, and currency")
        }

      case "investment.disposed" =>
        (
          longOpt(p, "costBasisMinor", "cost_basis_minor"),
          longOpt(p, "proceedsMinor", "proceeds_minor"),
          strOpt(p, "currency")
        ) match {
          case (Some(cost), Some(proceeds), Some(ccy)) if cost > 0L && proceeds >= 0L =>
            val sym = strOpt(p, "symbol", "description").getOrElse("Security disposal")
            val gain = proceeds - cost
            val legs = List(
              if (proceeds > 0L)
                Some(
                  EconomicLeg(
                    account = cashSpec(ccy),
                    amountMinor = proceeds,
                    valueMinorOpt = Some(proceeds),
                    fxRateOpt = Some(1.0),
                    memo = Some(s"Sale proceeds — $sym")
                  )
                )
              else None,
              Some(
                EconomicLeg(
                  account = securityAssetSpec(ccy),
                  amountMinor = -cost,
                  valueMinorOpt = Some(-cost),
                  fxRateOpt = Some(1.0),
                  memo = Some(s"FIFO cost closed — $sym")
                )
              ),
              if (gain > 0L)
                Some(
                  EconomicLeg(
                    account = capitalGainSpec(ccy),
                    amountMinor = -gain,
                    valueMinorOpt = Some(-gain),
                    fxRateOpt = Some(1.0),
                    memo = Some(s"Realized capital gain — $sym")
                  )
                )
              else if (gain < 0L)
                Some(
                  EconomicLeg(
                    account = capitalLossSpec(ccy),
                    amountMinor = -gain,
                    valueMinorOpt = Some(-gain),
                    fxRateOpt = Some(1.0),
                    memo = Some(s"Realized capital loss — $sym")
                  )
                )
              else None
            ).flatten
            okDraft(RecipeDraft("adjustment", s"Security disposed — $sym", ccy.toUpperCase, legs))
          case _ =>
            errDraft("investment.disposed requires positive costBasisMinor, non-negative proceedsMinor, and currency")
        }

      case "liability.drawdown" =>
        (longOpt(p, "principalMinor", "principal_minor", "amountMinor"), strOpt(p, "currency")) match {
          case (Some(principal), Some(ccy)) if principal > 0L =>
            val nm = strOpt(p, "name", "description").getOrElse("Facility drawdown")
            val legs = List(
              EconomicLeg(
                account = cashSpec(ccy),
                amountMinor = principal,
                valueMinorOpt = Some(principal),
                fxRateOpt = Some(1.0),
                memo = Some(nm),
                interEntityCounterpartyId = interEntityOpt
              ),
              EconomicLeg(
                account = liabilitySpec(ccy),
                amountMinor = -principal,
                valueMinorOpt = Some(-principal),
                fxRateOpt = Some(1.0),
                memo = Some(nm),
                interEntityCounterpartyId = interEntityOpt
              )
            )
            okDraft(RecipeDraft("transfer", s"Liability drawdown — $nm", ccy.toUpperCase, legs))
          case _ =>
            errDraft("liability.drawdown requires positive principalMinor/amountMinor and currency")
        }

      case "liability.repayment" =>
        (longOpt(p, "principalMinor", "principal_minor", "amountMinor"), strOpt(p, "currency")) match {
          case (Some(principal), Some(ccy)) if principal >= 0L =>
            val interest = longOpt(p, "interestMinor", "interest_minor").getOrElse(0L)
            val totalOutflow = principal + interest
            if (interest < 0L || totalOutflow <= 0L)
              errDraft("liability.repayment requires non-negative principal/interest with positive total outflow")
            else {
              val nm = strOpt(p, "name", "description").getOrElse("Liability repayment")
              val debitLegs = List(
                if (principal > 0L)
                  Some(
                    EconomicLeg(
                      account = liabilitySpec(ccy),
                      amountMinor = principal,
                      valueMinorOpt = Some(principal),
                      fxRateOpt = Some(1.0),
                      memo = Some(s"Principal reduction — $nm"),
                      interEntityCounterpartyId = interEntityOpt
                    )
                  )
                else None,
                if (interest > 0L)
                  Some(
                    EconomicLeg(
                      account = interestExpenseSpec(ccy),
                      amountMinor = interest,
                      valueMinorOpt = Some(interest),
                      fxRateOpt = Some(1.0),
                      memo = Some(s"Interest — $nm"),
                      interEntityCounterpartyId = interEntityOpt
                    )
                  )
                else None
              ).flatten
              resolveSettlementCreditLeg(
                cmd.tenantId,
                cmd.occurredOn,
                ccy,
                totalOutflow,
                p,
                memo = Some(nm),
                interEntityCounterpartyId = interEntityOpt
              ).map(_.map { creditBank =>
                RecipeDraft("transfer", s"Liability repayment — $nm", ccy.toUpperCase, debitLegs :+ creditBank)
              })
            }
          case _ =>
            errDraft("liability.repayment requires principalMinor and currency")
        }

      case "tax.provision" =>
        (longOpt(p, "amountMinor", "amount_minor"), strOpt(p, "currency")) match {
          case (Some(amt), Some(ccy)) if amt > 0L =>
            val desc = strOpt(p, "description", "taxYear", "tax_year").getOrElse("Tax provision")
            val legs = List(
              EconomicLeg(
                account = taxExpenseSpec(ccy),
                amountMinor = amt,
                valueMinorOpt = Some(amt),
                fxRateOpt = Some(1.0),
                memo = Some(desc)
              ),
              EconomicLeg(
                account = taxPayableSpec(ccy),
                amountMinor = -amt,
                valueMinorOpt = Some(-amt),
                fxRateOpt = Some(1.0),
                memo = Some(desc)
              )
            )
            okDraft(RecipeDraft("adjustment", s"Tax provision — $desc", ccy.toUpperCase, legs))
          case _ =>
            errDraft("tax.provision requires positive amountMinor and currency")
        }

      case other =>
        errDraft(s"unsupported_domain_event: '$other' has no deterministic double-entry posting recipe")
    }
  }

  private def queueFailure(cmd: DomainEventCommand, reason: String): ConnectionIO[PostingOutcome] =
    GlRepo
      .recordPostingFailure(
        cmd.tenantId,
        Some(cmd.ownerId),
        cmd.sourceEventId,
        cmd.idempotencyKey,
        cmd.eventType,
        cmd.payload,
        reason
      )
      .map(f => PostingOutcome.QueuedForReview(f): PostingOutcome)

  private def executeCorrectionOrReversal(cmd: DomainEventCommand): ConnectionIO[PostingOutcome] = {
    val targetOpt = uuidOpt(
      cmd.payload,
      "reversesTransactionId",
      "reverses_transaction_id",
      "targetTransactionId",
      "target_transaction_id"
    )
    targetOpt match {
      case None =>
        queueFailure(cmd, "reversal/correction event missing reversesTransactionId")
      case Some(targetTxId) =>
        GlRepo.transactionHeader(targetTxId, cmd.tenantId).flatMap {
          case None =>
            queueFailure(cmd, s"target transaction $targetTxId not found in tenant")
          case Some((origEntityOpt, _, origTxCcy)) =>
            val effectiveEntity = cmd.entityId.orElse(origEntityOpt)
            for {
              origSplits <- GlRepo.splitsFullOf(targetTxId, cmd.tenantId)
              accts <- GlRepo.findAccounts(origSplits.map(_.accountId), cmd.tenantId)
              entityIds = accts.flatMap(_.entityId).toSet ++ effectiveEntity.toSet
              lockOpt <- GlRepo.activePeriodLockOn(cmd.tenantId, entityIds, cmd.occurredOn)
              res <- lockOpt match {
                case Some(lockedThrough) =>
                  queueFailure(cmd, s"period_locked: accounting period is locked through $lockedThrough")
                case None if origSplits.isEmpty =>
                  queueFailure(cmd, s"target transaction $targetTxId has no splits to reverse")
                case None =>
                  val reason = strOpt(cmd.payload, "reason", "description").getOrElse(s"Reversal of $targetTxId")
                  for {
                    revId <- GlRepo.insertTransactionFull(
                      ownerId = cmd.ownerId,
                      entityId = effectiveEntity,
                      kind = "reversal",
                      description = Some(reason),
                      occurredOn = cmd.occurredOn,
                      reverses = Some(targetTxId),
                      sourceEventId = cmd.sourceEventId,
                      idempotencyKey = cmd.idempotencyKey,
                      transactionCurrency = origTxCcy,
                      tenantId = cmd.tenantId
                    )
                    _ <- origSplits.traverse_ { s =>
                      GlRepo.insertSplitFull(
                        txnId = revId,
                        accountId = s.accountId,
                        amountMinor = -s.amountMinor,
                        valueMinor = -s.valueMinor,
                        fxRate = s.fxRate,
                        memo = Some(s.memo.fold(s"Reversal of $targetTxId")(m => s"Reversal: $m")),
                        interEntityCounterpartyId = s.interEntityCounterpartyId,
                        tenantId = cmd.tenantId
                      )
                    }
                  } yield {
                    val ccys = accts.map(_.currency).distinct.sorted
                    PostingOutcome.Posted(
                      transactionId = revId,
                      kind = "reversal",
                      splitCount = origSplits.size,
                      currencies = ccys,
                      multiCurrency = ccys.size > 1
                    ): PostingOutcome
                  }
              }
            } yield res
        }
    }
  }

  def postEvent(cmd: DomainEventCommand): ConnectionIO[PostingOutcome] = {
    val effectiveIdem = cmd.idempotencyKey
      .map(_.trim)
      .filter(_.nonEmpty)
      .orElse(cmd.sourceEventId.map(id => s"evt:$id"))

    val normalizedCmd = cmd.copy(
      eventType = cmd.eventType.trim.toLowerCase,
      idempotencyKey = effectiveIdem
    )

    GlRepo
      .findTransactionByIdempotency(normalizedCmd.tenantId, normalizedCmd.idempotencyKey, normalizedCmd.sourceEventId)
      .flatMap {
        case Some(existingTxnId) =>
          (PostingOutcome.AlreadyPosted(existingTxnId): PostingOutcome).pure[ConnectionIO]
        case None =>
          if (normalizedCmd.eventType == "correction" || normalizedCmd.eventType == "reversal")
            executeCorrectionOrReversal(normalizedCmd)
          else
            GlRepo
              .activePeriodLockOn(
                normalizedCmd.tenantId,
                normalizedCmd.entityId.toSet,
                normalizedCmd.occurredOn
              )
              .flatMap {
                case Some(lockedThrough) =>
                  queueFailure(normalizedCmd, s"period_locked: accounting period is locked through $lockedThrough")
                case None =>
                  buildRecipe(normalizedCmd).flatMap {
                    case Left(reason) =>
                      queueFailure(normalizedCmd, reason)
                    case Right(draft) =>
                      TradingAccountHelper.balance(draft.legs, Some(draft.transactionCurrency)) match {
                        case Left(balanceErr) =>
                          queueFailure(normalizedCmd, s"unbalanced_recipe: $balanceErr")
                        case Right(plan: BalancedTransactionPlan) =>
                          persistPlan(normalizedCmd, draft.kind, draft.description, plan)
                      }
                  }
              }
      }
  }

  private def persistPlan(
      cmd: DomainEventCommand,
      kind: String,
      description: String,
      plan: BalancedTransactionPlan
  ): ConnectionIO[PostingOutcome] =
    for {
      txnId <- GlRepo.insertTransactionFull(
        ownerId = cmd.ownerId,
        entityId = cmd.entityId,
        kind = kind,
        description = Some(description),
        occurredOn = cmd.occurredOn,
        reverses = None,
        sourceEventId = cmd.sourceEventId,
        idempotencyKey = cmd.idempotencyKey,
        transactionCurrency = plan.transactionCurrency,
        tenantId = cmd.tenantId
      )
      _ <- plan.splits.traverse_ { sp =>
        val code = canonicalAccountCode(cmd.entityId, sp.account)
        GlRepo
          .ensureAccount(
            ownerId = cmd.ownerId,
            entityId = cmd.entityId,
            code = code,
            name = sp.account.name,
            accountType = sp.account.accountType,
            currency = sp.account.currency,
            subkind = sp.account.subkind,
            tenantId = cmd.tenantId
          )
          .flatMap { acct =>
            GlRepo.insertSplitFull(
              txnId = txnId,
              accountId = acct.id,
              amountMinor = sp.amountMinor,
              valueMinor = sp.valueMinor,
              fxRate = sp.fxRate,
              memo = sp.memo,
              interEntityCounterpartyId = sp.interEntityCounterpartyId,
              tenantId = cmd.tenantId
            )
          }
      }
    } yield (PostingOutcome.Posted(
      transactionId = txnId,
      kind = kind,
      splitCount = plan.splits.size,
      currencies = plan.currenciesInvolved,
      multiCurrency = plan.isMultiCurrency
    ): PostingOutcome)

  val AccountingOutboxEventTypes: Set[String] = Set(
    "bill.paid",
    "bill.paid_marked",
    "payment.recorded",
    "expense.approved",
    "expense.recorded",
    "reconciliation.matched",
    "reconciliation.confirmed",
    "transfer.linked",
    "asset.acquired",
    "asset.revalued",
    "asset.disposed",
    "investment.lot_acquired",
    "investment.dividend",
    "investment.disposed",
    "liability.drawdown",
    "liability.repayment",
    "tax.provision",
    "correction",
    "reversal"
  )

  def fromOutboxRow(row: EventRepo.OutboxRow, fallbackOwnerId: UUID): DomainEventCommand = {
    val c = row.payload.hcursor
    val owner = c.get[UUID]("owner_id").toOption.getOrElse(fallbackOwnerId)
    val innerPayload = c.downField("payload").focus.getOrElse(row.payload)
    val entityOpt = uuidOpt(innerPayload, "entityId", "entity_id")
    val occurredOn = strOpt(innerPayload, "occurredOn", "occurred_on", "paidOn", "paid_on", "incurredOn", "incurred_on")
      .flatMap(s => scala.util.Try(LocalDate.parse(s)).toOption)
      .getOrElse(LocalDate.now())
    DomainEventCommand(
      tenantId = row.tenantId,
      ownerId = owner,
      entityId = entityOpt,
      eventType = row.eventType,
      occurredOn = occurredOn,
      sourceEventId = Some(row.id),
      idempotencyKey = Some(s"outbox:${row.id}"),
      payload = innerPayload
    )
  }

  override def handle(evt: EventRepo.OutboxRow): ConnectionIO[Unit] =
    if (!AccountingOutboxEventTypes.contains(evt.eventType.trim.toLowerCase)) ().pure[ConnectionIO]
    else {
      val ownerOpt = evt.payload.hcursor.get[UUID]("owner_id").toOption
      ownerOpt match {
        case None => ().pure[ConnectionIO]
        case Some(owner) => postEvent(fromOutboxRow(evt, owner)).void
      }
    }

  def syncTenantOutbox(tenantId: UUID, fallbackOwnerId: UUID): ConnectionIO[(Int, Int, Int)] =
    sql"""select id, event_type, aggregate_type, aggregate_id, payload, seq, tenant_id
          from event_outbox
          where tenant_id = $tenantId
          order by seq asc"""
      .query[EventRepo.OutboxRow]
      .to[List]
      .flatMap { rows =>
        val eligible = rows.filter(r => AccountingOutboxEventTypes.contains(r.eventType.trim.toLowerCase))
        eligible
          .traverse(r => postEvent(fromOutboxRow(r, fallbackOwnerId)))
          .map { outcomes =>
            val posted = outcomes.count {
              case _: PostingOutcome.Posted => true
              case _ => false
            }
            val deduped = outcomes.count {
              case _: PostingOutcome.AlreadyPosted => true
              case _ => false
            }
            val queued = outcomes.count {
              case _: PostingOutcome.QueuedForReview => true
              case _ => false
            }
            (posted, deduped, queued)
          }
      }
}
