package com.kanzen.insights

import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

/** F29 — tenant-scoped aggregate reporting (native-currency; cross-currency rollups via F37). */
object InsightsRepo {
  private val DefaultTenant = com.kanzen.tenant.Tenant.DefaultId

  def totalMarketValueMinor(tenantId: UUID): ConnectionIO[Long] =
    sql"""select coalesce(sum(v.amount_minor), 0) from (
            select distinct on (asset_id) asset_id, amount_minor
            from asset_valuation_snapshots where kind = 'market' and tenant_id = $tenantId
            order by asset_id, valued_at desc, created_at desc
          ) v""".query[Long].unique
  def totalMarketValueMinor: ConnectionIO[Long] = totalMarketValueMinor(DefaultTenant)

  def totalApprovedExpensesMinor(tenantId: UUID): ConnectionIO[Long] =
    sql"select coalesce(sum(amount_minor), 0) from expenses where status = 'approved' and tenant_id = $tenantId"
      .query[Long]
      .unique
  def totalApprovedExpensesMinor: ConnectionIO[Long] = totalApprovedExpensesMinor(DefaultTenant)

  def assetTotal(tenantId: UUID): ConnectionIO[Long] =
    sql"select count(*) from assets where deleted_at is null and tenant_id = $tenantId".query[Long].unique
  def assetTotal: ConnectionIO[Long] = assetTotal(DefaultTenant)

  def lifetimeSpendMinor(tenantId: UUID): ConnectionIO[Long] =
    sql"""select coalesce((select sum(acquisition_cost_minor) from assets where deleted_at is null and tenant_id = $tenantId), 0)
          + coalesce((select sum(cost_minor) from asset_events where tenant_id = $tenantId), 0)""".query[Long].unique
  def lifetimeSpendMinor: ConnectionIO[Long] = lifetimeSpendMinor(DefaultTenant)

  def valueByCategory(tenantId: UUID): ConnectionIO[List[(String, Long)]] =
    sql"""select c.name, coalesce(sum(a.acquisition_cost_minor), 0)
          from assets a join categories c on c.id = a.category_id
          where a.deleted_at is null and a.tenant_id = $tenantId and a.acquisition_cost_minor is not null
          group by c.name having coalesce(sum(a.acquisition_cost_minor), 0) > 0
          order by 2 desc""".query[(String, Long)].to[List]
  def valueByCategory: ConnectionIO[List[(String, Long)]] = valueByCategory(DefaultTenant)

  def topAssets(
      limit: Int,
      tenantId: UUID = DefaultTenant
  ): ConnectionIO[List[(String, Option[String], Long)]] =
    sql"""select title, maker, coalesce(acquisition_cost_minor, 0)
          from assets where deleted_at is null and tenant_id = $tenantId and acquisition_cost_minor is not null
          order by acquisition_cost_minor desc limit $limit""".query[(String, Option[String], Long)].to[List]

  def spendByMonth(tenantId: UUID): ConnectionIO[List[(String, String, Long)]] =
    sql"""select to_char(date_trunc('month', coalesce(incurred_on, created_at::date)), 'YYYY-MM') as m,
                 currency, coalesce(sum(amount_minor), 0)
          from expenses
          where status = 'approved' and tenant_id = $tenantId
            and coalesce(incurred_on, created_at::date) >= date_trunc('month', current_date) - interval '11 months'
          group by m, currency order by m""".query[(String, String, Long)].to[List]
  def spendByMonth: ConnectionIO[List[(String, String, Long)]] = spendByMonth(DefaultTenant)
}
