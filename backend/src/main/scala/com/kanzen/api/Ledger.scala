package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Authz, Level}
import com.kanzen.ledger.LedgerPostingCookbook.{DomainEventCommand, PostingOutcome}
import com.kanzen.ledger.{GeneralLedger, GlRepo, LedgerPostingCookbook, LedgerPostingFailure}
import com.kanzen.wealth.StatementTranslationService.TranslatedStatementPack
import com.kanzen.wealth.{KanzenStatementPdf, StatementTranslationService}
import doobie.ConnectionIO
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.model.{HeaderNames, StatusCode}
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.nio.charset.StandardCharsets
import java.time.{Instant, LocalDate}
import java.util.UUID

/** F18 / ADR-001 / #32 / #37 — the Postgres double-entry general ledger, domain-event posting cookbook, failure queue,
  * and multi-currency translated statement exports (JSON, CSV, PDF 1.4). Principal-private and strictly scoped to
  * `p.tenantId`.
  */
object Ledger {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class AccountReq(code: String, name: String, accountType: String, currency: String)
  final case class AccountView(id: UUID, code: String, name: String, accountType: String, currency: String)
  final case class SplitIn(
      accountId: UUID,
      amountMinor: Long,
      memo: Option[String],
      interEntityCounterpartyId: Option[UUID] = None
  )
  final case class PostReq(
      kind: String,
      description: Option[String],
      occurredOn: Option[LocalDate],
      splits: List[SplitIn]
  )
  final case class PostResult(transactionId: UUID)
  final case class BalanceResult(accountId: UUID, balanceMinor: Long)
  final case class RegisterRowView(
      transactionId: UUID,
      kind: String,
      description: Option[String],
      occurredOn: LocalDate,
      amountMinor: Long,
      memo: Option[String]
  )
  final case class ReverseResult(reversalTransactionId: UUID)

  final case class CookbookEventReq(
      eventType: String,
      entityId: Option[UUID] = None,
      occurredOn: Option[LocalDate] = None,
      sourceEventId: Option[UUID] = None,
      idempotencyKey: Option[String] = None,
      payload: Json = Json.obj()
  )
  final case class CookbookEventResult(
      outcome: String, // "posted" | "already_posted" | "queued_for_review"
      transactionId: Option[UUID],
      failureId: Option[UUID],
      reason: Option[String],
      currencies: List[String] = Nil,
      multiCurrency: Boolean = false
  )
  final case class SyncOutboxResult(posted: Int, deduplicated: Int, queuedForReview: Int)

  final case class PostingFailureView(
      id: UUID,
      sourceEventId: Option[UUID],
      idempotencyKey: Option[String],
      eventType: String,
      eventPayload: Json,
      reason: String,
      status: String,
      resolutionNote: Option[String],
      resolvedBy: Option[UUID],
      resolvedAt: Option[Instant],
      createdAt: Instant
  )
  final case class ResolveFailureReq(status: String, note: Option[String])

  private def fv(f: LedgerPostingFailure): PostingFailureView =
    PostingFailureView(
      id = f.id,
      sourceEventId = f.sourceEventId,
      idempotencyKey = f.idempotencyKey,
      eventType = f.eventType,
      eventPayload = f.eventPayload,
      reason = f.reason,
      status = f.status,
      resolutionNote = f.resolutionNote,
      resolvedBy = f.resolvedBy,
      resolvedAt = f.resolvedAt,
      createdAt = f.createdAt
    )

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "the general ledger is Principal-only"))
  private val notFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such ledger record."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private def periodLocked(through: LocalDate): (StatusCode, ApiError) =
    (
      StatusCode.Conflict,
      ApiError(
        409,
        "period_locked",
        s"Accounting period through $through is closed/locked; unlock with an audit reason before posting."
      )
    )

  def createAccount(xa: Transactor[IO], p: Principal, req: AccountReq): IO[Out[AccountView]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Level.Write, "ledger"))
        MutationBoundary.deny[ApiError, AccountView](
          p,
          "ledger.account.create",
          "gl_account",
          detail = Json.obj("code" -> req.code.asJson, "currency" -> req.currency.asJson),
          err = forbidden
        )
      else
        MutationBoundary
          .auditedResult(p, "ledger.account.create", "gl_account")(
            GlRepo
              .createAccount(p.userId, req.code, req.name, req.accountType, req.currency, p.tenantId)
              .map(a => AccountView(a.id, a.code, a.name, a.accountType, a.currency))
          )(
            targetIdOf = a => Some(a.id),
            detailOf = a =>
              Json.obj("code" -> a.code.asJson, "accountType" -> a.accountType.asJson, "currency" -> a.currency.asJson)
          )
          .map(Right(_): Out[AccountView])
    }
    tx.transact(xa)
  }

  def post(xa: Transactor[IO], p: Principal, req: PostReq): IO[Out[PostResult]] = {
    if (!GeneralLedger.balanced(req.splits.map(_.amountMinor)))
      IO.pure(Left(badReq("transaction does not balance — signed splits must sum to zero (≥2 splits, ≥1 non-zero)")))
    else {
      val effDate = req.occurredOn.getOrElse(LocalDate.now())
      val distinctIds = req.splits.map(_.accountId).distinct
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        accts <- GlRepo.findAccounts(distinctIds, p.tenantId)
        accountsOk = accts.size == distinctIds.size
        lockOpt <-
          if (accountsOk) GlRepo.activePeriodLockOn(p.tenantId, accts.flatMap(_.entityId).toSet, effDate)
          else Option.empty[LocalDate].pure[ConnectionIO]
        res <-
          if (!authz.can(Level.Write, "ledger"))
            MutationBoundary.deny[ApiError, PostResult](
              p,
              "ledger.post",
              "gl_transaction",
              detail = Json.obj("kind" -> req.kind.asJson, "splitCount" -> req.splits.size.asJson),
              err = forbidden
            )
          else if (!accountsOk) (Left(notFound): Out[PostResult]).pure[ConnectionIO]
          else
            lockOpt match {
              case Some(lockedThrough) => (Left(periodLocked(lockedThrough)): Out[PostResult]).pure[ConnectionIO]
              case None =>
                MutationBoundary
                  .auditedResult(p, "ledger.post", "gl_transaction")(
                    for {
                      t <- GlRepo.insertTransaction(
                        p.userId,
                        req.kind,
                        req.description,
                        effDate,
                        None,
                        p.tenantId
                      )
                      _ <- req.splits.traverse_(s =>
                        GlRepo.insertSplitFull(
                          t,
                          s.accountId,
                          s.amountMinor,
                          s.amountMinor,
                          None,
                          s.memo,
                          s.interEntityCounterpartyId,
                          p.tenantId
                        )
                      )
                    } yield PostResult(t)
                  )(
                    targetIdOf = r => Some(r.transactionId),
                    detailOf = _ => Json.obj("kind" -> req.kind.asJson, "splitCount" -> req.splits.size.asJson)
                  )
                  .map(Right(_): Out[PostResult])
            }
      } yield res
      tx.transact(xa)
    }
  }

  def reverse(xa: Transactor[IO], p: Principal, txnId: UUID): IO[Out[ReverseResult]] = {
    val today = LocalDate.now()
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exists <- GlRepo.transactionExists(txnId, p.tenantId)
      splits <-
        if (exists) GlRepo.splitsFullOf(txnId, p.tenantId)
        else List.empty[com.kanzen.ledger.GlSplitRecord].pure[ConnectionIO]
      accts <-
        if (exists) GlRepo.findAccounts(splits.map(_.accountId), p.tenantId)
        else List.empty[com.kanzen.ledger.GlAccount].pure[ConnectionIO]
      lockOpt <-
        if (exists) GlRepo.activePeriodLockOn(p.tenantId, accts.flatMap(_.entityId).toSet, today)
        else Option.empty[LocalDate].pure[ConnectionIO]
      res <-
        if (!authz.can(Level.Write, "ledger"))
          MutationBoundary.deny[ApiError, ReverseResult](
            p,
            "ledger.reverse",
            "gl_transaction",
            Some(txnId),
            err = forbidden
          )
        else if (!exists) (Left(notFound): Out[ReverseResult]).pure[ConnectionIO]
        else
          lockOpt match {
            case Some(lockedThrough) => (Left(periodLocked(lockedThrough)): Out[ReverseResult]).pure[ConnectionIO]
            case None =>
              MutationBoundary
                .auditedResult(p, "ledger.reverse", "gl_transaction")(
                  for {
                    r <- GlRepo.insertTransaction(
                      p.userId,
                      "reversal",
                      Some(s"Reversal of $txnId"),
                      today,
                      Some(txnId),
                      p.tenantId
                    )
                    _ <- splits.traverse_ { s =>
                      GlRepo.insertSplitFull(
                        r,
                        s.accountId,
                        -s.amountMinor,
                        -s.valueMinor,
                        s.fxRate,
                        s.memo,
                        s.interEntityCounterpartyId,
                        p.tenantId
                      )
                    }
                  } yield ReverseResult(r)
                )(
                  targetIdOf = r => Some(r.reversalTransactionId),
                  detailOf = _ => Json.obj("reversesTransactionId" -> txnId.asJson)
                )
                .map(Right(_): Out[ReverseResult])
          }
    } yield res
    tx.transact(xa)
  }

  def balance(xa: Transactor[IO], p: Principal, accountId: UUID): IO[Out[BalanceResult]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Level.Read, "ledger")) (Left(forbidden): Out[BalanceResult]).pure[ConnectionIO]
      else
        GlRepo.accountExists(accountId, p.tenantId).flatMap {
          case false => (Left(notFound): Out[BalanceResult]).pure[ConnectionIO]
          case true =>
            GlRepo.balanceOf(accountId, p.tenantId).map(b => Right(BalanceResult(accountId, b)): Out[BalanceResult])
        }
    }
    tx.transact(xa)
  }

  def register(xa: Transactor[IO], p: Principal, accountId: UUID): IO[Out[List[RegisterRowView]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Level.Read, "ledger")) (Left(forbidden): Out[List[RegisterRowView]]).pure[ConnectionIO]
      else
        GlRepo.accountExists(accountId, p.tenantId).flatMap {
          case false => (Left(notFound): Out[List[RegisterRowView]]).pure[ConnectionIO]
          case true =>
            GlRepo
              .register(accountId, p.tenantId)
              .map(rs =>
                Right(
                  rs.map(r =>
                    RegisterRowView(r.transactionId, r.kind, r.description, r.occurredOn, r.amountMinor, r.memo)
                  )
                ): Out[List[RegisterRowView]]
              )
        }
    }
    tx.transact(xa)
  }

  // ---- Issue #32: Domain-Event Cookbook & Failure Queue ----

  def postCookbookEvent(xa: Transactor[IO], p: Principal, req: CookbookEventReq): IO[Out[CookbookEventResult]] = {
    if (req.eventType.trim.isEmpty) IO.pure(Left(badReq("eventType is required")))
    else {
      val cmd = DomainEventCommand(
        tenantId = p.tenantId,
        ownerId = p.userId,
        entityId = req.entityId,
        eventType = req.eventType,
        occurredOn = req.occurredOn.getOrElse(LocalDate.now()),
        sourceEventId = req.sourceEventId,
        idempotencyKey = req.idempotencyKey,
        payload = req.payload
      )
      val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
        if (!authz.can(Level.Write, "ledger"))
          MutationBoundary.deny[ApiError, CookbookEventResult](
            p,
            "ledger.cookbook.post_event",
            "gl_transaction",
            detail = Json.obj("eventType" -> req.eventType.asJson),
            err = forbidden
          )
        else
          MutationBoundary
            .auditedResult(p, "ledger.cookbook.post_event", "gl_transaction")(
              LedgerPostingCookbook.postEvent(cmd).map {
                case PostingOutcome.Posted(tid, _, _, ccys, multi) =>
                  CookbookEventResult("posted", Some(tid), None, None, ccys, multi)
                case PostingOutcome.AlreadyPosted(tid) =>
                  CookbookEventResult("already_posted", Some(tid), None, None)
                case PostingOutcome.QueuedForReview(failure) =>
                  CookbookEventResult("queued_for_review", None, Some(failure.id), Some(failure.reason))
              }
            )(
              targetIdOf = r => r.transactionId.orElse(r.failureId),
              detailOf = r =>
                Json.obj(
                  "eventType" -> req.eventType.asJson,
                  "outcome" -> r.outcome.asJson,
                  "multiCurrency" -> r.multiCurrency.asJson
                )
            )
            .map(Right(_): Out[CookbookEventResult])
      }
      tx.transact(xa)
    }
  }

  def syncOutboxToLedger(xa: Transactor[IO], p: Principal): IO[Out[SyncOutboxResult]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Level.Write, "ledger"))
        MutationBoundary.deny[ApiError, SyncOutboxResult](
          p,
          "ledger.cookbook.sync_outbox",
          "gl_transaction",
          err = forbidden
        )
      else
        MutationBoundary
          .auditedResult(p, "ledger.cookbook.sync_outbox", "gl_transaction")(
            LedgerPostingCookbook.syncTenantOutbox(p.tenantId, p.userId).map { case (posted, deduped, queued) =>
              SyncOutboxResult(posted, deduped, queued)
            }
          )(
            targetIdOf = _ => None,
            detailOf = r => r.asJson
          )
          .map(Right(_): Out[SyncOutboxResult])
    }
    tx.transact(xa)
  }

  def listPostingFailures(
      xa: Transactor[IO],
      p: Principal,
      statusOpt: Option[String]
  ): IO[Out[List[PostingFailureView]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Level.Read, "ledger")) (Left(forbidden): Out[List[PostingFailureView]]).pure[ConnectionIO]
      else GlRepo.listPostingFailures(p.tenantId, statusOpt).map(fs => Right(fs.map(fv)): Out[List[PostingFailureView]])
    }
    tx.transact(xa)
  }

  def resolvePostingFailure(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      req: ResolveFailureReq
  ): IO[Out[PostingFailureView]] = {
    val st = req.status.trim.toLowerCase
    if (st != "resolved" && st != "dismissed")
      IO.pure(Left(badReq("status must be 'resolved' or 'dismissed'")))
    else {
      val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
        if (!authz.can(Level.Write, "ledger"))
          MutationBoundary.deny[ApiError, PostingFailureView](
            p,
            "ledger.failure.resolve",
            "ledger_posting_failure",
            Some(id),
            err = forbidden
          )
        else
          GlRepo.resolvePostingFailure(id, p.tenantId, st, req.note.map(_.trim).filter(_.nonEmpty), p.userId).flatMap {
            case None => (Left(notFound): Out[PostingFailureView]).pure[ConnectionIO]
            case Some(updated) =>
              MutationBoundary
                .audited(
                  p,
                  "ledger.failure.resolve",
                  "ledger_posting_failure",
                  Some(id),
                  Json.obj("status" -> st.asJson, "note" -> req.note.asJson)
                )(fv(updated).pure[ConnectionIO])
                .map(Right(_): Out[PostingFailureView])
          }
      }
      tx.transact(xa)
    }
  }

  // ---- Issue #37: Multi-Currency Statements (JSON, PDF 1.4, CSV) ----

  final case class StatementParams(
      entity: Option[UUID],
      asOf: Option[LocalDate],
      from: Option[LocalDate],
      to: Option[LocalDate],
      displayCurrency: Option[String],
      consolidated: Option[Boolean]
  )

  private def buildPackTx(p: Principal, q: StatementParams): ConnectionIO[Out[TranslatedStatementPack]] =
    Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Level.Read, "ledger")) (Left(forbidden): Out[TranslatedStatementPack]).pure[ConnectionIO]
      else {
        val effAsOf = q.asOf.getOrElse(LocalDate.now())
        val effTo = q.to.getOrElse(effAsOf)
        val effFrom = q.from.getOrElse(effTo.withDayOfYear(1))
        if (effFrom.isAfter(effTo))
          (Left(badReq("from must be on or before to")): Out[TranslatedStatementPack]).pure[ConnectionIO]
        else
          StatementTranslationService
            .buildStatementPack(
              ownerId = p.userId,
              entityOpt = q.entity,
              asOf = effAsOf,
              from = effFrom,
              to = effTo,
              displayCurrencyOverride = q.displayCurrency,
              consolidated = q.consolidated.getOrElse(true),
              tenantId = p.tenantId
            )
            .map(_.leftMap(badReq))
      }
    }

  def statements(xa: Transactor[IO], p: Principal, q: StatementParams): IO[Out[TranslatedStatementPack]] =
    buildPackTx(p, q).transact(xa)

  def exportStatementsPdf(
      xa: Transactor[IO],
      p: Principal,
      q: StatementParams
  ): IO[Out[(String, String, Array[Byte])]] =
    buildPackTx(p, q)
      .transact(xa)
      .map(_.map { pack =>
        val pdfBytes = KanzenStatementPdf.renderPdf(pack)
        val filename = s"kanzen-statement-${pack.displayCurrency.toLowerCase}-${pack.asOf}.pdf"
        ("application/pdf", s"""attachment; filename="$filename"""", pdfBytes)
      })

  def exportStatementsCsv(
      xa: Transactor[IO],
      p: Principal,
      q: StatementParams
  ): IO[Out[(String, String, Array[Byte])]] =
    buildPackTx(p, q)
      .transact(xa)
      .map(_.map { pack =>
        val csvBytes = KanzenStatementPdf.renderCsv(pack).getBytes(StandardCharsets.UTF_8)
        val filename = s"kanzen-statement-${pack.displayCurrency.toLowerCase}-${pack.asOf}.csv"
        ("text/csv; charset=utf-8", s"""attachment; filename="$filename"""", csvBytes)
      })

  private val err = statusCode.and(jsonBody[ApiError])

  private val statementQueryIn: EndpointInput[StatementParams] =
    query[Option[UUID]]("entity")
      .and(query[Option[LocalDate]]("asOf"))
      .and(query[Option[LocalDate]]("from"))
      .and(query[Option[LocalDate]]("to"))
      .and(query[Option[String]]("displayCurrency"))
      .and(query[Option[Boolean]]("consolidated"))
      .mapTo[StatementParams]

  val accountEndpoint: Endpoint[String, AccountReq, (StatusCode, ApiError), AccountView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "ledger" / "accounts")
      .in(jsonBody[AccountReq])
      .errorOut(err)
      .out(jsonBody[AccountView])
      .summary("Create a ledger account (Principal-only)")

  val postEndpoint: Endpoint[String, PostReq, (StatusCode, ApiError), PostResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "ledger" / "transactions")
      .in(jsonBody[PostReq])
      .errorOut(err)
      .out(jsonBody[PostResult])
      .summary("Post a balanced transaction (Principal-only)")

  val reverseEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), ReverseResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "ledger" / "transactions" / path[UUID]("id") / "reverse")
      .errorOut(err)
      .out(jsonBody[ReverseResult])
      .summary("Reverse a transaction (immutable correction)")

  val balanceEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), BalanceResult, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "ledger" / "accounts" / path[UUID]("id") / "balance")
      .errorOut(err)
      .out(jsonBody[BalanceResult])
      .summary("Derived account balance (Principal-only)")

  val registerEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), List[RegisterRowView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "ledger" / "accounts" / path[UUID]("id") / "register")
      .errorOut(err)
      .out(jsonBody[List[RegisterRowView]])
      .summary("Account register (Principal-only)")

  val postCookbookEndpoint: Endpoint[String, CookbookEventReq, (StatusCode, ApiError), CookbookEventResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "ledger" / "cookbook" / "post-event")
      .in(jsonBody[CookbookEventReq])
      .errorOut(err)
      .out(jsonBody[CookbookEventResult])
      .summary("Idempotently post a domain event using the double-entry Ledger Posting Cookbook (Principal-only)")

  val syncOutboxEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), SyncOutboxResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "ledger" / "cookbook" / "sync-outbox")
      .errorOut(err)
      .out(jsonBody[SyncOutboxResult])
      .summary("Idempotently post eligible accounting outbox events into the GL (Principal-only)")

  val failuresEndpoint: Endpoint[String, Option[String], (StatusCode, ApiError), List[PostingFailureView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "ledger" / "posting-failures")
      .in(query[Option[String]]("status"))
      .errorOut(err)
      .out(jsonBody[List[PostingFailureView]])
      .summary("Reviewable queue of unsupported, unbalanced, or locked-period ledger events (Principal-only)")

  val resolveFailureEndpoint
      : Endpoint[String, (UUID, ResolveFailureReq), (StatusCode, ApiError), PostingFailureView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "ledger" / "posting-failures" / path[UUID]("id") / "resolve")
      .in(jsonBody[ResolveFailureReq])
      .errorOut(err)
      .out(jsonBody[PostingFailureView])
      .summary("Resolve or dismiss a ledger posting failure item (Principal-only)")

  val statementsEndpoint: Endpoint[String, StatementParams, (StatusCode, ApiError), TranslatedStatementPack, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "ledger" / "statements")
      .in(statementQueryIn)
      .errorOut(err)
      .out(jsonBody[TranslatedStatementPack])
      .summary("Multi-currency translated Balance Sheet, Income Statement, Net Worth & FX Rate Schedule")

  val statementsPdfEndpoint
      : Endpoint[String, StatementParams, (StatusCode, ApiError), (String, String, Array[Byte]), Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "ledger" / "statements" / "export.pdf")
      .in(statementQueryIn)
      .errorOut(err)
      .out(header[String](HeaderNames.ContentType))
      .out(header[String](HeaderNames.ContentDisposition))
      .out(byteArrayBody)
      .summary("Export accountant-readable Kanzen Statement Pack as PDF 1.4")

  val statementsCsvEndpoint
      : Endpoint[String, StatementParams, (StatusCode, ApiError), (String, String, Array[Byte]), Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "ledger" / "statements" / "export.csv")
      .in(statementQueryIn)
      .errorOut(err)
      .out(header[String](HeaderNames.ContentType))
      .out(header[String](HeaderNames.ContentDisposition))
      .out(byteArrayBody)
      .summary("Export accountant-readable Kanzen Statement Pack as CSV")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    accountEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: AccountReq) => createAccount(xa, p, r)),
    postEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: PostReq) => post(xa, p, r)),
    reverseEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => reverse(xa, p, id)),
    balanceEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => balance(xa, p, id)),
    registerEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => register(xa, p, id)),
    postCookbookEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CookbookEventReq) => postCookbookEvent(xa, p, r)),
    syncOutboxEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => syncOutboxToLedger(xa, p)),
    failuresEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (st: Option[String]) => listPostingFailures(xa, p, st)),
    resolveFailureEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => resolvePostingFailure(xa, p, id, r) }),
    statementsEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (q: StatementParams) => statements(xa, p, q)),
    statementsPdfEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (q: StatementParams) => exportStatementsPdf(xa, p, q)),
    statementsCsvEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (q: StatementParams) => exportStatementsCsv(xa, p, q))
  )

  val endpoints: List[AnyEndpoint] =
    List(
      accountEndpoint,
      postEndpoint,
      reverseEndpoint,
      balanceEndpoint,
      registerEndpoint,
      postCookbookEndpoint,
      syncOutboxEndpoint,
      failuresEndpoint,
      resolveFailureEndpoint,
      statementsEndpoint,
      statementsPdfEndpoint,
      statementsCsvEndpoint
    )
}
