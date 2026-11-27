package com.kanzen.finance

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.LocalDate
import java.util.UUID

/** F16 — only manually-paid bills are "markable"; auto bills settle externally (Kanzen never pays). */
object PayQueueService {
  def canMarkPaid(mode: String): Boolean = mode == "manual"
}

final case class PaymentMethod(id: UUID, displayName: String, last4: Option[String])
final case class BillPayment(id: UUID, mode: String, state: String)
final case class PaymentQueueItem(
    id: UUID,
    amountMinor: Long,
    currency: String,
    mode: String,
    state: String,
    billId: Option[UUID] = None,
    dueDate: Option[LocalDate] = None
)

object PaymentRepo {
  def createMethod(
      `type`: String,
      displayName: String,
      last4: Option[String],
      currency: Option[String],
      vaultRef: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[PaymentMethod] =
    sql"""insert into payment_methods (tenant_id, type, display_name, last4, currency, vault_ref)
          values ($tenantId, ${`type`}, $displayName, $last4, $currency, $vaultRef)
          returning id, display_name, last4""".query[PaymentMethod].unique

  def methodExists(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from payment_methods where id = $id and tenant_id = $tenantId and status = 'active')"
      .query[Boolean]
      .unique

  def schedule(
      billId: Option[UUID],
      methodId: Option[UUID],
      amountMinor: Long,
      currency: String,
      mode: String,
      tenantId: UUID = Tenant.DefaultId,
      dueDate: Option[LocalDate] = None
  ): ConnectionIO[BillPayment] =
    sql"""insert into bill_payments (tenant_id, bill_id, payment_method_id, due_date, amount_minor, currency, mode)
          values ($tenantId, $billId, $methodId, $dueDate, $amountMinor, $currency, $mode)
          returning id, mode, state""".query[BillPayment].unique

  /** Records reality for a MANUAL payment; auto payments cannot be marked paid (no money moved by us). */
  def markPaid(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update bill_payments set state = 'paid' where id = $id and tenant_id = $tenantId and mode = 'manual'".update.run

  def get(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[BillPayment]] =
    sql"select id, mode, state from bill_payments where id = $id and tenant_id = $tenantId".query[BillPayment].option

  def getBillId(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[UUID]] =
    sql"select bill_id from bill_payments where id = $id and tenant_id = $tenantId"
      .query[Option[UUID]]
      .option
      .map(_.flatten)

  def queue(tenantId: UUID): ConnectionIO[List[PaymentQueueItem]] =
    sql"select id, amount_minor, currency, mode, state, bill_id, due_date from bill_payments where tenant_id = $tenantId order by created_at desc"
      .query[PaymentQueueItem]
      .to[List]

  def queue: ConnectionIO[List[PaymentQueueItem]] = queue(Tenant.DefaultId)

  def listMethods(tenantId: UUID): ConnectionIO[List[PaymentMethod]] =
    sql"select id, display_name, last4 from payment_methods where tenant_id = $tenantId and status = 'active' order by display_name"
      .query[PaymentMethod]
      .to[List]

  def listMethods: ConnectionIO[List[PaymentMethod]] = listMethods(Tenant.DefaultId)
}
