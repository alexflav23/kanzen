package com.kanzen.bank

import cats.syntax.all._
import com.kanzen.fx.FxRepo
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.time.{Instant, LocalDate}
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

final case class BankConnection(
    id: UUID,
    tenantId: UUID,
    accountId: UUID,
    provider: String,
    institutionId: String,
    institutionName: Option[String],
    requisitionId: Option[String],
    encryptedCredentials: Json,
    consentUrl: Option[String],
    consentExpiresAt: Option[Instant],
    lastSyncedAt: Option[Instant],
    cursorDate: Option[LocalDate],
    status: String,
    lastError: Option[String],
    createdAt: Instant,
    updatedAt: Instant
)

/** F12 / #13 — bank accounts, GoCardless AIS connections, and idempotent transaction ingestion (dedup by provider tx id
  * AND unified SHA-256 fingerprint). AIS read-only: Kanzen records reality, it never moves money.
  */
object BankRepo {
  private val txCols =
    fr"id, provider_tx_id, booked_on, amount_minor, currency, direction, description, merchant, reconciliation_state"

  private val connCols =
    fr"""id, tenant_id, account_id, provider, institution_id, institution_name, requisition_id,
         encrypted_credentials, consent_url, consent_expires_at, last_synced_at, cursor_date,
         status, last_error, created_at, updated_at"""

  def createAccount(
      name: String,
      currency: String,
      kind: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[BankAccount] =
    sql"insert into financial_accounts (tenant_id, name, currency, kind) values ($tenantId, $name, $currency, $kind) returning id, name, currency, kind"
      .query[BankAccount]
      .unique

  def getAccount(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[BankAccount]] =
    sql"select id, name, currency, kind from financial_accounts where id = $id and tenant_id = $tenantId"
      .query[BankAccount]
      .option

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
        val norm = BankNormalizer.fromTxIn(accountId, t)
        FxRepo.toBaseOn(t.currency, t.bookedOn).flatMap { fxRate =>
          val fxAsOf = fxRate.map(_ => t.bookedOn)
          sql"""insert into bank_transactions (
                  tenant_id, account_id, provider_tx_id, booked_on, amount_minor, signed_amount_minor,
                  currency, direction, description, dedup_fingerprint, fx_rate_to_base, fx_as_of
                )
                select fa.tenant_id, fa.id, ${t.providerTxId}, ${t.bookedOn}, ${t.amountMinor}, ${norm.signedAmountMinor},
                       ${t.currency}, ${t.direction}, ${t.description}, ${norm.dedupFingerprint}, $fxRate, $fxAsOf
                from financial_accounts fa
                where fa.id = $accountId and fa.tenant_id = $tenantId
                on conflict do nothing""".update.run
        }
      }
      .map(_.sum)

  /** Ingest normalized transactions (shared by GoCardless AIS sync and CSV commit) idempotently. */
  def ingestNormalized(
      accountId: UUID,
      txs: List[BankNormalizer.NormalizedTx],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    txs
      .traverse { ntx =>
        FxRepo.toBaseOn(ntx.currency, ntx.postedOn).flatMap { fxRate =>
          val fxAsOf = fxRate.map(_ => ntx.postedOn)
          val providerId = ntx.providerTxId.getOrElse(s"fp:${ntx.dedupFingerprint}")
          sql"""insert into bank_transactions (
                  tenant_id, account_id, provider_tx_id, booked_on, amount_minor, signed_amount_minor,
                  currency, direction, description, merchant, dedup_fingerprint, fx_rate_to_base, fx_as_of
                )
                select fa.tenant_id, fa.id, $providerId, ${ntx.postedOn}, ${ntx.amountMinor}, ${ntx.signedAmountMinor},
                       ${ntx.currency}, ${ntx.direction}, ${ntx.description}, ${ntx.merchant},
                       ${ntx.dedupFingerprint}, $fxRate, $fxAsOf
                from financial_accounts fa
                where fa.id = $accountId and fa.tenant_id = $tenantId
                on conflict do nothing""".update.run
        }
      }
      .map(_.sum)

  /** Existing `(dedupFingerprints, contentFingerprints)` for `accountId` in `tenantId`, used by CSV preview dedup. */
  def existingFingerprints(accountId: UUID, tenantId: UUID): ConnectionIO[(Set[String], Set[String])] =
    sql"""select booked_on, coalesce(signed_amount_minor, case when direction = 'debit' then -abs(amount_minor) else abs(amount_minor) end),
                 currency, coalesce(description, ''), dedup_fingerprint, provider_tx_id
          from bank_transactions
          where account_id = $accountId and tenant_id = $tenantId"""
      .query[(Option[LocalDate], Long, String, String, Option[String], Option[String])]
      .to[List]
      .map { rows =>
        val dedupSet = rows.flatMap { case (dOpt, signed, ccy, desc, fpOpt, pidOpt) =>
          fpOpt.orElse(
            dOpt.map(d =>
              BankNormalizer.computeFingerprint(
                accountId,
                d,
                signed,
                ccy,
                BankNormalizer.normalizeDescription(desc),
                pidOpt
              )
            )
          )
        }.toSet
        val contentSet = rows.flatMap { case (dOpt, signed, ccy, desc, _, _) =>
          dOpt.map(d =>
            BankNormalizer.computeContentFingerprint(
              accountId,
              d,
              signed,
              ccy,
              BankNormalizer.normalizeDescription(desc)
            )
          )
        }.toSet
        (dedupSet, contentSet)
      }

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

  def upsertConnection(
      tenantId: UUID,
      accountId: UUID,
      provider: String,
      institutionId: String,
      institutionName: Option[String],
      requisitionId: String,
      encryptedCredentials: Json,
      consentUrl: Option[String],
      consentExpiresAt: Instant,
      createdBy: UUID
  ): ConnectionIO[BankConnection] =
    (fr"""insert into bank_connections (
            tenant_id, account_id, provider, institution_id, institution_name, requisition_id,
            encrypted_credentials, consent_url, consent_expires_at, status, last_error, created_by, updated_at
          )
          values (
            $tenantId, $accountId, $provider, $institutionId, $institutionName, $requisitionId,
            $encryptedCredentials, $consentUrl, $consentExpiresAt, 'active', null, $createdBy, now()
          )
          on conflict (tenant_id, account_id) do update set
            provider = excluded.provider,
            institution_id = excluded.institution_id,
            institution_name = excluded.institution_name,
            requisition_id = excluded.requisition_id,
            encrypted_credentials = excluded.encrypted_credentials,
            consent_url = excluded.consent_url,
            consent_expires_at = excluded.consent_expires_at,
            status = 'active',
            last_error = null,
            updated_at = now()
          returning""" ++ connCols).query[BankConnection].unique

  def getConnection(accountId: UUID, tenantId: UUID): ConnectionIO[Option[BankConnection]] =
    (fr"select" ++ connCols ++ fr"from bank_connections where account_id = $accountId and tenant_id = $tenantId")
      .query[BankConnection]
      .option

  def recordConnectionSynced(
      accountId: UUID,
      tenantId: UUID,
      syncedAt: Instant,
      cursorDate: LocalDate
  ): ConnectionIO[Int] =
    sql"""update bank_connections
          set last_synced_at = $syncedAt,
              cursor_date = greatest(coalesce(cursor_date, $cursorDate), $cursorDate),
              status = 'active',
              last_error = null,
              updated_at = now()
          where account_id = $accountId and tenant_id = $tenantId""".update.run

  def markConnectionStatus(
      accountId: UUID,
      tenantId: UUID,
      status: String,
      lastError: Option[String]
  ): ConnectionIO[Int] =
    sql"""update bank_connections
          set status = $status,
              last_error = $lastError,
              updated_at = now()
          where account_id = $accountId and tenant_id = $tenantId""".update.run

  def disconnectConnection(
      accountId: UUID,
      tenantId: UUID,
      scrubbedCredentials: Json
  ): ConnectionIO[Option[BankConnection]] =
    (fr"""update bank_connections
          set status = 'disconnected',
              encrypted_credentials = $scrubbedCredentials,
              consent_url = null,
              last_error = null,
              updated_at = now()
          where account_id = $accountId and tenant_id = $tenantId
          returning""" ++ connCols).query[BankConnection].option
}
