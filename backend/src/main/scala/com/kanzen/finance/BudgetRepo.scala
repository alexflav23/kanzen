package com.kanzen.finance

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

/** A budget plus its computed actual spend (approved expenses in the period) + resolved property/category names. */
final case class BudgetRow(
    id: UUID,
    propertyId: Option[UUID],
    categoryId: Option[UUID],
    period: String,
    amountMinor: Long,
    currency: String,
    actualMinor: Long,
    propertyName: Option[String],
    categoryName: Option[String]
)

/** F17 / #19 — per-property/category budgets with budget-vs-actual. Actual = SUM(net approved expenses) in the current
  * period window matching the budget's property + category scope; same-currency (no FX). Explicit refund links reduce
  * net spend and internal transfers are never counted as spend.
  */
object BudgetRepo {
  private val PERIODS = Set("monthly", "quarterly", "annually")
  def validPeriod(p: String): Boolean = PERIODS.contains(p)

  /** All budgets in `tenantId` with their tenant-scoped net actuals (excluding internal transfers & subtracting
    * refunds).
    */
  def list(tenantId: UUID): ConnectionIO[List[BudgetRow]] =
    sql"""
      select b.id, b.property_id, b.category_id, b.period, b.amount_minor, b.currency,
        coalesce((
          select sum(
            greatest(
              e.amount_minor - coalesce((
                select sum(tl.amount_minor)
                from transaction_links tl
                where tl.tenant_id = $tenantId
                  and tl.link_kind = 'refund_reversal'
                  and tl.expense_id = e.id
                  and upper(tl.currency) = upper(e.currency)
              ), 0),
              0
            )
          )
          from expenses e
          where e.deleted_at is null and e.tenant_id = $tenantId
            and e.status = 'approved' and e.currency = b.currency
            and (b.property_id is null or e.property_id = b.property_id)
            and (b.category_id is null or e.category_id = b.category_id)
            and not exists (
              select 1
              from match_members mmExp
              join match_members mmTx
                on mmTx.match_id = mmExp.match_id
               and mmTx.tenant_id = $tenantId
               and mmTx.member_type = 'transaction'
              join bank_transactions bt
                on bt.id = mmTx.member_id
               and bt.tenant_id = $tenantId
               and bt.classification = 'internal_transfer'
              where mmExp.tenant_id = $tenantId
                and mmExp.member_type = 'expense'
                and mmExp.member_id = e.id
            )
            and coalesce(e.incurred_on, e.created_at::date) >= date_trunc(
              case b.period when 'annually' then 'year' when 'quarterly' then 'quarter' else 'month' end,
              current_date)::date
        ), 0) as actual_minor,
        p.name, c.name
      from budgets b
      left join properties p on p.id = b.property_id and p.tenant_id = $tenantId
      left join categories c on c.id = b.category_id and c.tenant_id = $tenantId
      where b.deleted_at is null and b.tenant_id = $tenantId
      order by b.created_at
    """.query[BudgetRow].to[List]

  def list: ConnectionIO[List[BudgetRow]] = list(Tenant.DefaultId)

  def create(
      ownerId: UUID,
      propertyId: Option[UUID],
      categoryId: Option[UUID],
      period: String,
      amountMinor: Long,
      currency: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into budgets (tenant_id, owner_id, property_id, category_id, period, amount_minor, currency)
          values ($tenantId, $ownerId, $propertyId, $categoryId, $period, $amountMinor, $currency)
          returning id""".query[UUID].unique

  def find(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[BudgetRow]] =
    list(tenantId).map(_.find(_.id == id))

  def softDelete(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update budgets set deleted_at = now() where id = $id and tenant_id = $tenantId and deleted_at is null".update.run
}
