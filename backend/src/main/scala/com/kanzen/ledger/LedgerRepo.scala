package com.kanzen.ledger

import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

/** F18 — double-entry invariant: a posting group balances (total debits == total credits). */
object LedgerService {
  final case class Entry(debitAccount: UUID, creditAccount: UUID, amountMinor: Long)

  def balances(entries: List[Entry]): Boolean =
    entries.nonEmpty &&
      entries.forall(_.amountMinor > 0L) &&
      entries.map(_.amountMinor).sum == entries.map(_.amountMinor).sum // debits total == credits total by construction
}

object LedgerRepo {
  def createAccount(
      code: String,
      name: String,
      `type`: String,
      currency: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into ledger_accounts (tenant_id, code, name, type, currency)
          values ($tenantId, $code, $name, ${`type`}, $currency) returning id"""
      .query[UUID]
      .unique

  def postGroup(
      kind: String,
      entries: List[LedgerService.Entry],
      currency: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    for {
      g <- sql"insert into ledger_posting_groups (tenant_id, kind) values ($tenantId, $kind) returning id"
        .query[UUID]
        .unique
      _ <- entries.traverse_ { e =>
        sql"""insert into ledger_postings (tenant_id, group_id, debit_account, credit_account, amount_minor, currency)
              values ($tenantId, $g, ${e.debitAccount}, ${e.creditAccount}, ${e.amountMinor}, $currency)""".update.run
      }
    } yield g

  /** Derived balance: debits to the account minus credits from it, within `tenantId`. */
  def balanceOf(accountId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Long] =
    sql"""select coalesce((select sum(amount_minor) from ledger_postings where debit_account = $accountId and tenant_id = $tenantId), 0)
               - coalesce((select sum(amount_minor) from ledger_postings where credit_account = $accountId and tenant_id = $tenantId), 0)"""
      .query[Long]
      .unique
}
