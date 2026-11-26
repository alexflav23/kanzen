package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.bank.{
  BankAccount,
  BankAisProvider,
  BankConnection,
  BankFeed,
  BankNormalizer,
  BankProviderError,
  BankRepo,
  BankTx,
  GoCardlessBankProvider,
  GoCardlessCredentials,
  StubBankFeed,
  TxIn
}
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

import java.time.{Instant, LocalDate}
import java.util.UUID
import scala.util.Try

/** F12 / #13 — bank accounts, GoCardless AIS read-only connections, incremental sync, and mapped CSV preview/commit,
  * strictly tenant-scoped and audited via `MutationBoundary`. Kanzen NEVER moves money.
  */
object Bank {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class AccountView(id: UUID, name: String, currency: String, kind: Option[String])
  final case class TxView(
      id: UUID,
      providerTxId: Option[String],
      bookedOn: Option[LocalDate],
      amountMinor: Long,
      currency: String,
      direction: String,
      description: Option[String],
      merchant: Option[String],
      reconciliationState: String
  )
  final case class ImportResult(parsed: Int, inserted: Int)

  final case class ConnectionView(
      accountId: UUID,
      connected: Boolean,
      provider: Option[String],
      institutionId: Option[String],
      institutionName: Option[String],
      requisitionId: Option[String],
      consentUrl: Option[String],
      consentExpiresAt: Option[Instant],
      lastSyncedAt: Option[Instant],
      cursorDate: Option[LocalDate],
      status: String,
      lastError: Option[String]
  )

  final case class ConnectReq(institutionId: String, redirectUrl: Option[String] = None)

  final case class CsvPreviewReq(
      csv: String,
      mapping: BankNormalizer.CsvColumnMapping
  )

  final case class CsvPreviewResult(
      rows: List[BankNormalizer.CsvPreviewRow],
      validCount: Int,
      duplicateCount: Int,
      errorCount: Int
  )

  final case class CsvCommitRow(
      postedOn: LocalDate,
      description: String,
      merchant: Option[String] = None,
      signedAmountMinor: Option[Long] = None,
      amountMinor: Option[Long] = None,
      direction: Option[String] = None,
      currency: String,
      providerTxId: Option[String] = None
  )

  final case class CsvCommitReq(rows: List[CsvCommitRow])

  private def av(a: BankAccount): AccountView = AccountView(a.id, a.name, a.currency, a.kind)
  private def tv(t: BankTx): TxView =
    TxView(
      t.id,
      t.providerTxId,
      t.bookedOn,
      t.amountMinor,
      t.currency,
      t.direction,
      t.description,
      t.merchant,
      t.reconciliationState
    )

  private def cv(accountId: UUID, cOpt: Option[BankConnection], now: Instant): ConnectionView =
    cOpt match {
      case None =>
        ConnectionView(
          accountId = accountId,
          connected = false,
          provider = None,
          institutionId = None,
          institutionName = None,
          requisitionId = None,
          consentUrl = None,
          consentExpiresAt = None,
          lastSyncedAt = None,
          cursorDate = None,
          status = "disconnected",
          lastError = None
        )
      case Some(c) =>
        val effectiveStatus =
          if (c.status == "active" && c.consentExpiresAt.exists(_.isBefore(now))) "expired"
          else c.status
        ConnectionView(
          accountId = c.accountId,
          connected = effectiveStatus == "active",
          provider = Some(c.provider),
          institutionId = Some(c.institutionId),
          institutionName = c.institutionName,
          requisitionId = c.requisitionId,
          consentUrl = c.consentUrl,
          consentExpiresAt = c.consentExpiresAt,
          lastSyncedAt = c.lastSyncedAt,
          cursorDate = c.cursorDate,
          status = effectiveStatus,
          lastError = c.lastError
        )
    }

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to finance"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "No such account."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private def conflict(code: String, m: String): (StatusCode, ApiError) =
    (StatusCode.Conflict, ApiError(409, code, m))
  private def badGateway(m: String): (StatusCode, ApiError) =
    (StatusCode.BadGateway, ApiError(502, "provider_unavailable", m))

  def parseCsv(text: String): Either[String, List[TxIn]] = {
    val lines = text.split("\r?\n").toList.map(_.trim).filter(_.nonEmpty)
    val rows = lines match {
      case h :: t if h.toLowerCase.contains("provider_tx_id") || h.toLowerCase.contains("amount") => t
      case all => all
    }
    rows.traverse { line =>
      val c = line.split(",", -1).map(_.trim)
      if (c.length < 6) Left(s"bad row (need 6 columns): $line")
      else
        for {
          date <- Try(LocalDate.parse(c(1))).toEither.left.map(_ => s"bad date: ${c(1)}")
          amt <- Try(c(2).toLong).toEither.left.map(_ => s"bad amount: ${c(2)}")
        } yield TxIn(c(0), date, amt, c(3), c(4), c(5))
    }
  }

  def accounts(xa: Transactor[IO], p: Principal): IO[Out[List[AccountView]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("bank_account:view"))) (Left(forbidden): Out[List[AccountView]]).pure[ConnectionIO]
      else BankRepo.listAccounts(p.tenantId).map(as => Right(as.map(av)): Out[List[AccountView]])
    }
    tx.transact(xa)
  }

  def transactions(xa: Transactor[IO], p: Principal, accountId: UUID): IO[Out[List[TxView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exists <- BankRepo.accountExists(accountId, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("bank_account:view"))) (Left(forbidden): Out[List[TxView]]).pure[ConnectionIO]
        else if (!exists) (Left(notFound): Out[List[TxView]]).pure[ConnectionIO]
        else BankRepo.list(accountId, p.tenantId).map(ts => Right(ts.map(tv)): Out[List[TxView]])
    } yield res
    tx.transact(xa)
  }

  def connectionStatus(xa: Transactor[IO], p: Principal, accountId: UUID): IO[Out[ConnectionView]] =
    IO.realTimeInstant.flatMap { now =>
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        exists <- BankRepo.accountExists(accountId, p.tenantId)
        connOpt <-
          if (exists) BankRepo.getConnection(accountId, p.tenantId)
          else Option.empty[BankConnection].pure[ConnectionIO]
        _ <- connOpt
          .filter(c => c.status == "active" && c.consentExpiresAt.exists(_.isBefore(now)))
          .traverse_(c =>
            BankRepo.markConnectionStatus(c.accountId, p.tenantId, "expired", Some("AIS 90-day consent expired"))
          )
      } yield
        if (!authz.can(Actions.byKey("bank_account:view"))) Left(forbidden)
        else if (!exists) Left(notFound)
        else Right(cv(accountId, connOpt, now))
      tx.transact(xa)
    }

  def connect(
      xa: Transactor[IO],
      p: Principal,
      accountId: UUID,
      req: ConnectReq,
      provider: BankAisProvider = GoCardlessBankProvider.fromEnv(),
      encryptionSecret: String = GoCardlessBankProvider.encryptionSecretFromEnv
  ): IO[Out[ConnectionView]] = {
    val instId = req.institutionId.trim
    if (instId.isEmpty) IO.pure(Left(badReq("institutionId is required")))
    else {
      val pre = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        exists <- BankRepo.accountExists(accountId, p.tenantId)
      } yield (authz.can(Actions.byKey("bank_account:sync")), exists)

      pre.transact(xa).flatMap {
        case (false, _) =>
          MutationBoundary
            .deny[ApiError, ConnectionView](
              p,
              "bank.connect",
              "bank_account",
              Some(accountId),
              Json.obj("institutionId" -> instId.asJson),
              forbidden
            )
            .transact(xa)
        case (_, false) => IO.pure(Left(notFound))
        case (true, true) =>
          val redirect = req.redirectUrl.filter(_.trim.nonEmpty).getOrElse("http://localhost:23020/finance")
          provider.createRequisition(accountId, instId, redirect).flatMap {
            case Left(BankProviderError.ProviderUnavailable(msg)) => IO.pure(Left(badGateway(msg)))
            case Left(err) => IO.pure(Left(badReq(err.message)))
            case Right(consent) =>
              val sealedCreds =
                GoCardlessCredentials.seal(consent.credentials, encryptionSecret, p.tenantId, accountId)
              IO.realTimeInstant.flatMap { now =>
                MutationBoundary
                  .auditedResult(p, "bank.connect", "bank_account")(
                    BankRepo.upsertConnection(
                      tenantId = p.tenantId,
                      accountId = accountId,
                      provider = provider.providerName,
                      institutionId = consent.institutionId,
                      institutionName = Some(consent.institutionName),
                      requisitionId = consent.requisitionId,
                      encryptedCredentials = sealedCreds,
                      consentUrl = Some(consent.consentUrl),
                      consentExpiresAt = consent.consentExpiresAt,
                      createdBy = p.userId
                    )
                  )(
                    targetIdOf = _ => Some(accountId),
                    detailOf = c =>
                      Json.obj(
                        "provider" -> c.provider.asJson,
                        "institutionId" -> c.institutionId.asJson,
                        "requisitionId" -> c.requisitionId.asJson,
                        "consentExpiresAt" -> c.consentExpiresAt.map(_.toString).asJson
                      )
                  )
                  .transact(xa)
                  .map(c => Right(cv(accountId, Some(c), now)))
              }
          }
      }
    }
  }

  def disconnect(
      xa: Transactor[IO],
      p: Principal,
      accountId: UUID,
      provider: BankAisProvider = GoCardlessBankProvider.fromEnv(),
      encryptionSecret: String = GoCardlessBankProvider.encryptionSecretFromEnv
  ): IO[Out[ConnectionView]] = {
    val pre = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exists <- BankRepo.accountExists(accountId, p.tenantId)
      conn <-
        if (exists) BankRepo.getConnection(accountId, p.tenantId)
        else Option.empty[BankConnection].pure[ConnectionIO]
    } yield (authz.can(Actions.byKey("bank_account:sync")), exists, conn)

    pre.transact(xa).flatMap {
      case (false, _, _) =>
        MutationBoundary
          .deny[ApiError, ConnectionView](p, "bank.disconnect", "bank_account", Some(accountId), err = forbidden)
          .transact(xa)
      case (_, false, _) => IO.pure(Left(notFound))
      case (true, true, connOpt) =>
        val revokeUpstream: IO[Unit] = connOpt match {
          case Some(c) if c.status != "disconnected" =>
            (
              c.requisitionId,
              GoCardlessCredentials.open(c.encryptedCredentials, encryptionSecret, p.tenantId, accountId)
            ) match {
              case (Some(reqId), Right(creds)) => provider.revokeRequisition(reqId, creds).void
              case _ => IO.unit
            }
          case _ => IO.unit
        }
        val scrubbed = GoCardlessCredentials.seal(
          GoCardlessCredentials("revoked", None, "revoked"),
          encryptionSecret,
          p.tenantId,
          accountId
        )
        revokeUpstream *> IO.realTimeInstant.flatMap { now =>
          MutationBoundary
            .auditedResult(p, "bank.disconnect", "bank_account")(
              BankRepo.disconnectConnection(accountId, p.tenantId, scrubbed)
            )(
              targetIdOf = _ => Some(accountId),
              detailOf = updated =>
                Json.obj(
                  "status" -> "disconnected".asJson,
                  "hadConnection" -> updated.isDefined.asJson
                )
            )
            .transact(xa)
            .map(updated => Right(cv(accountId, updated, now)))
        }
    }
  }

  def importCsv(xa: Transactor[IO], p: Principal, accountId: UUID, csv: String): IO[Out[ImportResult]] =
    parseCsv(csv) match {
      case Left(err) => IO.pure(Left(badReq(err)))
      case Right(txs) =>
        val tx = for {
          authz <- Authz.forUser(p.userId, p.role, p.tenantId)
          exists <- BankRepo.accountExists(accountId, p.tenantId)
          res <-
            if (!authz.can(Actions.byKey("bank_account:sync")))
              MutationBoundary.deny[ApiError, ImportResult](
                p,
                "bank.import_csv",
                "bank_account",
                Some(accountId),
                err = forbidden
              )
            else if (!exists) (Left(notFound): Out[ImportResult]).pure[ConnectionIO]
            else
              MutationBoundary
                .auditedResult(p, "bank.import_csv", "bank_account")(
                  BankRepo.ingest(accountId, txs, p.tenantId).map(n => ImportResult(txs.size, n))
                )(
                  targetIdOf = _ => Some(accountId),
                  detailOf = r => Json.obj("parsed" -> r.parsed.asJson, "inserted" -> r.inserted.asJson)
                )
                .map(Right(_): Out[ImportResult])
        } yield res
        tx.transact(xa)
    }

  def previewCsv(
      xa: Transactor[IO],
      p: Principal,
      accountId: UUID,
      req: CsvPreviewReq
  ): IO[Out[CsvPreviewResult]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      acctOpt <- BankRepo.getAccount(accountId, p.tenantId)
      fps <-
        if (acctOpt.isDefined && authz.can(Actions.byKey("bank_account:sync")))
          BankRepo.existingFingerprints(accountId, p.tenantId)
        else (Set.empty[String], Set.empty[String]).pure[ConnectionIO]
    } yield {
      if (!authz.can(Actions.byKey("bank_account:sync"))) Left(forbidden)
      else
        acctOpt match {
          case None => Left(notFound)
          case Some(acct) =>
            BankNormalizer.previewMappedCsv(
              accountId = accountId,
              accountCurrency = acct.currency,
              csv = req.csv,
              mapping = req.mapping,
              existingDedupFingerprints = fps._1,
              existingContentFingerprints = fps._2
            ) match {
              case Left(err) => Left(badReq(err))
              case Right(rows) =>
                Right(
                  CsvPreviewResult(
                    rows = rows,
                    validCount = rows.count(_.status == "ready"),
                    duplicateCount = rows.count(_.status == "duplicate"),
                    errorCount = rows.count(_.status == "invalid")
                  )
                )
            }
        }
    }
    tx.transact(xa)
  }

  def commitCsv(
      xa: Transactor[IO],
      p: Principal,
      accountId: UUID,
      req: CsvCommitReq
  ): IO[Out[ImportResult]] = {
    val normalizedEither: Either[String, List[BankNormalizer.NormalizedTx]] =
      req.rows.traverse { row =>
        val signedEither: Either[String, Long] = row.signedAmountMinor match {
          case Some(s) => Right(s)
          case None =>
            row.amountMinor match {
              case Some(a) =>
                val isDebit = row.direction.exists(_.trim.equalsIgnoreCase("debit"))
                Right(if (isDebit) -math.abs(a) else math.abs(a))
              case None => Left("Row is missing signedAmountMinor / amountMinor")
            }
        }
        signedEither.flatMap(signed =>
          BankNormalizer.normalize(
            accountId = accountId,
            postedOn = row.postedOn,
            signedAmountMinor = signed,
            currency = row.currency,
            description = row.description,
            merchant = row.merchant,
            providerTxId = row.providerTxId
          )
        )
      }

    normalizedEither match {
      case Left(err) => IO.pure(Left(badReq(err)))
      case Right(ntxs) =>
        val tx = for {
          authz <- Authz.forUser(p.userId, p.role, p.tenantId)
          exists <- BankRepo.accountExists(accountId, p.tenantId)
          res <-
            if (!authz.can(Actions.byKey("bank_account:sync")))
              MutationBoundary.deny[ApiError, ImportResult](
                p,
                "bank.csv_commit",
                "bank_account",
                Some(accountId),
                err = forbidden
              )
            else if (!exists) (Left(notFound): Out[ImportResult]).pure[ConnectionIO]
            else
              MutationBoundary
                .auditedResult(p, "bank.csv_commit", "bank_account")(
                  BankRepo.ingestNormalized(accountId, ntxs, p.tenantId).map(n => ImportResult(ntxs.size, n))
                )(
                  targetIdOf = _ => Some(accountId),
                  detailOf = r => Json.obj("parsed" -> r.parsed.asJson, "inserted" -> r.inserted.asJson)
                )
                .map(Right(_): Out[ImportResult])
        } yield res
        tx.transact(xa)
    }
  }

  /** Legacy/direct `BankFeed` sync overload kept binary- & source-compatible for existing callers/tests. */
  def sync(xa: Transactor[IO], p: Principal, accountId: UUID, feed: BankFeed): IO[Out[ImportResult]] =
    syncWithProvider(
      xa,
      p,
      accountId,
      GoCardlessBankProvider.fromEnv(),
      GoCardlessBankProvider.encryptionSecretFromEnv,
      feed
    )

  def syncWithProvider(
      xa: Transactor[IO],
      p: Principal,
      accountId: UUID,
      aisProvider: BankAisProvider = GoCardlessBankProvider.fromEnv(),
      encryptionSecret: String = GoCardlessBankProvider.encryptionSecretFromEnv,
      fallbackFeed: BankFeed = StubBankFeed
  ): IO[Out[ImportResult]] = {
    val precheck = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exists <- BankRepo.accountExists(accountId, p.tenantId)
      connOpt <-
        if (exists) BankRepo.getConnection(accountId, p.tenantId)
        else Option.empty[BankConnection].pure[ConnectionIO]
    } yield (authz.can(Actions.byKey("bank_account:sync")), exists, connOpt)

    precheck.transact(xa).flatMap {
      case (false, _, _) =>
        MutationBoundary
          .deny[ApiError, ImportResult](
            p,
            "bank.sync",
            "bank_account",
            Some(accountId),
            err = forbidden
          )
          .transact(xa)
      case (_, false, _) => IO.pure(Left(notFound): Out[ImportResult])
      case (true, true, None) =>
        fallbackFeed.fetch(accountId, LocalDate.now().minusDays(60)).flatMap { txs =>
          MutationBoundary
            .auditedResult(p, "bank.sync", "bank_account")(
              BankRepo.ingest(accountId, txs, p.tenantId).map(n => ImportResult(txs.size, n))
            )(
              targetIdOf = _ => Some(accountId),
              detailOf = r =>
                Json.obj(
                  "provider" -> "stub".asJson,
                  "parsed" -> r.parsed.asJson,
                  "inserted" -> r.inserted.asJson
                )
            )
            .transact(xa)
            .map(Right(_): Out[ImportResult])
        }
      case (true, true, Some(conn)) =>
        IO.realTimeInstant.flatMap { now =>
          if (conn.status == "disconnected") {
            IO.pure(Left(conflict("disconnected", "Bank connection is disconnected. Connect the account first.")))
          } else if (conn.status == "expired" || conn.consentExpiresAt.exists(_.isBefore(now))) {
            BankRepo
              .markConnectionStatus(accountId, p.tenantId, "expired", Some("AIS consent expired — reconnect required"))
              .transact(xa) *>
              IO.pure(Left(conflict("consent_expired", "AIS 90-day consent has expired. Please reconnect.")))
          } else {
            val today = now.atZone(java.time.ZoneOffset.UTC).toLocalDate
            val since = conn.cursorDate.getOrElse(today.minusDays(90))
            GoCardlessCredentials.open(conn.encryptedCredentials, encryptionSecret, p.tenantId, accountId) match {
              case Left(decErr) =>
                BankRepo.markConnectionStatus(accountId, p.tenantId, "error", Some(decErr)).transact(xa) *>
                  IO.pure(Left(conflict("credential_error", "Stored AIS credentials could not be decrypted.")))
              case Right(creds) =>
                val reqId = conn.requisitionId.getOrElse(s"req-$accountId")
                aisProvider.fetchTransactions(accountId, reqId, creds, since).flatMap {
                  case Left(BankProviderError.ConsentExpired(msg)) =>
                    BankRepo.markConnectionStatus(accountId, p.tenantId, "expired", Some(msg)).transact(xa) *>
                      IO.pure(Left(conflict("consent_expired", msg)))
                  case Left(BankProviderError.ProviderUnavailable(msg)) =>
                    BankRepo.markConnectionStatus(accountId, p.tenantId, "error", Some(msg)).transact(xa) *>
                      IO.pure(Left(badGateway(msg)))
                  case Left(BankProviderError.InvalidPayload(msg)) =>
                    BankRepo.markConnectionStatus(accountId, p.tenantId, "error", Some(msg)).transact(xa) *>
                      IO.pure(Left(badGateway(msg)))
                  case Right(ntxs) =>
                    val newCursor = (today :: ntxs.map(_.postedOn)).max
                    MutationBoundary
                      .auditedResult(p, "bank.sync", "bank_account")(
                        for {
                          inserted <- BankRepo.ingestNormalized(accountId, ntxs, p.tenantId)
                          _ <- BankRepo.recordConnectionSynced(accountId, p.tenantId, now, newCursor)
                        } yield ImportResult(ntxs.size, inserted)
                      )(
                        targetIdOf = _ => Some(accountId),
                        detailOf = r =>
                          Json.obj(
                            "provider" -> conn.provider.asJson,
                            "since" -> since.toString.asJson,
                            "cursorDate" -> newCursor.toString.asJson,
                            "parsed" -> r.parsed.asJson,
                            "inserted" -> r.inserted.asJson
                          )
                      )
                      .transact(xa)
                      .map(Right(_): Out[ImportResult])
                }
            }
          }
        }
    }
  }

  private val err = statusCode.and(jsonBody[ApiError])

  val accountsEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[AccountView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "bank" / "accounts")
      .errorOut(err)
      .out(jsonBody[List[AccountView]])
      .summary("Bank accounts (finance read)")

  val transactionsEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), List[TxView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "bank" / "accounts" / path[UUID]("id") / "transactions")
      .errorOut(err)
      .out(jsonBody[List[TxView]])
      .summary("Transactions for an account")

  val connectionEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), ConnectionView, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "bank" / "accounts" / path[UUID]("id") / "connection")
      .errorOut(err)
      .out(jsonBody[ConnectionView])
      .summary("Inspect AIS bank connection status for an account (read-only)")

  val connectEndpoint: Endpoint[String, (UUID, ConnectReq), (StatusCode, ApiError), ConnectionView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "bank" / "accounts" / path[UUID]("id") / "connect")
      .in(jsonBody[ConnectReq])
      .errorOut(err)
      .out(jsonBody[ConnectionView])
      .summary("Connect or reconnect a GoCardless AIS bank feed (read-only consent; Manager+)")

  val disconnectEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), ConnectionView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "bank" / "accounts" / path[UUID]("id") / "disconnect")
      .errorOut(err)
      .out(jsonBody[ConnectionView])
      .summary("Disconnect an AIS bank feed and revoke consent (Manager+)")

  val importEndpoint: Endpoint[String, (UUID, String), (StatusCode, ApiError), ImportResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "bank" / "accounts" / path[UUID]("id") / "import")
      .in(stringBody)
      .errorOut(err)
      .out(jsonBody[ImportResult])
      .summary("Import transactions from CSV (idempotent; Manager+)")

  val csvPreviewEndpoint: Endpoint[String, (UUID, CsvPreviewReq), (StatusCode, ApiError), CsvPreviewResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "bank" / "accounts" / path[UUID]("id") / "csv" / "preview")
      .in(jsonBody[CsvPreviewReq])
      .errorOut(err)
      .out(jsonBody[CsvPreviewResult])
      .summary("Preview, validate, and deduplicate mapped CSV statement rows without committing")

  val csvCommitEndpoint: Endpoint[String, (UUID, CsvCommitReq), (StatusCode, ApiError), ImportResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "bank" / "accounts" / path[UUID]("id") / "csv" / "commit")
      .in(jsonBody[CsvCommitReq])
      .errorOut(err)
      .out(jsonBody[ImportResult])
      .summary("Commit validated/corrected CSV statement rows idempotently (Manager+)")

  val syncEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), ImportResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "bank" / "accounts" / path[UUID]("id") / "sync")
      .errorOut(err)
      .out(jsonBody[ImportResult])
      .summary("Pull transactions from the connected bank feed (AIS read-only; idempotent; Manager+)")

  def serverEndpoints(
      a: Auth,
      xa: Transactor[IO],
      aisProvider: BankAisProvider = GoCardlessBankProvider.fromEnv()
  ): List[ServerEndpoint[Any, IO]] = List(
    accountsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => accounts(xa, p)),
    transactionsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => transactions(xa, p, id)),
    connectionEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => connectionStatus(xa, p, id)),
    connectEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, req) => connect(xa, p, id, req, aisProvider) }),
    disconnectEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => disconnect(xa, p, id, aisProvider)),
    importEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, csv) => importCsv(xa, p, id, csv) }),
    csvPreviewEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, req) => previewCsv(xa, p, id, req) }),
    csvCommitEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, req) => commitCsv(xa, p, id, req) }),
    syncEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => syncWithProvider(xa, p, id, aisProvider))
  )

  val endpoints: List[AnyEndpoint] = List(
    accountsEndpoint,
    transactionsEndpoint,
    connectionEndpoint,
    connectEndpoint,
    disconnectEndpoint,
    importEndpoint,
    csvPreviewEndpoint,
    csvCommitEndpoint,
    syncEndpoint
  )
}
