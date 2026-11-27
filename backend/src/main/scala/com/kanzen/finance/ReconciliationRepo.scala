package com.kanzen.finance

import cats.syntax.all._
import com.kanzen.fx.FxRepo
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.{Instant, LocalDate}
import java.time.temporal.ChronoUnit
import java.util.UUID

sealed trait ReconciliationError {
  def message: String
}
object ReconciliationError {
  final case class NotFound(message: String) extends ReconciliationError
  final case class BadRequest(message: String) extends ReconciliationError
  final case class Conflict(code: String, message: String) extends ReconciliationError
}

final case class RichBankTx(
    id: UUID,
    accountId: UUID,
    providerTxId: Option[String],
    bookedOn: Option[LocalDate],
    amountMinor: Long,
    currency: String,
    direction: String,
    description: Option[String],
    merchant: Option[String],
    reconciliationState: String,
    classification: String,
    categoryId: Option[UUID],
    categoryLabel: Option[String],
    allocatedMinor: Long
) {
  def absAmountMinor: Long = math.abs(amountMinor)
  def remainingMinor: Long = math.max(0L, absAmountMinor - allocatedMinor)
}

final case class SplitLineIn(
    amountMinor: Long,
    categoryId: Option[UUID] = None,
    categoryLabel: Option[String] = None,
    propertyId: Option[UUID] = None,
    description: Option[String] = None,
    expenseId: Option[UUID] = None,
    billPaymentId: Option[UUID] = None
)

final case class TransactionSplitRow(
    id: UUID,
    tenantId: UUID,
    bankTransactionId: UUID,
    lineNumber: Int,
    amountMinor: Long,
    currency: String,
    categoryId: Option[UUID],
    categoryLabel: Option[String],
    propertyId: Option[UUID],
    description: Option[String],
    expenseId: Option[UUID],
    billPaymentId: Option[UUID],
    createdAt: Instant
)

final case class TransactionLinkRow(
    id: UUID,
    tenantId: UUID,
    linkKind: String,
    primaryTxId: UUID,
    counterpartyTxId: Option[UUID],
    expenseId: Option[UUID],
    amountMinor: Long,
    currency: String,
    counterpartyMinor: Option[Long],
    counterpartyCurrency: Option[String],
    impliedFxRate: Option[Double],
    observedFxRate: Option[Double],
    fxProvider: Option[String],
    notes: Option[String],
    createdBy: Option[UUID],
    createdAt: Instant
)

final case class AllocationTargetIn(
    targetType: String,
    targetId: UUID,
    allocatedMinor: Long
)

final case class TargetAllocationStatus(
    targetType: String,
    targetId: UUID,
    totalMinor: Long,
    reconciledMinor: Long,
    remainingMinor: Long,
    reconciliationState: String
)

final case class MultiMatchResult(
    matchId: UUID,
    matchKind: String,
    txnState: String,
    txnAllocatedMinor: Long,
    txnRemainingMinor: Long,
    targets: List[TargetAllocationStatus]
)

final case class BillCandidate(
    billId: UUID,
    payee: String,
    amountMinor: Long,
    currency: String,
    nextDue: Option[LocalDate],
    score: Int,
    explanation: String
)

final case class TransferCandidate(
    counterpartyTxId: UUID,
    counterpartyAccountId: UUID,
    counterpartyAccountName: String,
    bookedOn: Option[LocalDate],
    amountMinor: Long,
    currency: String,
    direction: String,
    impliedFxRate: Option[Double],
    score: Int,
    explanation: String
)

final case class RefundCandidate(
    targetType: String,
    targetId: UUID,
    label: String,
    originalAmountMinor: Long,
    currency: String,
    incurredOn: Option[LocalDate],
    score: Int,
    explanation: String
)

final case class CashflowRollup(
    currency: String,
    grossInflowMinor: Long,
    grossOutflowMinor: Long,
    internalTransferInMinor: Long,
    internalTransferOutMinor: Long,
    refundOffsetMinor: Long,
    netIncomeMinor: Long,
    netSpendMinor: Long
)

/** F14 / Issue #19 — transfer detection, split conservation validation, partial/many-to-one allocation state, and
  * explainable candidate scoring (pure).
  */
object ReconciliationService {
  def isTransferPair(aMinor: Long, bMinor: Long): Boolean = aMinor != 0L && aMinor == -bMinor

  val suggestThreshold = 50

  val ValidAllocationTargetTypes: Set[String] = Set("receipt", "expense", "bill_payment", "bill")

  def merchantMatch(a: Option[String], b: Option[String]): Boolean =
    (a, b) match {
      case (Some(x), Some(y)) =>
        val (lx, ly) = (x.trim.toLowerCase, y.trim.toLowerCase)
        lx.nonEmpty && ly.nonEmpty && (lx == ly || lx.contains(ly) || ly.contains(lx))
      case _ => false
    }

  /** Score a receipt as a match for a transaction → (0–100, reasons). Amount is the strongest signal (exact = +60,
    * within 2% = +35), then merchant (+30), then currency (+10).
    */
  def scoreMatch(
      txAmountMinor: Long,
      txMerchant: Option[String],
      txCurrency: String,
      rTotalMinor: Long,
      rMerchant: Option[String],
      rCurrency: String
  ): (Int, List[String]) = {
    val tx = math.abs(txAmountMinor)
    val r = math.abs(rTotalMinor)
    var score = 0
    val reasons = scala.collection.mutable.ListBuffer.empty[String]
    if (tx == r && tx != 0) { score += 60; reasons += "amount matches exactly" }
    else if (r != 0 && math.abs(tx - r).toDouble / r <= 0.02) { score += 35; reasons += "amount within 2%" }
    if (merchantMatch(txMerchant, rMerchant)) { score += 30; reasons += "merchant matches" }
    if (txCurrency.equalsIgnoreCase(rCurrency)) { score += 10; reasons += "same currency" }
    (math.min(score, 100), reasons.toList)
  }

  /** Enforce split conservation invariant: `sum(splits.amount_minor) == abs(tx.amount_minor)` with >= 2 positive lines
    * (also accepts all-negative lines on a debit transaction and normalizes to positive magnitudes).
    */
  def validateSplits(
      txAmountMinor: Long,
      txDirection: String,
      lines: List[SplitLineIn]
  ): Either[String, List[SplitLineIn]] = {
    val targetTotal = math.abs(txAmountMinor)
    if (targetTotal <= 0L) Left("Cannot split a zero-amount transaction")
    else if (lines.size < 2) Left("At least 2 split lines are required; use recombine to restore a single allocation")
    else {
      val normalized =
        if (txDirection.equalsIgnoreCase("debit") && lines.forall(_.amountMinor < 0L))
          lines.map(l => l.copy(amountMinor = math.abs(l.amountMinor)))
        else lines
      if (normalized.exists(_.amountMinor <= 0L))
        Left("Every split line amountMinor must be positive (and sign-consistent)")
      else {
        val sum = normalized.map(_.amountMinor).sum
        if (sum != targetTotal)
          Left(s"Split conservation violated: split sum ($sum) must equal transaction amount ($targetTotal)")
        else Right(normalized)
      }
    }
  }

  def allocationState(reconciledMinor: Long, totalMinor: Long): String = {
    val absTotal = math.abs(totalMinor)
    if (reconciledMinor <= 0L || absTotal <= 0L) "unreconciled"
    else if (reconciledMinor < absTotal) "partially_reconciled"
    else "reconciled"
  }

  def txnAllocationState(allocatedMinor: Long, txAmountMinor: Long): String = {
    val absTotal = math.abs(txAmountMinor)
    if (allocatedMinor <= 0L || absTotal <= 0L) "unmatched"
    else if (allocatedMinor < absTotal) "partially_reconciled"
    else "reconciled"
  }

  def scoreBillCandidate(
      txAmountMinor: Long,
      txDirection: String,
      txBookedOn: Option[LocalDate],
      txLabel: Option[String],
      txCurrency: String,
      billId: UUID,
      payee: String,
      billAmountMinor: Long,
      billCurrency: String,
      nextDue: Option[LocalDate]
  ): Option[BillCandidate] = {
    if (!txDirection.equalsIgnoreCase("debit") || !txCurrency.equalsIgnoreCase(billCurrency)) None
    else {
      val txAbs = math.abs(txAmountMinor)
      val billAbs = math.abs(billAmountMinor)
      val exactAmt = txAbs == billAbs && txAbs > 0L
      val nearAmt = billAbs > 0L && !exactAmt && math.abs(txAbs - billAbs).toDouble / billAbs <= 0.10
      val daysDiffOpt = (txBookedOn, nextDue).mapN((a, b) => math.abs(ChronoUnit.DAYS.between(a, b)))
      val withinWindow = daysDiffOpt.exists(_ <= 5L)
      val nameHit = merchantMatch(txLabel, Some(payee))

      var score = 0
      val parts = scala.collection.mutable.ListBuffer.empty[String]
      if (exactAmt) { score += 55; parts += "Exact amount" }
      else if (nearAmt) { score += 25; parts += "Amount within 10%" }
      if (withinWindow) {
        val d = daysDiffOpt.getOrElse(0L)
        score += 25
        parts += (if (d == 0L) "same-day due match" else s"±${d}d date match")
      }
      if (nameHit) { score += 20; parts += s"payee match" }

      if (score >= 55) {
        val explain = s"${parts.mkString(" + ")} to Bill '$payee'"
        Some(BillCandidate(billId, payee, billAmountMinor, billCurrency, nextDue, math.min(score, 100), explain))
      } else None
    }
  }

  def scoreTransferCandidate(
      tx: RichBankTx,
      sourceAccountName: String,
      cand: RichBankTx,
      candAccountName: String
  ): Option[TransferCandidate] = {
    if (tx.accountId == cand.accountId) None
    else if (tx.direction.equalsIgnoreCase(cand.direction)) None
    else {
      val daysDiff = (tx.bookedOn, cand.bookedOn).mapN((a, b) => math.abs(ChronoUnit.DAYS.between(a, b))).getOrElse(0L)
      if (daysDiff > 4L) None
      else if (tx.currency.equalsIgnoreCase(cand.currency)) {
        if (tx.absAmountMinor == cand.absAmountMinor && tx.absAmountMinor > 0L) {
          val score = if (daysDiff == 0L) 96 else math.max(75, 92 - (daysDiff.toInt * 4))
          val dayStr = if (daysDiff == 0L) "same-day" else s"±${daysDiff}d"
          val explain =
            s"Opposite-sign $dayStr match across accounts ('$sourceAccountName' <-> '$candAccountName') -> Internal transfer"
          Some(
            TransferCandidate(
              counterpartyTxId = cand.id,
              counterpartyAccountId = cand.accountId,
              counterpartyAccountName = candAccountName,
              bookedOn = cand.bookedOn,
              amountMinor = cand.absAmountMinor,
              currency = cand.currency,
              direction = cand.direction,
              impliedFxRate = Some(1.0),
              score = score,
              explanation = explain
            )
          )
        } else None
      } else if (tx.absAmountMinor > 0L && cand.absAmountMinor > 0L && daysDiff <= 2L) {
        val descTransferHint =
          List(tx.description, tx.merchant, cand.description, cand.merchant).flatten
            .exists(s => {
              val l = s.toLowerCase
              l.contains("transfer") || l.contains("fx") || l.contains("exchange") ||
              l.contains(sourceAccountName.toLowerCase) || l.contains(candAccountName.toLowerCase)
            })
        if (descTransferHint || daysDiff == 0L) {
          val implied = cand.absAmountMinor.toDouble / tx.absAmountMinor.toDouble
          val dayStr = if (daysDiff == 0L) "same-day" else s"±${daysDiff}d"
          val score = if (descTransferHint) 85 else 68
          val explain =
            f"Opposite-sign $dayStr cross-currency pair (${tx.currency} -> ${cand.currency}, implied FX $implied%.4f) across '$sourceAccountName' <-> '$candAccountName' -> Internal transfer"
          Some(
            TransferCandidate(
              counterpartyTxId = cand.id,
              counterpartyAccountId = cand.accountId,
              counterpartyAccountName = candAccountName,
              bookedOn = cand.bookedOn,
              amountMinor = cand.absAmountMinor,
              currency = cand.currency,
              direction = cand.direction,
              impliedFxRate = Some(implied),
              score = score,
              explanation = explain
            )
          )
        } else None
      } else None
    }
  }

  def scoreRefundCandidate(
      tx: RichBankTx,
      targetType: String,
      targetId: UUID,
      targetLabel: Option[String],
      targetAmountMinor: Long,
      targetCurrency: String,
      targetDate: Option[LocalDate]
  ): Option[RefundCandidate] = {
    if (!tx.direction.equalsIgnoreCase("credit") || !tx.currency.equalsIgnoreCase(targetCurrency)) None
    else {
      val refundAbs = tx.absAmountMinor
      val origAbs = math.abs(targetAmountMinor)
      val dateOrderOk = (tx.bookedOn, targetDate) match {
        case (Some(refD), Some(origD)) => !refD.isBefore(origD) && ChronoUnit.DAYS.between(origD, refD) <= 90L
        case _ => true
      }
      if (refundAbs <= 0L || origAbs <= 0L || refundAbs > origAbs || !dateOrderOk) None
      else {
        val exactAmt = refundAbs == origAbs
        val mHit = merchantMatch(tx.merchant.orElse(tx.description), targetLabel)
        if (!exactAmt && !mHit) None
        else {
          val score = (if (exactAmt) 55 else 30) + (if (mHit) 40 else 15)
          if (score >= 55) {
            val lbl = targetLabel.filter(_.trim.nonEmpty).getOrElse(targetType)
            val amtPhrase = if (exactAmt) "exact full reversal" else "partial refund"
            val explain = s"Inflow matches prior $targetType '$lbl' ($amtPhrase) -> Refund / reversal"
            Some(
              RefundCandidate(
                targetType = targetType,
                targetId = targetId,
                label = lbl,
                originalAmountMinor = origAbs,
                currency = targetCurrency,
                incurredOn = targetDate,
                score = math.min(score, 98),
                explanation = explain
              )
            )
          } else None
        }
      }
    }
  }
}

object ReconciliationRepo {

  private val richTxCols =
    fr"""id, account_id, provider_tx_id, booked_on, amount_minor, currency, direction,
         description, merchant, reconciliation_state, classification, category_id, category_label, allocated_minor"""

  private val splitCols =
    fr"""id, tenant_id, bank_transaction_id, line_number, amount_minor, currency,
         category_id, category_label, property_id, description, expense_id, bill_payment_id, created_at"""

  private val linkCols =
    fr"""id, tenant_id, link_kind, primary_tx_id, counterparty_tx_id, expense_id,
         amount_minor, currency, counterparty_minor, counterparty_currency,
         implied_fx_rate, observed_fx_rate, fx_provider, notes, created_by, created_at"""

  /** Match a bank transaction to a receipt within `tenantId`; marks the transaction reconciled. */
  def matchTxnToReceipt(
      txnId: UUID,
      receiptId: UUID,
      amountMinor: Long,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] = {
    val absAmt = math.abs(amountMinor)
    for {
      m <-
        sql"""insert into reconciliation_matches (tenant_id, state, match_kind, allocated_minor, remaining_minor)
              values ($tenantId, 'matched', 'standard', $absAmt, 0)
              returning id""".query[UUID].unique
      _ <-
        sql"""insert into match_members (tenant_id, match_id, member_type, member_id, amount_minor)
              values ($tenantId, $m, 'transaction', $txnId, $amountMinor)""".update.run
      _ <-
        sql"""insert into match_members (tenant_id, match_id, member_type, member_id, amount_minor)
              values ($tenantId, $m, 'receipt', $receiptId, $amountMinor)""".update.run
      _ <-
        sql"""update bank_transactions
              set reconciliation_state = 'matched',
                  allocated_minor = abs(amount_minor),
                  updated_at = now()
              where id = $txnId and tenant_id = $tenantId""".update.run
      _ <-
        sql"""update receipts
              set reconciliation_state = 'reconciled',
                  reconciled_minor = coalesce(total_minor, $absAmt)
              where id = $receiptId and tenant_id = $tenantId""".update.run
    } yield m
  }

  def members(matchId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[(String, UUID)]] =
    sql"select member_type, member_id from match_members where match_id = $matchId and tenant_id = $tenantId"
      .query[(String, UUID)]
      .to[List]

  /** Receipts in `tenantId` not yet fully reconciled — the candidate pool for auto-suggestions. */
  def unmatchedReceipts(tenantId: UUID): ConnectionIO[List[(UUID, Option[String], Option[Long], Option[String])]] =
    sql"""select r.id, r.merchant, r.total_minor, r.currency from receipts r
          where r.tenant_id = $tenantId
            and r.reconciliation_state <> 'reconciled'
            and not exists (
              select 1 from match_members m
              where m.tenant_id = $tenantId and m.member_type = 'receipt' and m.member_id = r.id
                and r.reconciliation_state = 'reconciled'
            )
          order by r.created_at desc"""
      .query[(UUID, Option[String], Option[Long], Option[String])]
      .to[List]

  def unmatchedReceipts: ConnectionIO[List[(UUID, Option[String], Option[Long], Option[String])]] =
    unmatchedReceipts(Tenant.DefaultId)

  def findRichTx(txId: UUID, tenantId: UUID): ConnectionIO[Option[RichBankTx]] =
    (fr"select" ++ richTxCols ++ fr"from bank_transactions where id = $txId and tenant_id = $tenantId")
      .query[RichBankTx]
      .option

  def listAccountRich(accountId: UUID, tenantId: UUID): ConnectionIO[List[RichBankTx]] =
    (fr"select" ++ richTxCols ++ fr"from bank_transactions where account_id = $accountId and tenant_id = $tenantId order by booked_on desc, created_at desc")
      .query[RichBankTx]
      .to[List]

  def listOpenAccountRich(accountId: UUID, tenantId: UUID): ConnectionIO[List[RichBankTx]] =
    (fr"select" ++ richTxCols ++ fr"""from bank_transactions
          where account_id = $accountId
            and tenant_id = $tenantId
            and reconciliation_state in ('unmatched', 'partially_reconciled')
          order by booked_on desc, created_at desc""")
      .query[RichBankTx]
      .to[List]

  def listSplits(txId: UUID, tenantId: UUID): ConnectionIO[List[TransactionSplitRow]] =
    (fr"select" ++ splitCols ++ fr"from transaction_splits where bank_transaction_id = $txId and tenant_id = $tenantId order by line_number asc")
      .query[TransactionSplitRow]
      .to[List]

  def listSplitsForAccount(accountId: UUID, tenantId: UUID): ConnectionIO[List[TransactionSplitRow]] =
    (fr"""select s.id, s.tenant_id, s.bank_transaction_id, s.line_number, s.amount_minor, s.currency,
                 s.category_id, s.category_label, s.property_id, s.description, s.expense_id, s.bill_payment_id, s.created_at
          from transaction_splits s
          join bank_transactions bt on bt.id = s.bank_transaction_id and bt.tenant_id = s.tenant_id
          where bt.account_id = $accountId and s.tenant_id = $tenantId
          order by s.bank_transaction_id, s.line_number asc""")
      .query[TransactionSplitRow]
      .to[List]

  def listLinksForAccount(accountId: UUID, tenantId: UUID): ConnectionIO[List[TransactionLinkRow]] =
    (fr"""select l.id, l.tenant_id, l.link_kind, l.primary_tx_id, l.counterparty_tx_id, l.expense_id,
                 l.amount_minor, l.currency, l.counterparty_minor, l.counterparty_currency,
                 l.implied_fx_rate, l.observed_fx_rate, l.fx_provider, l.notes, l.created_by, l.created_at
          from transaction_links l
          where l.tenant_id = $tenantId
            and (
              exists (select 1 from bank_transactions b1 where b1.id = l.primary_tx_id and b1.account_id = $accountId and b1.tenant_id = $tenantId)
              or exists (select 1 from bank_transactions b2 where b2.id = l.counterparty_tx_id and b2.account_id = $accountId and b2.tenant_id = $tenantId)
            )
          order by l.created_at desc""")
      .query[TransactionLinkRow]
      .to[List]

  private def verifyOptionalTenantFk(table: String, idOpt: Option[UUID], tenantId: UUID): ConnectionIO[Boolean] =
    idOpt match {
      case None => true.pure[ConnectionIO]
      case Some(id) =>
        (fr"select exists(select 1 from" ++ Fragment.const(table) ++ fr"where id = $id and tenant_id = $tenantId)")
          .query[Boolean]
          .unique
    }

  /** Split a bank transaction across `>= 2` allocation lines with strict conservation (`sum == abs(tx.amount_minor)`).
    */
  def splitTransaction(
      tenantId: UUID,
      txId: UUID,
      linesIn: List[SplitLineIn]
  ): ConnectionIO[Either[ReconciliationError, List[TransactionSplitRow]]] =
    findRichTx(txId, tenantId).flatMap {
      case None =>
        (ReconciliationError.NotFound("Transaction not found"): ReconciliationError)
          .asLeft[List[TransactionSplitRow]]
          .pure[ConnectionIO]
      case Some(tx) =>
        if (tx.classification == "internal_transfer" || tx.classification == "refund_reversal")
          (ReconciliationError.Conflict(
            "invalid_state",
            s"Cannot split a transaction already classified as ${tx.classification}"
          ): ReconciliationError).asLeft[List[TransactionSplitRow]].pure[ConnectionIO]
        else if (tx.reconciliationState != "unmatched" && tx.classification != "split")
          (ReconciliationError.Conflict(
            "already_reconciled",
            "Cannot split an already-matched transaction; unmatch first"
          ): ReconciliationError).asLeft[List[TransactionSplitRow]].pure[ConnectionIO]
        else
          ReconciliationService.validateSplits(tx.amountMinor, tx.direction, linesIn) match {
            case Left(errMsg) =>
              (ReconciliationError.BadRequest(errMsg): ReconciliationError)
                .asLeft[List[TransactionSplitRow]]
                .pure[ConnectionIO]
            case Right(validLines) =>
              for {
                fksOk <- validLines.traverse { l =>
                  (
                    verifyOptionalTenantFk("categories", l.categoryId, tenantId),
                    verifyOptionalTenantFk("properties", l.propertyId, tenantId),
                    verifyOptionalTenantFk("expenses", l.expenseId, tenantId),
                    verifyOptionalTenantFk("bill_payments", l.billPaymentId, tenantId)
                  ).mapN(_ && _ && _ && _)
                }
                res <-
                  if (!fksOk.forall(identity))
                    (ReconciliationError.NotFound(
                      "One or more split target references do not exist in this workspace"
                    ): ReconciliationError)
                      .asLeft[List[TransactionSplitRow]]
                      .pure[ConnectionIO]
                  else
                    for {
                      _ <-
                        sql"delete from transaction_splits where bank_transaction_id = $txId and tenant_id = $tenantId".update.run
                      inserted <- validLines.zipWithIndex.traverse { case (l, idx) =>
                        (fr"""insert into transaction_splits (
                                tenant_id, bank_transaction_id, line_number, amount_minor, currency,
                                category_id, category_label, property_id, description, expense_id, bill_payment_id
                              )
                              values (
                                $tenantId, $txId, ${idx + 1}, ${l.amountMinor}, ${tx.currency},
                                ${l.categoryId}, ${l.categoryLabel.map(_.trim).filter(_.nonEmpty)},
                                ${l.propertyId}, ${l.description.map(_.trim).filter(_.nonEmpty)},
                                ${l.expenseId}, ${l.billPaymentId}
                              )
                              returning""" ++ splitCols).query[TransactionSplitRow].unique
                      }
                      _ <-
                        sql"""update bank_transactions
                              set classification = 'split',
                                  reconciliation_state = 'reconciled',
                                  allocated_minor = ${tx.absAmountMinor},
                                  updated_at = now()
                              where id = $txId and tenant_id = $tenantId""".update.run
                    } yield inserted.asRight[ReconciliationError]
              } yield res
          }
    }

  /** Recombine a split bank transaction safely back to a single unsplit allocation. */
  def recombineTransaction(
      tenantId: UUID,
      txId: UUID
  ): ConnectionIO[Either[ReconciliationError, RichBankTx]] =
    findRichTx(txId, tenantId).flatMap {
      case None =>
        (ReconciliationError.NotFound("Transaction not found"): ReconciliationError)
          .asLeft[RichBankTx]
          .pure[ConnectionIO]
      case Some(tx) =>
        for {
          deleted <-
            sql"delete from transaction_splits where bank_transaction_id = $txId and tenant_id = $tenantId".update.run
          res <-
            if (deleted == 0 && tx.classification != "split")
              (ReconciliationError.Conflict(
                "not_split",
                "Transaction has no split lines to recombine"
              ): ReconciliationError)
                .asLeft[RichBankTx]
                .pure[ConnectionIO]
            else
              for {
                matchedAlloc <-
                  sql"""select coalesce(sum(abs(amount_minor)), 0)
                        from match_members
                        where tenant_id = $tenantId and member_type = 'transaction' and member_id = $txId"""
                    .query[Long]
                    .unique
                clampedAlloc = math.min(tx.absAmountMinor, matchedAlloc)
                nextState = ReconciliationService.txnAllocationState(clampedAlloc, tx.amountMinor)
                updated <-
                  (fr"""update bank_transactions
                        set classification = 'standard',
                            allocated_minor = $clampedAlloc,
                            reconciliation_state = $nextState,
                            updated_at = now()
                        where id = $txId and tenant_id = $tenantId
                        returning""" ++ richTxCols).query[RichBankTx].unique
              } yield updated.asRight[ReconciliationError]
        } yield res
    }

  /** Link a credit inflow `bank_transaction` to an earlier debit outflow `bank_transaction` and/or `expense`,
    * offsetting spend rather than inflating income.
    */
  def createRefundLink(
      tenantId: UUID,
      refundTxId: UUID,
      counterpartyTxId: Option[UUID],
      expenseId: Option[UUID],
      amountMinorOpt: Option[Long],
      notes: Option[String],
      actorId: UUID
  ): ConnectionIO[Either[ReconciliationError, TransactionLinkRow]] =
    if (counterpartyTxId.isEmpty && expenseId.isEmpty)
      (ReconciliationError.BadRequest(
        "Either counterpartyTxId or expenseId must be provided for a refund link"
      ): ReconciliationError)
        .asLeft[TransactionLinkRow]
        .pure[ConnectionIO]
    else if (counterpartyTxId.contains(refundTxId))
      (ReconciliationError.BadRequest("A transaction cannot be linked as a refund of itself"): ReconciliationError)
        .asLeft[TransactionLinkRow]
        .pure[ConnectionIO]
    else
      for {
        refundOpt <- findRichTx(refundTxId, tenantId)
        cpOpt <- counterpartyTxId.flatTraverse(cid => findRichTx(cid, tenantId))
        expOpt <- expenseId.flatTraverse { eid =>
          sql"select id, amount_minor, currency from expenses where id = $eid and tenant_id = $tenantId and deleted_at is null"
            .query[(UUID, Long, String)]
            .option
        }
        alreadyLinked <-
          sql"""select exists(
                  select 1 from transaction_links
                  where tenant_id = $tenantId and link_kind = 'refund_reversal' and primary_tx_id = $refundTxId
                )""".query[Boolean].unique
        res <- refundOpt match {
          case None =>
            (ReconciliationError.NotFound("Refund transaction not found"): ReconciliationError)
              .asLeft[TransactionLinkRow]
              .pure[ConnectionIO]
          case Some(_) if counterpartyTxId.isDefined && cpOpt.isEmpty =>
            (ReconciliationError.NotFound("Counterparty outflow transaction not found"): ReconciliationError)
              .asLeft[TransactionLinkRow]
              .pure[ConnectionIO]
          case Some(_) if expenseId.isDefined && expOpt.isEmpty =>
            (ReconciliationError.NotFound("Target expense not found"): ReconciliationError)
              .asLeft[TransactionLinkRow]
              .pure[ConnectionIO]
          case Some(_) if alreadyLinked =>
            (ReconciliationError.Conflict(
              "already_linked",
              "Refund transaction is already linked"
            ): ReconciliationError)
              .asLeft[TransactionLinkRow]
              .pure[ConnectionIO]
          case Some(refTx) if !refTx.direction.equalsIgnoreCase("credit") =>
            (ReconciliationError.BadRequest(
              "Refund primary transaction must be an inflow (credit)"
            ): ReconciliationError)
              .asLeft[TransactionLinkRow]
              .pure[ConnectionIO]
          case Some(_) if cpOpt.exists(!_.direction.equalsIgnoreCase("debit")) =>
            (ReconciliationError.BadRequest(
              "Refund counterparty transaction must be a prior outflow (debit)"
            ): ReconciliationError)
              .asLeft[TransactionLinkRow]
              .pure[ConnectionIO]
          case Some(refTx) =>
            val allocAmt = amountMinorOpt.getOrElse(refTx.absAmountMinor)
            val ccyMatchesCp = cpOpt.forall(_.currency.equalsIgnoreCase(refTx.currency))
            val ccyMatchesExp = expOpt.forall(_._3.equalsIgnoreCase(refTx.currency))
            val capOkCp = cpOpt.forall(cp => allocAmt <= cp.absAmountMinor)
            val capOkExp = expOpt.forall(ex => allocAmt <= math.abs(ex._2))
            if (allocAmt <= 0L || allocAmt > refTx.absAmountMinor)
              (ReconciliationError.BadRequest(
                "Refund allocation must be positive and not exceed inflow amount"
              ): ReconciliationError)
                .asLeft[TransactionLinkRow]
                .pure[ConnectionIO]
            else if (!ccyMatchesCp || !ccyMatchesExp)
              (ReconciliationError.BadRequest(
                "Refund currency must match the original outflow/expense currency"
              ): ReconciliationError)
                .asLeft[TransactionLinkRow]
                .pure[ConnectionIO]
            else if (!capOkCp || !capOkExp)
              (ReconciliationError.BadRequest(
                "Refund amount exceeds original outflow/expense amount"
              ): ReconciliationError)
                .asLeft[TransactionLinkRow]
                .pure[ConnectionIO]
            else
              for {
                link <- (fr"""insert into transaction_links (
                                tenant_id, link_kind, primary_tx_id, counterparty_tx_id, expense_id,
                                amount_minor, currency, counterparty_minor, counterparty_currency,
                                notes, created_by
                              )
                              values (
                                $tenantId, 'refund_reversal', $refundTxId, $counterpartyTxId, $expenseId,
                                $allocAmt, ${refTx.currency},
                                ${cpOpt.map(_.absAmountMinor).orElse(expOpt.map(e => math.abs(e._2)))},
                                ${cpOpt.map(_.currency).orElse(expOpt.map(_._3))},
                                ${notes.map(_.trim).filter(_.nonEmpty)}, $actorId
                              )
                              returning""" ++ linkCols).query[TransactionLinkRow].unique
                remaining = math.max(0L, refTx.absAmountMinor - allocAmt)
                matchId <-
                  sql"""insert into reconciliation_matches (
                          tenant_id, state, match_kind, allocated_minor, remaining_minor, counterparty_tx_id, notes
                        )
                        values (
                          $tenantId, 'refund', 'refund_reversal', $allocAmt, $remaining, $counterpartyTxId,
                          ${notes.map(_.trim).filter(_.nonEmpty)}
                        )
                        returning id""".query[UUID].unique
                _ <-
                  sql"""insert into match_members (tenant_id, match_id, member_type, member_id, amount_minor)
                        values ($tenantId, $matchId, 'transaction', $refundTxId, $allocAmt)""".update.run
                _ <- counterpartyTxId.traverse_ { cpId =>
                  sql"""insert into match_members (tenant_id, match_id, member_type, member_id, amount_minor)
                        values ($tenantId, $matchId, 'transaction', $cpId, ${-allocAmt})""".update.run.void
                }
                _ <- expenseId.traverse_ { eid =>
                  sql"""insert into match_members (tenant_id, match_id, member_type, member_id, amount_minor)
                        values ($tenantId, $matchId, 'expense', $eid, $allocAmt)""".update.run.void
                }
                nextState = if (remaining == 0L) "reconciled" else "partially_reconciled"
                _ <-
                  sql"""update bank_transactions
                        set classification = 'refund_reversal',
                            allocated_minor = $allocAmt,
                            reconciliation_state = $nextState,
                            updated_at = now()
                        where id = $refundTxId and tenant_id = $tenantId""".update.run
              } yield link.asRight[ReconciliationError]
        }
      } yield res

  private def currencyDecimals(code: String): ConnectionIO[Int] =
    sql"select decimals from currencies where upper(code) = upper($code)".query[Int].option.map(_.getOrElse(2))

  /** Link an outflow on Account A with a matching inflow on Account B (including cross-currency transfers with implied
    * + observed FX metadata), marking both `classification = 'internal_transfer'` for zero double-counting.
    */
  def createTransferLink(
      tenantId: UUID,
      txAId: UUID,
      txBId: UUID,
      notes: Option[String],
      actorId: UUID
  ): ConnectionIO[Either[ReconciliationError, TransactionLinkRow]] =
    if (txAId == txBId)
      (ReconciliationError.BadRequest(
        "Transfer endpoints must reference two distinct transactions"
      ): ReconciliationError)
        .asLeft[TransactionLinkRow]
        .pure[ConnectionIO]
    else
      for {
        aOpt <- findRichTx(txAId, tenantId)
        bOpt <- findRichTx(txBId, tenantId)
        res <- (aOpt, bOpt) match {
          case (None, _) | (_, None) =>
            (ReconciliationError.NotFound("One or both transactions were not found"): ReconciliationError)
              .asLeft[TransactionLinkRow]
              .pure[ConnectionIO]
          case (Some(a), Some(b)) if a.accountId == b.accountId =>
            (ReconciliationError.BadRequest("Internal transfer requires two different accounts"): ReconciliationError)
              .asLeft[TransactionLinkRow]
              .pure[ConnectionIO]
          case (Some(a), Some(b)) if a.direction.equalsIgnoreCase(b.direction) =>
            (ReconciliationError.BadRequest(
              "Internal transfer requires one debit outflow and one credit inflow"
            ): ReconciliationError)
              .asLeft[TransactionLinkRow]
              .pure[ConnectionIO]
          case (Some(a), Some(b)) =>
            val (outflow, inflow) = if (a.direction.equalsIgnoreCase("debit")) (a, b) else (b, a)
            val sameCcy = outflow.currency.equalsIgnoreCase(inflow.currency)
            if (sameCcy && outflow.absAmountMinor != inflow.absAmountMinor)
              (ReconciliationError.BadRequest(
                s"Same-currency transfer amounts must match (${outflow.absAmountMinor} vs ${inflow.absAmountMinor})"
              ): ReconciliationError).asLeft[TransactionLinkRow].pure[ConnectionIO]
            else
              for {
                already <-
                  sql"""select exists(
                          select 1 from transaction_links
                          where tenant_id = $tenantId
                            and link_kind = 'internal_transfer'
                            and (
                              primary_tx_id in (${outflow.id}, ${inflow.id})
                              or counterparty_tx_id in (${outflow.id}, ${inflow.id})
                            )
                        )""".query[Boolean].unique
                linkEither <-
                  if (already)
                    (ReconciliationError.Conflict(
                      "already_linked",
                      "One of the transactions is already part of an internal transfer link"
                    ): ReconciliationError).asLeft[TransactionLinkRow].pure[ConnectionIO]
                  else
                    for {
                      decOut <- currencyDecimals(outflow.currency)
                      decIn <- currencyDecimals(inflow.currency)
                      outMajor = outflow.absAmountMinor.toDouble / math.pow(10.0, decOut.toDouble)
                      inMajor = inflow.absAmountMinor.toDouble / math.pow(10.0, decIn.toDouble)
                      impliedFx = if (sameCcy) Some(1.0) else if (outMajor > 0.0) Some(inMajor / outMajor) else None
                      fxDate = outflow.bookedOn.orElse(inflow.bookedOn).getOrElse(LocalDate.now())
                      obsOpt <-
                        if (sameCcy) Option.empty[(Double, String)].pure[ConnectionIO]
                        else
                          FxRepo
                            .resolveCrossRateOn(Some(tenantId), outflow.currency, inflow.currency, fxDate)
                            .map(_.map(o => (o.rate, o.provider)))
                      observedFx = if (sameCcy) Some(1.0) else obsOpt.map(_._1)
                      fxProvider = if (sameCcy) Some("identity") else obsOpt.map(_._2)
                      link <- (fr"""insert into transaction_links (
                                      tenant_id, link_kind, primary_tx_id, counterparty_tx_id,
                                      amount_minor, currency, counterparty_minor, counterparty_currency,
                                      implied_fx_rate, observed_fx_rate, fx_provider, notes, created_by
                                    )
                                    values (
                                      $tenantId, 'internal_transfer', ${outflow.id}, ${Some(inflow.id)},
                                      ${outflow.absAmountMinor}, ${outflow.currency},
                                      ${Some(inflow.absAmountMinor)}, ${Some(inflow.currency)},
                                      $impliedFx, $observedFx, $fxProvider,
                                      ${notes.map(_.trim).filter(_.nonEmpty)}, $actorId
                                    )
                                    returning""" ++ linkCols).query[TransactionLinkRow].unique
                      matchId <-
                        sql"""insert into reconciliation_matches (
                                tenant_id, state, match_kind, allocated_minor, remaining_minor, counterparty_tx_id, notes
                              )
                              values (
                                $tenantId, 'transfer', 'internal_transfer', ${outflow.absAmountMinor}, 0,
                                ${inflow.id}, ${notes.map(_.trim).filter(_.nonEmpty)}
                              )
                              returning id""".query[UUID].unique
                      _ <-
                        sql"""insert into match_members (tenant_id, match_id, member_type, member_id, amount_minor)
                              values ($tenantId, $matchId, 'transaction', ${outflow.id}, ${-outflow.absAmountMinor})""".update.run
                      _ <-
                        sql"""insert into match_members (tenant_id, match_id, member_type, member_id, amount_minor)
                              values ($tenantId, $matchId, 'transaction', ${inflow.id}, ${inflow.absAmountMinor})""".update.run
                      _ <-
                        sql"""update bank_transactions
                              set classification = 'internal_transfer',
                                  allocated_minor = abs(amount_minor),
                                  reconciliation_state = 'reconciled',
                                  updated_at = now()
                              where id in (${outflow.id}, ${inflow.id}) and tenant_id = $tenantId""".update.run
                    } yield link.asRight[ReconciliationError]
              } yield linkEither
        }
      } yield res

  private final case class ResolvedTarget(
      targetType: String,
      targetId: UUID,
      totalMinor: Long,
      currency: String,
      priorReconciledMinor: Long,
      newAllocationMinor: Long
  )

  private def resolveTarget(
      tenantId: UUID,
      in: AllocationTargetIn
  ): ConnectionIO[Either[ReconciliationError, ResolvedTarget]] = {
    val tt = in.targetType.trim.toLowerCase
    if (!ReconciliationService.ValidAllocationTargetTypes.contains(tt))
      (ReconciliationError.BadRequest(
        s"Unsupported targetType '${in.targetType}'; must be receipt, expense, bill_payment, or bill"
      ): ReconciliationError).asLeft[ResolvedTarget].pure[ConnectionIO]
    else if (in.allocatedMinor <= 0L)
      (ReconciliationError.BadRequest("allocatedMinor must be positive"): ReconciliationError)
        .asLeft[ResolvedTarget]
        .pure[ConnectionIO]
    else {
      val qOpt: ConnectionIO[Option[(Long, String, Long)]] = tt match {
        case "receipt" =>
          sql"""select coalesce(total_minor, 0), coalesce(currency, 'GBP'), reconciled_minor
                from receipts where id = ${in.targetId} and tenant_id = $tenantId"""
            .query[(Long, String, Long)]
            .option
        case "expense" =>
          sql"""select amount_minor, currency, reconciled_minor
                from expenses where id = ${in.targetId} and tenant_id = $tenantId and deleted_at is null"""
            .query[(Long, String, Long)]
            .option
        case "bill_payment" =>
          sql"""select amount_minor, currency, reconciled_minor
                from bill_payments where id = ${in.targetId} and tenant_id = $tenantId"""
            .query[(Long, String, Long)]
            .option
        case "bill" =>
          for {
            bOpt <-
              sql"""select amount_minor, currency
                    from bills where id = ${in.targetId} and tenant_id = $tenantId and deleted_at is null"""
                .query[(Long, String)]
                .option
            prior <-
              sql"""select coalesce(sum(abs(amount_minor)), 0)
                    from match_members
                    where tenant_id = $tenantId and member_type = 'bill' and member_id = ${in.targetId}"""
                .query[Long]
                .unique
          } yield bOpt.map { case (amt, ccy) => (amt, ccy, prior) }
      }
      qOpt.map {
        case None =>
          Left(ReconciliationError.NotFound(s"Target $tt ${in.targetId} not found"))
        case Some((tot, ccy, prior)) =>
          Right(ResolvedTarget(tt, in.targetId, math.abs(tot), ccy, math.max(0L, prior), in.allocatedMinor))
      }
    }
  }

  private def persistTargetAllocation(
      tenantId: UUID,
      rt: ResolvedTarget
  ): ConnectionIO[TargetAllocationStatus] = {
    val newReconciled = rt.priorReconciledMinor + rt.newAllocationMinor
    val remaining = math.max(0L, rt.totalMinor - newReconciled)
    val state = ReconciliationService.allocationState(newReconciled, rt.totalMinor)
    val updateQ: ConnectionIO[Int] = rt.targetType match {
      case "receipt" =>
        sql"""update receipts
              set reconciled_minor = $newReconciled, reconciliation_state = $state
              where id = ${rt.targetId} and tenant_id = $tenantId""".update.run
      case "expense" =>
        sql"""update expenses
              set reconciled_minor = $newReconciled, reconciliation_state = $state
              where id = ${rt.targetId} and tenant_id = $tenantId""".update.run
      case "bill_payment" =>
        sql"""update bill_payments
              set reconciled_minor = $newReconciled, reconciliation_state = $state
              where id = ${rt.targetId} and tenant_id = $tenantId""".update.run
      case _ =>
        0.pure[ConnectionIO]
    }
    updateQ.as(
      TargetAllocationStatus(
        targetType = rt.targetType,
        targetId = rt.targetId,
        totalMinor = rt.totalMinor,
        reconciledMinor = newReconciled,
        remainingMinor = remaining,
        reconciliationState = state
      )
    )
  }

  /** Partial & many-to-one reconciliation allocation:
    *   - `many_to_one`: 1 bank transaction matched across `>= 2` bills/expenses/receipts/payments
    *   - `partial`: partial bank instalment against a target (or partial allocation of a bank transaction)
    *   - `standard`: full 1:1 exact match
    */
  def allocateMatch(
      tenantId: UUID,
      txId: UUID,
      targetsIn: List[AllocationTargetIn],
      notes: Option[String]
  ): ConnectionIO[Either[ReconciliationError, MultiMatchResult]] =
    if (targetsIn.isEmpty)
      (ReconciliationError.BadRequest("At least one allocation target is required"): ReconciliationError)
        .asLeft[MultiMatchResult]
        .pure[ConnectionIO]
    else if (targetsIn.map(t => (t.targetType.trim.toLowerCase, t.targetId)).distinct.size != targetsIn.size)
      (ReconciliationError.BadRequest(
        "Duplicate targets in the same allocation request are not allowed"
      ): ReconciliationError)
        .asLeft[MultiMatchResult]
        .pure[ConnectionIO]
    else
      findRichTx(txId, tenantId).flatMap {
        case None =>
          (ReconciliationError.NotFound("Transaction not found"): ReconciliationError)
            .asLeft[MultiMatchResult]
            .pure[ConnectionIO]
        case Some(tx) if tx.reconciliationState == "matched" || tx.reconciliationState == "reconciled" =>
          (ReconciliationError.Conflict(
            "already_reconciled",
            "Transaction is already fully reconciled"
          ): ReconciliationError).asLeft[MultiMatchResult].pure[ConnectionIO]
        case Some(tx) =>
          targetsIn.traverse(t => resolveTarget(tenantId, t)).flatMap { resolvedList =>
            resolvedList.sequence match {
              case Left(err) => err.asLeft[MultiMatchResult].pure[ConnectionIO]
              case Right(targets) =>
                val totalNewAlloc = targets.map(_.newAllocationMinor).sum
                val newTxAlloc = tx.allocatedMinor + totalNewAlloc
                val badCurrency = targets.find(!_.currency.equalsIgnoreCase(tx.currency))
                val overTarget =
                  targets.find(t => t.totalMinor > 0L && (t.priorReconciledMinor + t.newAllocationMinor) > t.totalMinor)

                if (badCurrency.isDefined)
                  (ReconciliationError.BadRequest(
                    s"Target currency (${badCurrency.get.currency}) does not match transaction currency (${tx.currency})"
                  ): ReconciliationError).asLeft[MultiMatchResult].pure[ConnectionIO]
                else if (newTxAlloc > tx.absAmountMinor)
                  (ReconciliationError.Conflict(
                    "over_allocated",
                    s"Allocation ($newTxAlloc) exceeds transaction amount (${tx.absAmountMinor})"
                  ): ReconciliationError).asLeft[MultiMatchResult].pure[ConnectionIO]
                else if (overTarget.isDefined) {
                  val ot = overTarget.get
                  (ReconciliationError.Conflict(
                    "over_allocated",
                    s"Allocation (${ot.priorReconciledMinor + ot.newAllocationMinor}) exceeds ${ot.targetType} total (${ot.totalMinor})"
                  ): ReconciliationError).asLeft[MultiMatchResult].pure[ConnectionIO]
                } else {
                  val txRemaining = math.max(0L, tx.absAmountMinor - newTxAlloc)
                  val txNextState = ReconciliationService.txnAllocationState(newTxAlloc, tx.amountMinor)
                  val anyPartialTarget = targets.exists(t =>
                    (t.priorReconciledMinor + t.newAllocationMinor) < t.totalMinor || t.priorReconciledMinor > 0L
                  )
                  val matchKind =
                    if (targets.size > 1) "many_to_one"
                    else if (txRemaining > 0L || anyPartialTarget) "partial"
                    else "standard"

                  for {
                    matchId <-
                      sql"""insert into reconciliation_matches (
                              tenant_id, state, match_kind, allocated_minor, remaining_minor, notes
                            )
                            values (
                              $tenantId, 'matched', $matchKind, $totalNewAlloc, $txRemaining,
                              ${notes.map(_.trim).filter(_.nonEmpty)}
                            )
                            returning id""".query[UUID].unique
                    _ <-
                      sql"""insert into match_members (tenant_id, match_id, member_type, member_id, amount_minor)
                            values ($tenantId, $matchId, 'transaction', $txId, $totalNewAlloc)""".update.run
                    _ <- targets.traverse_ { rt =>
                      sql"""insert into match_members (tenant_id, match_id, member_type, member_id, amount_minor)
                            values ($tenantId, $matchId, ${rt.targetType}, ${rt.targetId}, ${rt.newAllocationMinor})""".update.run.void
                    }
                    targetStatuses <- targets.traverse(rt => persistTargetAllocation(tenantId, rt))
                    _ <-
                      sql"""update bank_transactions
                            set allocated_minor = $newTxAlloc,
                                reconciliation_state = $txNextState,
                                updated_at = now()
                            where id = $txId and tenant_id = $tenantId""".update.run
                  } yield MultiMatchResult(
                    matchId = matchId,
                    matchKind = matchKind,
                    txnState = txNextState,
                    txnAllocatedMinor = newTxAlloc,
                    txnRemainingMinor = txRemaining,
                    targets = targetStatuses
                  ).asRight[ReconciliationError]
                }
            }
          }
      }

  def candidateBills(tenantId: UUID): ConnectionIO[List[(UUID, String, Long, String, Option[LocalDate])]] =
    sql"""select id, payee, amount_minor, currency, next_due
          from bills
          where tenant_id = $tenantId and deleted_at is null and status = 'active'"""
      .query[(UUID, String, Long, String, Option[LocalDate])]
      .to[List]

  def candidateCounterpartyTxns(
      excludeAccountId: UUID,
      tenantId: UUID
  ): ConnectionIO[List[(RichBankTx, String)]] =
    (fr"""select bt.id, bt.account_id, bt.provider_tx_id, bt.booked_on, bt.amount_minor, bt.currency, bt.direction,
                 bt.description, bt.merchant, bt.reconciliation_state, bt.classification, bt.category_id, bt.category_label, bt.allocated_minor,
                 fa.name
          from bank_transactions bt
          join financial_accounts fa on fa.id = bt.account_id and fa.tenant_id = bt.tenant_id
          where bt.tenant_id = $tenantId
            and bt.account_id <> $excludeAccountId
            and bt.classification = 'standard'
            and bt.reconciliation_state = 'unmatched'
          order by bt.booked_on desc nulls last
          limit 200""")
      .query[(RichBankTx, String)]
      .to[List]

  def candidatePriorOutflowsAndExpenses(
      tenantId: UUID
  ): ConnectionIO[(List[RichBankTx], List[(UUID, Option[String], Long, String, Option[LocalDate])])] =
    for {
      outflows <- (fr"select" ++ richTxCols ++ fr"""from bank_transactions
                    where tenant_id = $tenantId
                      and direction = 'debit'
                      and classification <> 'internal_transfer'
                    order by booked_on desc nulls last
                    limit 200""").query[RichBankTx].to[List]
      expenses <-
        sql"""select id, coalesce(payee, description), amount_minor, currency, coalesce(incurred_on, created_at::date)
              from expenses
              where tenant_id = $tenantId and deleted_at is null and status <> 'rejected'
              order by created_at desc
              limit 200"""
          .query[(UUID, Option[String], Long, String, Option[LocalDate])]
          .to[List]
    } yield (outflows, expenses)

  /** Zero-double-counting tenant cashflow rollup:
    *   - `internal_transfer` inflows and outflows are excluded from `netIncomeMinor` and `netSpendMinor`
    *   - `refund_reversal` inflows reduce `netSpendMinor` rather than inflating `netIncomeMinor`
    */
  def cashflowRollup(tenantId: UUID, accountId: Option[UUID] = None): ConnectionIO[List[CashflowRollup]] = {
    val acctFilter = accountId.fold(Fragment.empty)(aid => fr"and account_id = $aid")
    (fr"""select currency,
                 coalesce(sum(abs(amount_minor)) filter (where direction = 'credit'), 0) as gross_inflow,
                 coalesce(sum(abs(amount_minor)) filter (where direction = 'debit'), 0) as gross_outflow,
                 coalesce(sum(abs(amount_minor)) filter (where direction = 'credit' and classification = 'internal_transfer'), 0) as xfer_in,
                 coalesce(sum(abs(amount_minor)) filter (where direction = 'debit' and classification = 'internal_transfer'), 0) as xfer_out,
                 coalesce(sum(allocated_minor) filter (where direction = 'credit' and classification = 'refund_reversal'), 0) as refund_offset,
                 coalesce(sum(abs(amount_minor)) filter (where direction = 'credit' and classification not in ('internal_transfer', 'refund_reversal')), 0) as net_income,
                 coalesce(sum(abs(amount_minor)) filter (where direction = 'debit' and classification <> 'internal_transfer'), 0) as raw_spend
          from bank_transactions
          where tenant_id = $tenantId""" ++ acctFilter ++ fr"""
          group by currency
          order by currency""")
      .query[(String, Long, Long, Long, Long, Long, Long, Long)]
      .to[List]
      .map(_.map { case (ccy, grossIn, grossOut, xferIn, xferOut, refundOff, netInc, rawSpend) =>
        CashflowRollup(
          currency = ccy,
          grossInflowMinor = grossIn,
          grossOutflowMinor = grossOut,
          internalTransferInMinor = xferIn,
          internalTransferOutMinor = xferOut,
          refundOffsetMinor = refundOff,
          netIncomeMinor = netInc,
          netSpendMinor = math.max(0L, rawSpend - refundOff)
        )
      })
  }
}
