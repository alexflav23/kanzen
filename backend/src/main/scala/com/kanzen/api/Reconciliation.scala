package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.bank.BankRepo
import com.kanzen.events.Events
import com.kanzen.finance.{ReconciliationRepo, ReconciliationService}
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

/** F14 — reconciliation: associate a bank transaction with its receipt. Strictly scoped to `p.tenantId`. */
object Reconciliation {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class MatchableTx(
      id: UUID,
      bookedOn: Option[LocalDate],
      amountMinor: Long,
      currency: String,
      description: Option[String],
      merchant: Option[String]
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
  final case class Suggestion(txn: MatchableTx, candidates: List[Candidate])

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to finance"))
  private val notFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such account, transaction or receipt."))
  private val alreadyMatched: (StatusCode, ApiError) =
    (
      StatusCode.Conflict,
      ApiError(409, "already_reconciled", "Transaction is already reconciled (single-spend guarantee).")
    )

  def unmatched(xa: Transactor[IO], p: Principal, accountId: UUID): IO[Out[List[MatchableTx]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("bank_account:view"))) (Left(forbidden): Out[List[MatchableTx]]).pure[ConnectionIO]
      else
        BankRepo.accountExists(accountId, p.tenantId).flatMap {
          case false => (Left(notFound): Out[List[MatchableTx]]).pure[ConnectionIO]
          case true =>
            BankRepo
              .unmatched(accountId, p.tenantId)
              .map(ts =>
                Right(
                  ts.map(t => MatchableTx(t.id, t.bookedOn, t.amountMinor, t.currency, t.description, t.merchant))
                ): Out[List[MatchableTx]]
              )
        }
    }
    tx.transact(xa)
  }

  def suggestions(xa: Transactor[IO], p: Principal, accountId: UUID): IO[Out[List[Suggestion]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("bank_account:view"))) (Left(forbidden): Out[List[Suggestion]]).pure[ConnectionIO]
      else
        BankRepo.accountExists(accountId, p.tenantId).flatMap {
          case false => (Left(notFound): Out[List[Suggestion]]).pure[ConnectionIO]
          case true =>
            for {
              txns <- BankRepo.unmatched(accountId, p.tenantId)
              receipts <- ReconciliationRepo.unmatchedReceipts(p.tenantId)
            } yield {
              val sugs = txns.map { t =>
                val cands = receipts
                  .flatMap { case (rid, rMerchant, rTotal, rCurrency) =>
                    val (score, reasons) = ReconciliationService.scoreMatch(
                      t.amountMinor,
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
                Suggestion(MatchableTx(t.id, t.bookedOn, t.amountMinor, t.currency, t.description, t.merchant), cands)
              }
              Right(sugs): Out[List[Suggestion]]
            }
        }
    }
    tx.transact(xa)
  }

  def matchTxn(xa: Transactor[IO], p: Principal, req: MatchReq): IO[Out[MatchResult]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      txn <- BankRepo.findTx(req.txnId, p.tenantId)
      receipt <- ReceiptStore.get(req.receiptId, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("bank_account:reconcile")))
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

  private val err = statusCode.and(jsonBody[ApiError])

  val unmatchedEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), List[MatchableTx], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "reconciliation" / "unmatched")
      .in(query[UUID]("account"))
      .errorOut(err)
      .out(jsonBody[List[MatchableTx]])
      .summary("Unmatched transactions for an account")

  val matchEndpoint: Endpoint[String, MatchReq, (StatusCode, ApiError), MatchResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "reconciliation" / "match")
      .in(jsonBody[MatchReq])
      .errorOut(err)
      .out(jsonBody[MatchResult])
      .summary("Match a transaction to a receipt (single-spend enforced; Manager+)")

  val suggestionsEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), List[Suggestion], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "reconciliation" / "suggestions")
      .in(query[UUID]("account"))
      .errorOut(err)
      .out(jsonBody[List[Suggestion]])
      .summary("Auto-suggested reconciliations: unmatched txns + ranked candidate receipts")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    unmatchedEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (acct: UUID) => unmatched(xa, p, acct)),
    suggestionsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (acct: UUID) => suggestions(xa, p, acct)),
    matchEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: MatchReq) => matchTxn(xa, p, r))
  )

  val endpoints: List[AnyEndpoint] = List(unmatchedEndpoint, suggestionsEndpoint, matchEndpoint)
}
