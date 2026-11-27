package com.kanzen.ledger

import cats.data.NonEmptyList
import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.time.{Instant, LocalDate}
import java.util.UUID

final case class GlAccount(
    id: UUID,
    code: String,
    name: String,
    accountType: String,
    currency: String,
    entityId: Option[UUID] = None,
    subkind: Option[String] = None
)

final case class RegisterRow(
    transactionId: UUID,
    kind: String,
    description: Option[String],
    occurredOn: LocalDate,
    amountMinor: Long,
    memo: Option[String]
)

final case class GlSplitRecord(
    accountId: UUID,
    amountMinor: Long,
    valueMinor: Long,
    fxRate: Option[Double],
    memo: Option[String],
    interEntityCounterpartyId: Option[UUID]
)

final case class LedgerPostingFailure(
    id: UUID,
    tenantId: UUID,
    ownerId: Option[UUID],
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

/** F18 / ADR-001 — the double-entry invariant: a transaction's signed splits must sum to zero, with at least two splits
  * and at least one non-zero amount. Balanced-or-rejected. For multi-currency transactions, every currency bucket must
  * also sum to zero independently via explicit `Trading:<CCY>` splits ([[TradingAccountHelper]]).
  */
object GeneralLedger {
  def balanced(amounts: List[Long]): Boolean =
    amounts.size >= 2 && amounts.sum == 0L && amounts.exists(_ != 0L)

  def balancedPerCurrency(splitsByCurrency: List[(String, Long)]): Boolean =
    splitsByCurrency.size >= 2 &&
      splitsByCurrency.exists(_._2 != 0L) &&
      splitsByCurrency.groupBy(_._1.trim.toUpperCase).forall { case (_, rows) =>
        rows.map(_._2).sum == 0L
      }
}

object GlRepo {
  private val accountCols = fr"id, code, name, type, currency, entity_id, subkind"
  private val failureCols =
    fr"""id, tenant_id, owner_id, source_event_id, idempotency_key, event_type, event_payload,
         reason, status, resolution_note, resolved_by, resolved_at, created_at"""

  def createAccount(
      ownerId: UUID,
      code: String,
      name: String,
      accountType: String,
      currency: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[GlAccount] =
    (fr"""insert into gl_accounts (tenant_id, owner_id, code, name, type, currency)
          values ($tenantId, $ownerId, $code, $name, $accountType, $currency)
          returning""" ++ accountCols).query[GlAccount].unique

  def ensureAccount(
      ownerId: UUID,
      entityId: Option[UUID],
      code: String,
      name: String,
      accountType: String,
      currency: String,
      subkind: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[GlAccount] = {
    val ccy = currency.trim.toUpperCase
    val findExisting =
      (fr"select" ++ accountCols ++ fr"from gl_accounts where tenant_id = $tenantId and code = $code")
        .query[GlAccount]
        .option
    findExisting.flatMap {
      case Some(existing) => existing.pure[ConnectionIO]
      case None =>
        (fr"""insert into gl_accounts (tenant_id, owner_id, entity_id, code, name, type, currency, subkind)
              values ($tenantId, $ownerId, $entityId, $code, $name, $accountType, $ccy, $subkind)
              on conflict (tenant_id, code) do update set name = gl_accounts.name
              returning""" ++ accountCols).query[GlAccount].unique
    }
  }

  def findAccount(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[GlAccount]] =
    (fr"select" ++ accountCols ++ fr"from gl_accounts where id = $id and tenant_id = $tenantId")
      .query[GlAccount]
      .option

  def findAccounts(ids: List[UUID], tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[GlAccount]] =
    NonEmptyList.fromList(ids.distinct) match {
      case None => List.empty[GlAccount].pure[ConnectionIO]
      case Some(nel) =>
        (fr"select" ++ accountCols ++ fr"from gl_accounts where tenant_id = $tenantId and" ++ Fragments.in(
          fr"id",
          nel
        )).query[GlAccount].to[List]
    }

  def accountExists(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from gl_accounts where id = $id and tenant_id = $tenantId)".query[Boolean].unique

  /** Check if `occurredOn` falls on or before an active accounting period lock (`#21`) for the tenant or any affected
    * entity. Returns `Some(periodEndDate)` when locked, `None` when open.
    */
  def activePeriodLockOn(
      tenantId: UUID,
      entityIds: Set[UUID],
      occurredOn: LocalDate
  ): ConnectionIO[Option[LocalDate]] =
    NonEmptyList.fromList(entityIds.toList) match {
      case None =>
        sql"""select max(period_end_date)
              from accounting_period_locks
              where tenant_id = $tenantId
                and status = 'locked'
                and entity_id is null
                and period_end_date >= $occurredOn"""
          .query[Option[LocalDate]]
          .unique
      case Some(nel) =>
        (fr"""select max(period_end_date)
              from accounting_period_locks
              where tenant_id = $tenantId
                and status = 'locked'
                and period_end_date >= $occurredOn
                and (entity_id is null or""" ++ Fragments.in(fr"entity_id", nel) ++ fr")")
          .query[Option[LocalDate]]
          .unique
    }

  def findTransactionByIdempotency(
      tenantId: UUID,
      idempotencyKey: Option[String],
      sourceEventId: Option[UUID]
  ): ConnectionIO[Option[UUID]] = {
    val byKey = idempotencyKey.map(_.trim).filter(_.nonEmpty) match {
      case Some(k) =>
        sql"select id from gl_transactions where tenant_id = $tenantId and idempotency_key = $k limit 1"
          .query[UUID]
          .option
      case None => Option.empty[UUID].pure[ConnectionIO]
    }
    byKey.flatMap {
      case some @ Some(_) => (some: Option[UUID]).pure[ConnectionIO]
      case None =>
        sourceEventId match {
          case Some(seId) =>
            sql"select id from gl_transactions where tenant_id = $tenantId and source_event_id = $seId limit 1"
              .query[UUID]
              .option
          case None => Option.empty[UUID].pure[ConnectionIO]
        }
    }
  }

  def insertTransaction(
      ownerId: UUID,
      kind: String,
      description: Option[String],
      occurredOn: LocalDate,
      reverses: Option[UUID],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    insertTransactionFull(
      ownerId = ownerId,
      entityId = None,
      kind = kind,
      description = description,
      occurredOn = occurredOn,
      reverses = reverses,
      sourceEventId = None,
      idempotencyKey = None,
      transactionCurrency = "GBP",
      tenantId = tenantId
    )

  def insertTransactionFull(
      ownerId: UUID,
      entityId: Option[UUID],
      kind: String,
      description: Option[String],
      occurredOn: LocalDate,
      reverses: Option[UUID],
      sourceEventId: Option[UUID],
      idempotencyKey: Option[String],
      transactionCurrency: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into gl_transactions (
            tenant_id, owner_id, entity_id, kind, description, occurred_on,
            reverses_transaction_id, source_event_id, idempotency_key, transaction_currency
          )
          values (
            $tenantId, $ownerId, $entityId, $kind, $description, $occurredOn,
            $reverses, $sourceEventId, ${idempotencyKey
        .map(_.trim)
        .filter(_.nonEmpty)}, ${transactionCurrency.trim.toUpperCase}
          )
          returning id""".query[UUID].unique

  def insertSplit(
      txnId: UUID,
      accountId: UUID,
      amountMinor: Long,
      memo: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    insertSplitFull(
      txnId = txnId,
      accountId = accountId,
      amountMinor = amountMinor,
      valueMinor = amountMinor,
      fxRate = None,
      memo = memo,
      interEntityCounterpartyId = None,
      tenantId = tenantId
    )

  def insertSplitFull(
      txnId: UUID,
      accountId: UUID,
      amountMinor: Long,
      valueMinor: Long,
      fxRate: Option[Double],
      memo: Option[String],
      interEntityCounterpartyId: Option[UUID],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""insert into gl_splits (
            tenant_id, transaction_id, account_id, amount_minor, value_minor,
            fx_rate, memo, inter_entity_counterparty_id
          )
          values (
            $tenantId, $txnId, $accountId, $amountMinor, $valueMinor,
            $fxRate, $memo, $interEntityCounterpartyId
          )""".update.run

  /** Derived balance = sum of the account's signed splits within `tenantId`. */
  def balanceOf(accountId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Long] =
    sql"select coalesce(sum(amount_minor), 0) from gl_splits where account_id = $accountId and tenant_id = $tenantId"
      .query[Long]
      .unique

  def splitsOf(
      transactionId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[(UUID, Long, Option[String])]] =
    sql"select account_id, amount_minor, memo from gl_splits where transaction_id = $transactionId and tenant_id = $tenantId"
      .query[(UUID, Long, Option[String])]
      .to[List]

  def splitsFullOf(
      transactionId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[GlSplitRecord]] =
    sql"""select account_id, amount_minor, coalesce(value_minor, amount_minor), fx_rate, memo, inter_entity_counterparty_id
          from gl_splits
          where transaction_id = $transactionId and tenant_id = $tenantId"""
      .query[GlSplitRecord]
      .to[List]

  def transactionHeader(
      id: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Option[(Option[UUID], LocalDate, String)]] =
    sql"select entity_id, occurred_on, transaction_currency from gl_transactions where id = $id and tenant_id = $tenantId"
      .query[(Option[UUID], LocalDate, String)]
      .option

  def transactionExists(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from gl_transactions where id = $id and tenant_id = $tenantId)".query[Boolean].unique

  /** The account register — every split touching the account within `tenantId`, newest first. */
  def register(accountId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[RegisterRow]] =
    sql"""select t.id, t.kind, t.description, t.occurred_on, s.amount_minor, s.memo
          from gl_splits s join gl_transactions t on t.id = s.transaction_id
          where s.account_id = $accountId and s.tenant_id = $tenantId and t.tenant_id = $tenantId
          order by t.occurred_on desc, t.created_at desc""".query[RegisterRow].to[List]

  def recordPostingFailure(
      tenantId: UUID,
      ownerId: Option[UUID],
      sourceEventId: Option[UUID],
      idempotencyKey: Option[String],
      eventType: String,
      eventPayload: Json,
      reason: String
  ): ConnectionIO[LedgerPostingFailure] = {
    val cleanIdem = idempotencyKey.map(_.trim).filter(_.nonEmpty)
    val existingQ: ConnectionIO[Option[LedgerPostingFailure]] = cleanIdem match {
      case Some(k) =>
        (fr"select" ++ failureCols ++ fr"""from ledger_posting_failures
              where tenant_id = $tenantId and idempotency_key = $k and status = 'needs_review' limit 1""")
          .query[LedgerPostingFailure]
          .option
      case None => Option.empty[LedgerPostingFailure].pure[ConnectionIO]
    }
    existingQ.flatMap {
      case Some(existing) => existing.pure[ConnectionIO]
      case None =>
        (fr"""insert into ledger_posting_failures (
                tenant_id, owner_id, source_event_id, idempotency_key, event_type, event_payload, reason, status
              )
              values ($tenantId, $ownerId, $sourceEventId, $cleanIdem, $eventType, $eventPayload, $reason, 'needs_review')
              returning""" ++ failureCols).query[LedgerPostingFailure].unique
    }
  }

  def listPostingFailures(
      tenantId: UUID,
      statusOpt: Option[String] = None
  ): ConnectionIO[List[LedgerPostingFailure]] = {
    val statusCond = statusOpt.map(_.trim).filter(_.nonEmpty).fold(Fragment.empty)(st => fr"and status = $st")
    (fr"select" ++ failureCols ++ fr"from ledger_posting_failures where tenant_id = $tenantId" ++ statusCond ++
      fr"order by created_at desc")
      .query[LedgerPostingFailure]
      .to[List]
  }

  def resolvePostingFailure(
      id: UUID,
      tenantId: UUID,
      status: String,
      note: Option[String],
      resolvedBy: UUID
  ): ConnectionIO[Option[LedgerPostingFailure]] =
    (fr"""update ledger_posting_failures
          set status = $status,
              resolution_note = $note,
              resolved_by = $resolvedBy,
              resolved_at = now()
          where id = $id and tenant_id = $tenantId
          returning""" ++ failureCols).query[LedgerPostingFailure].option
}
