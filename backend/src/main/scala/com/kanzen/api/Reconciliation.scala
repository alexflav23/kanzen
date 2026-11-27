package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.bank.BankRepo
import com.kanzen.events.Events
import com.kanzen.finance._
import com.kanzen.receipt.{ReceiptRepo => ReceiptStore}
import doobie.ConnectionIO
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.time.LocalDate
import java.util.UUID

/** F14 / Issue #19 — reconciliation: 1:1 receipt match, transaction splits & safe recombination, explicit
  * refund/reversal links, cross-account internal transfers (with FX metadata & zero double-counting), partial &
  * many-to-one matches, and explainable tenant-scoped categorization learning. Strictly scoped to `p.tenantId`.
  */
object Reconciliation {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class MatchableTx(
      id: UUID,
      bookedOn: Option[LocalDate],
      amountMinor: Long,
      currency: String,
      description: Option[String],
      merchant: Option[String],
      direction: String = "debit",
      reconciliationState: String = "unmatched",
      classification: String = "standard",
      allocatedMinor: Long = 0L,
      remainingMinor: Long = 0L,
      categoryLabel: Option[String] = None
  )
  final case class MatchReq(txnId: UUID, receiptId: UUID)
  final case class MatchResult(matchId: UUID, state: String)
  final case class Candidate(
      receiptId: UUID,
      merchant: Option[String],
      totalMinor: Long,
      currency: String,
      score: Int,
      reasons: List[String]
  )
  final case class Suggestion(
      txn: MatchableTx,
      candidates: List[Candidate],
      categorySuggestion: Option[CategorySuggestion] = None,
      billCandidates: List[BillCandidate] = Nil,
      transferCandidates: List[TransferCandidate] = Nil,
      refundCandidates: List[RefundCandidate] = Nil
  )

  final case class SplitReq(lines: List[SplitLineIn])
  final case class SplitResp(
      txId: UUID,
      reconciliationState: String,
      classification: String,
      splits: List[TransactionSplitRow]
  )
  final case class RecombineResp(
      txId: UUID,
      reconciliationState: String,
      classification: String,
      allocatedMinor: Long,
      remainingMinor: Long
  )

  final case class RefundLinkReq(
      refundTxId: UUID,
      counterpartyTxId: Option[UUID] = None,
      expenseId: Option[UUID] = None,
      amountMinor: Option[Long] = None,
      notes: Option[String] = None
  )

  final case class TransferLinkReq(
      outflowTxId: UUID,
      inflowTxId: UUID,
      notes: Option[String] = None
  )

  final case class AllocateReq(
      txnId: UUID,
      targets: List[AllocationTargetIn],
      notes: Option[String] = None
  )

  final case class CategorizeReq(
      txnId: UUID,
      categoryLabel: String,
      categoryId: Option[UUID] = None,
      patternKind: Option[String] = None
  )

  final case class CategorizeResp(
      txnId: UUID,
      rule: CategoryRule,
      wasCorrection: Boolean,
      previousCategory: Option[String],
      explanation: String
  )

  final case class RichTxView(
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
      allocatedMinor: Long,
      remainingMinor: Long
  )

  final case class AccountReconciliationOverview(
      accountId: UUID,
      transactions: List[RichTxView],
      splits: List[TransactionSplitRow],
      links: List[TransactionLinkRow],
      rules: List[CategoryRule],
      rollup: List[CashflowRollup]
  )

  private def toMatchable(t: RichBankTx): MatchableTx =
    MatchableTx(
      id = t.id,
      bookedOn = t.bookedOn,
      amountMinor = t.amountMinor,
      currency = t.currency,
      description = t.description,
      merchant = t.merchant,
      direction = t.direction,
      reconciliationState = t.reconciliationState,
      classification = t.classification,
      allocatedMinor = t.allocatedMinor,
      remainingMinor = t.remainingMinor,
      categoryLabel = t.categoryLabel
    )

  private def toRichView(t: RichBankTx): RichTxView =
    RichTxView(
      id = t.id,
      accountId = t.accountId,
      providerTxId = t.providerTxId,
      bookedOn = t.bookedOn,
      amountMinor = t.amountMinor,
      currency = t.currency,
      direction = t.direction,
      description = t.description,
      merchant = t.merchant,
      reconciliationState = t.reconciliationState,
      classification = t.classification,
      categoryId = t.categoryId,
      categoryLabel = t.categoryLabel,
      allocatedMinor = t.allocatedMinor,
      remainingMinor = t.remainingMinor
    )

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to finance"))
  private val notFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such account, transaction or receipt."))
  private val alreadyMatched: (StatusCode, ApiError) =
    (
      StatusCode.Conflict,
      ApiError(409, "already_reconciled", "Transaction is already reconciled (single-spend guarantee).")
    )
  private def mapDomainErr(e: ReconciliationError): (StatusCode, ApiError) = e match {
    case ReconciliationError.NotFound(msg) => (StatusCode.NotFound, ApiError(404, "not_found", msg))
    case ReconciliationError.BadRequest(msg) => (StatusCode.BadRequest, ApiError(400, "bad_request", msg))
    case ReconciliationError.Conflict(code, msg) => (StatusCode.Conflict, ApiError(409, code, msg))
  }

  private val viewA = Actions.byKey("bank_account:view")
  private val reconcileA = Actions.byKey("bank_account:reconcile")

  def unmatched(xa: Transactor[IO], p: Principal, accountId: UUID): IO[Out[List[MatchableTx]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(viewA)) (Left(forbidden): Out[List[MatchableTx]]).pure[ConnectionIO]
      else
        BankRepo.accountExists(accountId, p.tenantId).flatMap {
          case false => (Left(notFound): Out[List[MatchableTx]]).pure[ConnectionIO]
          case true =>
            ReconciliationRepo
              .listOpenAccountRich(accountId, p.tenantId)
              .map(ts => Right(ts.map(toMatchable)): Out[List[MatchableTx]])
        }
    }
    tx.transact(xa)
  }

  def suggestions(xa: Transactor[IO], p: Principal, accountId: UUID): IO[Out[List[Suggestion]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(viewA)) (Left(forbidden): Out[List[Suggestion]]).pure[ConnectionIO]
      else
        BankRepo.getAccount(accountId, p.tenantId).flatMap {
          case None => (Left(notFound): Out[List[Suggestion]]).pure[ConnectionIO]
          case Some(acct) =>
            for {
              txns <- ReconciliationRepo.listOpenAccountRich(accountId, p.tenantId)
              receipts <- ReconciliationRepo.unmatchedReceipts(p.tenantId)
              rules <- CategorizationLearner.listRules(p.tenantId)
              hints <- ReceiptStore.listMerchantHints(p.tenantId)
              bills <- ReconciliationRepo.candidateBills(p.tenantId)
              counterparties <- ReconciliationRepo.candidateCounterpartyTxns(accountId, p.tenantId)
              priorPair <- ReconciliationRepo.candidatePriorOutflowsAndExpenses(p.tenantId)
            } yield {
              val (priorOutflows, priorExpenses) = priorPair
              val sugs = txns.map { t =>
                val probeAmount = if (t.remainingMinor > 0L) t.remainingMinor else t.amountMinor
                val cands = receipts
                  .flatMap { case (rid, rMerchant, rTotal, rCurrency) =>
                    val (score, reasons) = ReconciliationService.scoreMatch(
                      probeAmount,
                      t.merchant.orElse(t.description),
                      t.currency,
                      rTotal.getOrElse(0L),
                      rMerchant,
                      rCurrency.getOrElse("")
                    )
                    if (score >= ReconciliationService.suggestThreshold)
                      Some(
                        Candidate(rid, rMerchant, rTotal.getOrElse(0L), rCurrency.getOrElse(t.currency), score, reasons)
                      )
                    else None
                  }
                  .sortBy(-_.score)
                  .take(3)

                val catSug = CategorizationLearner.suggestFromTenantRules(
                  t.merchant,
                  t.description,
                  rules,
                  hints
                )

                val billCands = bills
                  .flatMap { case (bid, payee, bAmt, bCcy, bDue) =>
                    ReconciliationService.scoreBillCandidate(
                      probeAmount,
                      t.direction,
                      t.bookedOn,
                      t.merchant.orElse(t.description),
                      t.currency,
                      bid,
                      payee,
                      bAmt,
                      bCcy,
                      bDue
                    )
                  }
                  .sortBy(-_.score)
                  .take(3)

                val transferCands = counterparties
                  .flatMap { case (cpTx, cpAcctName) =>
                    ReconciliationService.scoreTransferCandidate(t, acct.name, cpTx, cpAcctName)
                  }
                  .sortBy(-_.score)
                  .take(2)

                val refundTxCands = priorOutflows.flatMap { outTx =>
                  if (outTx.id == t.id) None
                  else
                    ReconciliationService.scoreRefundCandidate(
                      t,
                      "transaction",
                      outTx.id,
                      outTx.merchant.orElse(outTx.description),
                      outTx.absAmountMinor,
                      outTx.currency,
                      outTx.bookedOn
                    )
                }
                val refundExpCands = priorExpenses.flatMap { case (eid, lbl, eAmt, eCcy, eDate) =>
                  ReconciliationService.scoreRefundCandidate(t, "expense", eid, lbl, eAmt, eCcy, eDate)
                }
                val refundCands = (refundTxCands ++ refundExpCands).sortBy(-_.score).take(3)

                Suggestion(
                  txn = toMatchable(t),
                  candidates = cands,
                  categorySuggestion = catSug,
                  billCandidates = billCands,
                  transferCandidates = transferCands,
                  refundCandidates = refundCands
                )
              }
              Right(sugs): Out[List[Suggestion]]
            }
        }
    }
    tx.transact(xa)
  }

  def accountOverview(
      xa: Transactor[IO],
      p: Principal,
      accountId: UUID
  ): IO[Out[AccountReconciliationOverview]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(viewA)) (Left(forbidden): Out[AccountReconciliationOverview]).pure[ConnectionIO]
      else
        BankRepo.accountExists(accountId, p.tenantId).flatMap {
          case false => (Left(notFound): Out[AccountReconciliationOverview]).pure[ConnectionIO]
          case true =>
            for {
              txs <- ReconciliationRepo.listAccountRich(accountId, p.tenantId)
              splits <- ReconciliationRepo.listSplitsForAccount(accountId, p.tenantId)
              links <- ReconciliationRepo.listLinksForAccount(accountId, p.tenantId)
              rules <- CategorizationLearner.listRules(p.tenantId)
              rollup <- ReconciliationRepo.cashflowRollup(p.tenantId, Some(accountId))
            } yield Right(
              AccountReconciliationOverview(
                accountId = accountId,
                transactions = txs.map(toRichView),
                splits = splits,
                links = links,
                rules = rules,
                rollup = rollup
              )
            ): Out[AccountReconciliationOverview]
        }
    }
    tx.transact(xa)
  }

  def rollup(xa: Transactor[IO], p: Principal, accountId: Option[UUID]): IO[Out[List[CashflowRollup]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(viewA)) (Left(forbidden): Out[List[CashflowRollup]]).pure[ConnectionIO]
      else
        accountId.fold(true.pure[ConnectionIO])(aid => BankRepo.accountExists(aid, p.tenantId)).flatMap {
          case false => (Left(notFound): Out[List[CashflowRollup]]).pure[ConnectionIO]
          case true =>
            ReconciliationRepo.cashflowRollup(p.tenantId, accountId).map(Right(_): Out[List[CashflowRollup]])
        }
    }
    tx.transact(xa)
  }

  def listRules(xa: Transactor[IO], p: Principal): IO[Out[List[CategoryRule]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(viewA)) (Left(forbidden): Out[List[CategoryRule]]).pure[ConnectionIO]
      else CategorizationLearner.listRules(p.tenantId).map(Right(_): Out[List[CategoryRule]])
    }
    tx.transact(xa)
  }

  def matchTxn(xa: Transactor[IO], p: Principal, req: MatchReq): IO[Out[MatchResult]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      txn <- BankRepo.findTx(req.txnId, p.tenantId)
      receipt <- ReceiptStore.get(req.receiptId, p.tenantId)
      res <-
        if (!authz.can(reconcileA))
          MutationBoundary.deny[ApiError, MatchResult](
            p,
            "reconciliation.match",
            "reconciliation",
            detail = Json.obj("txnId" -> req.txnId.asJson, "receiptId" -> req.receiptId.asJson),
            err = forbidden
          )
        else
          (txn, receipt) match {
            case (None, _) => (Left(notFound): Out[MatchResult]).pure[ConnectionIO]
            case (_, None) => (Left(notFound): Out[MatchResult]).pure[ConnectionIO]
            case (Some(t), Some(_)) =>
              if (t.reconciliationState != "unmatched")
                (Left(alreadyMatched): Out[MatchResult]).pure[ConnectionIO]
              else
                MutationBoundary
                  .auditedResult(p, "reconciliation.match", "reconciliation")(
                    ReconciliationRepo
                      .matchTxnToReceipt(t.id, req.receiptId, t.amountMinor, p.tenantId)
                      .map(m => MatchResult(m, "matched"))
                  )(
                    targetIdOf = mr => Some(mr.matchId),
                    detailOf = _ =>
                      Json.obj(
                        "txnId" -> t.id.asJson,
                        "receiptId" -> req.receiptId.asJson,
                        "amountMinor" -> t.amountMinor.asJson
                      ),
                    emitEventOf = mr =>
                      Some(
                        (
                          Events.Reconciliation.Confirmed,
                          mr.matchId,
                          None,
                          Json.obj(
                            "txnId" -> Json.fromString(t.id.toString),
                            "receiptId" -> Json.fromString(req.receiptId.toString)
                          )
                        )
                      )
                  )
                  .map(Right(_): Out[MatchResult])
          }
    } yield res
    tx.transact(xa)
  }

  def splitTransaction(xa: Transactor[IO], p: Principal, txId: UUID, req: SplitReq): IO[Out[SplitResp]] = {
    val detailHint = Json.obj("txId" -> txId.asJson, "lineCount" -> req.lines.size.asJson)
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(reconcileA))
        MutationBoundary.deny[ApiError, SplitResp](
          p,
          "reconciliation.split",
          "bank_transaction",
          Some(txId),
          detailHint,
          forbidden
        )
      else
        ReconciliationRepo.splitTransaction(p.tenantId, txId, req.lines).flatMap {
          case Left(err) => (Left(mapDomainErr(err)): Out[SplitResp]).pure[ConnectionIO]
          case Right(splits) =>
            MutationBoundary
              .audited(
                p,
                "reconciliation.split",
                "bank_transaction",
                Some(txId),
                Json.obj(
                  "lineCount" -> splits.size.asJson,
                  "totalAllocatedMinor" -> splits.map(_.amountMinor).sum.asJson
                ),
                emitEvent = Some(
                  (
                    Events.Reconciliation.Confirmed,
                    None,
                    Json.obj("txnId" -> txId.asJson, "kind" -> "split".asJson)
                  )
                )
              )(SplitResp(txId, "reconciled", "split", splits).pure[ConnectionIO])
              .map(Right(_): Out[SplitResp])
        }
    }
    tx.transact(xa)
  }

  def recombineTransaction(xa: Transactor[IO], p: Principal, txId: UUID): IO[Out[RecombineResp]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(reconcileA))
        MutationBoundary.deny[ApiError, RecombineResp](
          p,
          "reconciliation.recombine",
          "bank_transaction",
          Some(txId),
          err = forbidden
        )
      else
        ReconciliationRepo.recombineTransaction(p.tenantId, txId).flatMap {
          case Left(err) => (Left(mapDomainErr(err)): Out[RecombineResp]).pure[ConnectionIO]
          case Right(updated) =>
            MutationBoundary
              .audited(
                p,
                "reconciliation.recombine",
                "bank_transaction",
                Some(txId),
                Json.obj(
                  "reconciliationState" -> updated.reconciliationState.asJson,
                  "classification" -> updated.classification.asJson
                )
              )(
                RecombineResp(
                  txId = updated.id,
                  reconciliationState = updated.reconciliationState,
                  classification = updated.classification,
                  allocatedMinor = updated.allocatedMinor,
                  remainingMinor = updated.remainingMinor
                ).pure[ConnectionIO]
              )
              .map(Right(_): Out[RecombineResp])
        }
    }
    tx.transact(xa)
  }

  def createRefundLink(
      xa: Transactor[IO],
      p: Principal,
      req: RefundLinkReq
  ): IO[Out[TransactionLinkRow]] = {
    val deniedDetail = Json.obj(
      "refundTxId" -> req.refundTxId.asJson,
      "counterpartyTxId" -> req.counterpartyTxId.asJson,
      "expenseId" -> req.expenseId.asJson
    )
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(reconcileA))
        MutationBoundary.deny[ApiError, TransactionLinkRow](
          p,
          "reconciliation.refund_link",
          "reconciliation",
          Some(req.refundTxId),
          deniedDetail,
          forbidden
        )
      else
        ReconciliationRepo
          .createRefundLink(
            p.tenantId,
            req.refundTxId,
            req.counterpartyTxId,
            req.expenseId,
            req.amountMinor,
            req.notes,
            p.userId
          )
          .flatMap {
            case Left(err) => (Left(mapDomainErr(err)): Out[TransactionLinkRow]).pure[ConnectionIO]
            case Right(link) =>
              MutationBoundary
                .auditedResult(p, "reconciliation.refund_link", "reconciliation")(link.pure[ConnectionIO])(
                  targetIdOf = l => Some(l.id),
                  detailOf = l =>
                    Json.obj(
                      "refundTxId" -> l.primaryTxId.asJson,
                      "counterpartyTxId" -> l.counterpartyTxId.asJson,
                      "expenseId" -> l.expenseId.asJson,
                      "amountMinor" -> l.amountMinor.asJson,
                      "currency" -> l.currency.asJson
                    ),
                  emitEventOf = l =>
                    Some(
                      (
                        Events.Reconciliation.Confirmed,
                        l.id,
                        None,
                        Json.obj("txnId" -> l.primaryTxId.asJson, "kind" -> "refund_reversal".asJson)
                      )
                    )
                )
                .map(Right(_): Out[TransactionLinkRow])
          }
    }
    tx.transact(xa)
  }

  def createTransferLink(
      xa: Transactor[IO],
      p: Principal,
      req: TransferLinkReq
  ): IO[Out[TransactionLinkRow]] = {
    val deniedDetail = Json.obj("outflowTxId" -> req.outflowTxId.asJson, "inflowTxId" -> req.inflowTxId.asJson)
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(reconcileA))
        MutationBoundary.deny[ApiError, TransactionLinkRow](
          p,
          "reconciliation.transfer_link",
          "reconciliation",
          Some(req.outflowTxId),
          deniedDetail,
          forbidden
        )
      else
        ReconciliationRepo
          .createTransferLink(p.tenantId, req.outflowTxId, req.inflowTxId, req.notes, p.userId)
          .flatMap {
            case Left(err) => (Left(mapDomainErr(err)): Out[TransactionLinkRow]).pure[ConnectionIO]
            case Right(link) =>
              MutationBoundary
                .auditedResult(p, "reconciliation.transfer_link", "reconciliation")(link.pure[ConnectionIO])(
                  targetIdOf = l => Some(l.id),
                  detailOf = l =>
                    Json.obj(
                      "outflowTxId" -> l.primaryTxId.asJson,
                      "inflowTxId" -> l.counterpartyTxId.asJson,
                      "amountMinor" -> l.amountMinor.asJson,
                      "currency" -> l.currency.asJson,
                      "counterpartyMinor" -> l.counterpartyMinor.asJson,
                      "counterpartyCurrency" -> l.counterpartyCurrency.asJson,
                      "impliedFxRate" -> l.impliedFxRate.asJson,
                      "observedFxRate" -> l.observedFxRate.asJson
                    ),
                  emitEventOf = l =>
                    Some(
                      (
                        Events.Reconciliation.Confirmed,
                        l.id,
                        None,
                        Json.obj(
                          "txnId" -> l.primaryTxId.asJson,
                          "counterpartyTxId" -> l.counterpartyTxId.asJson,
                          "kind" -> "internal_transfer".asJson
                        )
                      )
                    )
                )
                .map(Right(_): Out[TransactionLinkRow])
          }
    }
    tx.transact(xa)
  }

  def allocateMatch(
      xa: Transactor[IO],
      p: Principal,
      req: AllocateReq
  ): IO[Out[MultiMatchResult]] = {
    val deniedDetail = Json.obj("txnId" -> req.txnId.asJson, "targetCount" -> req.targets.size.asJson)
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(reconcileA))
        MutationBoundary.deny[ApiError, MultiMatchResult](
          p,
          "reconciliation.allocate",
          "reconciliation",
          Some(req.txnId),
          deniedDetail,
          forbidden
        )
      else
        ReconciliationRepo.allocateMatch(p.tenantId, req.txnId, req.targets, req.notes).flatMap {
          case Left(err) => (Left(mapDomainErr(err)): Out[MultiMatchResult]).pure[ConnectionIO]
          case Right(res) =>
            MutationBoundary
              .auditedResult(p, "reconciliation.allocate", "reconciliation")(res.pure[ConnectionIO])(
                targetIdOf = r => Some(r.matchId),
                detailOf = r =>
                  Json.obj(
                    "txnId" -> req.txnId.asJson,
                    "matchKind" -> r.matchKind.asJson,
                    "txnState" -> r.txnState.asJson,
                    "txnAllocatedMinor" -> r.txnAllocatedMinor.asJson,
                    "txnRemainingMinor" -> r.txnRemainingMinor.asJson,
                    "targetCount" -> r.targets.size.asJson
                  ),
                emitEventOf = r =>
                  Some(
                    (
                      Events.Reconciliation.Confirmed,
                      r.matchId,
                      None,
                      Json.obj("txnId" -> req.txnId.asJson, "matchKind" -> r.matchKind.asJson)
                    )
                  )
              )
              .map(Right(_): Out[MultiMatchResult])
        }
    }
    tx.transact(xa)
  }

  def categorize(
      xa: Transactor[IO],
      p: Principal,
      req: CategorizeReq
  ): IO[Out[CategorizeResp]] = {
    val deniedDetail = Json.obj("txnId" -> req.txnId.asJson, "categoryLabel" -> req.categoryLabel.asJson)
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(reconcileA))
        MutationBoundary.deny[ApiError, CategorizeResp](
          p,
          "reconciliation.categorize",
          "category_rule",
          Some(req.txnId),
          deniedDetail,
          forbidden
        )
      else
        CategorizationLearner
          .confirmOrCorrect(p.tenantId, req.txnId, req.categoryId, req.categoryLabel, req.patternKind, p.userId)
          .flatMap {
            case Left("not_found") =>
              (Left(notFound): Out[CategorizeResp]).pure[ConnectionIO]
            case Left(err) =>
              val msg = err.stripPrefix("bad_request:")
              (Left((StatusCode.BadRequest, ApiError(400, "bad_request", msg))): Out[CategorizeResp]).pure[ConnectionIO]
            case Right(outcome) =>
              val actionName =
                if (outcome.wasCorrection) "reconciliation.categorize_correct"
                else "reconciliation.categorize_confirm"
              val explain = CategorizationLearner.formatRuleExplanation(outcome.rule)
              MutationBoundary
                .auditedResult(p, actionName, "category_rule")(outcome.pure[ConnectionIO])(
                  targetIdOf = o => Some(o.rule.id),
                  detailOf = o =>
                    Json.obj(
                      "txnId" -> o.txId.asJson,
                      "patternKind" -> o.rule.patternKind.asJson,
                      "normalizedPattern" -> o.rule.normalizedPattern.asJson,
                      "categoryLabel" -> o.rule.categoryLabel.asJson,
                      "wasCorrection" -> o.wasCorrection.asJson,
                      "previousCategory" -> o.previousCategory.asJson,
                      "confirmationCount" -> o.rule.confirmationCount.asJson,
                      "correctionCount" -> o.rule.correctionCount.asJson
                    )
                )
                .map(o =>
                  Right(
                    CategorizeResp(
                      txnId = o.txId,
                      rule = o.rule,
                      wasCorrection = o.wasCorrection,
                      previousCategory = o.previousCategory,
                      explanation = explain
                    )
                  ): Out[CategorizeResp]
                )
          }
    }
    tx.transact(xa)
  }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val unmatchedEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), List[MatchableTx], Any] =
    sttp.tapir.endpoint.get
      .securityIn(bearer)
      .in("api" / "reconciliation" / "unmatched")
      .in(query[UUID]("account"))
      .errorOut(err)
      .out(jsonBody[List[MatchableTx]])
      .summary("Unmatched or partially reconciled transactions for an account")

  val matchEndpoint: Endpoint[String, MatchReq, (StatusCode, ApiError), MatchResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(bearer)
      .in("api" / "reconciliation" / "match")
      .in(jsonBody[MatchReq])
      .errorOut(err)
      .out(jsonBody[MatchResult])
      .summary("Match a transaction to a receipt (single-spend enforced; Manager+)")

  val suggestionsEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), List[Suggestion], Any] =
    sttp.tapir.endpoint.get
      .securityIn(bearer)
      .in("api" / "reconciliation" / "suggestions")
      .in(query[UUID]("account"))
      .errorOut(err)
      .out(jsonBody[List[Suggestion]])
      .summary("Explainable auto-suggestions: receipts, bills, transfers, refunds & learned categories")

  val overviewEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), AccountReconciliationOverview, Any] =
    sttp.tapir.endpoint.get
      .securityIn(bearer)
      .in("api" / "reconciliation" / "accounts" / path[UUID]("id") / "overview")
      .errorOut(err)
      .out(jsonBody[AccountReconciliationOverview])
      .summary(
        "Full account reconciliation overview: rich transactions, splits, links, learned rules & cashflow rollup"
      )

  val rollupEndpoint: Endpoint[String, Option[UUID], (StatusCode, ApiError), List[CashflowRollup], Any] =
    sttp.tapir.endpoint.get
      .securityIn(bearer)
      .in("api" / "reconciliation" / "rollup")
      .in(query[Option[UUID]]("account"))
      .errorOut(err)
      .out(jsonBody[List[CashflowRollup]])
      .summary("Zero-double-counting cashflow rollup (excludes internal transfers; offsets refunds against spend)")

  val rulesEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[CategoryRule], Any] =
    sttp.tapir.endpoint.get
      .securityIn(bearer)
      .in("api" / "reconciliation" / "rules")
      .errorOut(err)
      .out(jsonBody[List[CategoryRule]])
      .summary("Tenant-scoped learned categorization rules")

  val splitEndpoint: Endpoint[String, (UUID, SplitReq), (StatusCode, ApiError), SplitResp, Any] =
    sttp.tapir.endpoint.post
      .securityIn(bearer)
      .in("api" / "reconciliation" / "transactions" / path[UUID]("id") / "splits")
      .in(jsonBody[SplitReq])
      .errorOut(err)
      .out(jsonBody[SplitResp])
      .summary("Split a bank transaction across multiple allocations (conservation enforced; Manager+)")

  val recombineEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), RecombineResp, Any] =
    sttp.tapir.endpoint.delete
      .securityIn(bearer)
      .in("api" / "reconciliation" / "transactions" / path[UUID]("id") / "splits")
      .errorOut(err)
      .out(jsonBody[RecombineResp])
      .summary("Recombine a split bank transaction back into a single allocation (Manager+)")

  val refundLinkEndpoint: Endpoint[String, RefundLinkReq, (StatusCode, ApiError), TransactionLinkRow, Any] =
    sttp.tapir.endpoint.post
      .securityIn(bearer)
      .in("api" / "reconciliation" / "refund-link")
      .in(jsonBody[RefundLinkReq])
      .errorOut(err)
      .out(jsonBody[TransactionLinkRow])
      .summary("Link an inflow refund transaction to a prior outflow or expense (offsets spend; Manager+)")

  val transferLinkEndpoint: Endpoint[String, TransferLinkReq, (StatusCode, ApiError), TransactionLinkRow, Any] =
    sttp.tapir.endpoint.post
      .securityIn(bearer)
      .in("api" / "reconciliation" / "transfer-link")
      .in(jsonBody[TransferLinkReq])
      .errorOut(err)
      .out(jsonBody[TransactionLinkRow])
      .summary("Link a cross-account internal transfer (same or cross-currency; zero double-counting; Manager+)")

  val allocateEndpoint: Endpoint[String, AllocateReq, (StatusCode, ApiError), MultiMatchResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(bearer)
      .in("api" / "reconciliation" / "allocate")
      .in(jsonBody[AllocateReq])
      .errorOut(err)
      .out(jsonBody[MultiMatchResult])
      .summary("Match partial instalments or many-to-one allocations across receipts, expenses & bills (Manager+)")

  val categorizeEndpoint: Endpoint[String, CategorizeReq, (StatusCode, ApiError), CategorizeResp, Any] =
    sttp.tapir.endpoint.post
      .securityIn(bearer)
      .in("api" / "reconciliation" / "categorize")
      .in(jsonBody[CategorizeReq])
      .errorOut(err)
      .out(jsonBody[CategorizeResp])
      .summary("Confirm or correct a transaction category and update this workspace's learned rules (Manager+)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    unmatchedEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (acct: UUID) => unmatched(xa, p, acct)),
    suggestionsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (acct: UUID) => suggestions(xa, p, acct)),
    overviewEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (acct: UUID) => accountOverview(xa, p, acct)),
    rollupEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (acct: Option[UUID]) => rollup(xa, p, acct)),
    rulesEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (_: Unit) => listRules(xa, p)),
    matchEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: MatchReq) => matchTxn(xa, p, r)),
    splitEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => splitTransaction(xa, p, id, r) }),
    recombineEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => recombineTransaction(xa, p, id)),
    refundLinkEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: RefundLinkReq) => createRefundLink(xa, p, r)),
    transferLinkEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: TransferLinkReq) => createTransferLink(xa, p, r)),
    allocateEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: AllocateReq) => allocateMatch(xa, p, r)),
    categorizeEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CategorizeReq) => categorize(xa, p, r))
  )

  val endpoints: List[AnyEndpoint] = List(
    unmatchedEndpoint,
    suggestionsEndpoint,
    overviewEndpoint,
    rollupEndpoint,
    rulesEndpoint,
    matchEndpoint,
    splitEndpoint,
    recombineEndpoint,
    refundLinkEndpoint,
    transferLinkEndpoint,
    allocateEndpoint,
    categorizeEndpoint
  )
}
