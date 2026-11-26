package com.kanzen.bank

import cats.syntax.all._
import com.kanzen.fx.FxRepo
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.LocalDate
import java.util.UUID

final case class BankAccount(id: UUID, name: String, currency: String, kind: Option[String])
final case class BankTx(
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
final case class TxIn(
    providerTxId: String,
    bookedOn: LocalDate,
    amountMinor: Long,
    currency: String,
    direction: String,
    description: String
)

/** F12 — bank accounts + idempotent transaction ingestion (dedup by provider tx id). AIS read-only: Kanzen records
  * reality, it never moves money.
  */
object BankRepo {
  private val txCols =
    fr"id, provider_tx_id, booked_on, amount_minor, currency, direction, description, merchant, reconciliation_state"

  def createAccount(
      name: String,
      currency: String,
      kind: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[BankAccount] =
    sql"insert into financial_accounts (tenant_id, name, currency, kind) values ($tenantId, $name, $currency, $kind) returning id, name, currency, kind"
      .query[BankAccount]
      .unique

  def listAccounts(tenantId: UUID): ConnectionIO[List[BankAccount]] =
    sql"select id, name, currency, kind from financial_accounts where tenant_id = $tenantId order by name"
      .query[BankAccount]
      .to[List]

  def listAccounts: ConnectionIO[List[BankAccount]] = listAccounts(Tenant.DefaultId)

  def accountExists(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from financial_accounts where id = $id and tenant_id = $tenantId)".query[Boolean].unique

  /** Ingest a batch into `accountId` within `tenantId`; returns the number of NEW rows. */
  def ingest(accountId: UUID, txs: List[TxIn], tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    txs
      .traverse { t =>
        FxRepo.toBaseOn(t.currency, t.bookedOn).flatMap { fxRate =>
          val fxAsOf = fxRate.map(_ => t.bookedOn)
          sql"""insert into bank_transactions (tenant_id, account_id, provider_tx_id, booked_on, amount_minor, currency, direction, description, fx_rate_to_base, fx_as_of)
                select fa.tenant_id, fa.id, ${t.providerTxId}, ${t.bookedOn}, ${t.amountMinor}, ${t.currency}, ${t.direction}, ${t.description}, $fxRate, $fxAsOf
                from financial_accounts fa
                where fa.id = $accountId and fa.tenant_id = $tenantId
                on conflict (account_id, provider_tx_id) do nothing""".update.run
        }
      }
      .map(_.sum)

  /** The captured rate-to-base + as-of for a transaction within `tenantId`. */
  def fxOf(txId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[(Option[Double], Option[LocalDate])]] =
    sql"select fx_rate_to_base, fx_as_of from bank_transactions where id = $txId and tenant_id = $tenantId"
      .query[(Option[Double], Option[LocalDate])]
      .option

  def list(accountId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[BankTx]] =
    (fr"select" ++ txCols ++ fr"from bank_transactions where account_id = $accountId and tenant_id = $tenantId order by booked_on desc")
      .query[BankTx]
      .to[List]

  def findTx(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[BankTx]] =
    (fr"select" ++ txCols ++ fr"from bank_transactions where id = $id and tenant_id = $tenantId").query[BankTx].option

  def unmatched(accountId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[BankTx]] =
    (fr"select" ++ txCols ++ fr"from bank_transactions where account_id = $accountId and tenant_id = $tenantId and reconciliation_state = 'unmatched' order by booked_on desc")
      .query[BankTx]
      .to[List]
}
