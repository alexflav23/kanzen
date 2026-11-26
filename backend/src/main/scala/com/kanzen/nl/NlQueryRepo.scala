package com.kanzen.nl

import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.LocalDate
import java.util.UUID

/** F32 — READ-ONLY execution of a translated NL intent, strictly scoped to the caller's tenant. */
object NlQueryRepo {
  private val DefaultTenant = com.kanzen.tenant.Tenant.DefaultId

  private def kwFilter(kw: Option[String]): Fragment =
    kw.map(k =>
      fr"and (title ilike ${"%" + k + "%"} or maker ilike ${"%" + k + "%"} or vertical ilike ${"%" + k + "%"})"
    ).getOrElse(Fragment.empty)

  def countAssets(kw: Option[String], tenantId: UUID = DefaultTenant): ConnectionIO[Long] =
    (fr"select count(*) from assets where deleted_at is null and tenant_id = $tenantId" ++ kwFilter(kw))
      .query[Long]
      .unique

  def listAssets(
      kw: Option[String],
      tenantId: UUID = DefaultTenant
  ): ConnectionIO[List[(String, Option[String], Option[String])]] = {
    val cat = kw
      .map(k =>
        fr"and (c.name ilike ${"%" + k + "%"} or a.title ilike ${"%" + k + "%"} or a.maker ilike ${"%" + k + "%"} or a.vertical ilike ${"%" + k + "%"})"
      )
      .getOrElse(Fragment.empty)
    (fr"""select a.title, a.maker, c.name
          from assets a left join categories c on c.id = a.category_id and c.tenant_id = $tenantId
          where a.deleted_at is null and a.tenant_id = $tenantId""" ++ cat ++ fr"order by c.name nulls last, a.title limit 40")
      .query[(String, Option[String], Option[String])]
      .to[List]
  }

  def lastPurchase(
      kw: Option[String],
      tenantId: UUID = DefaultTenant
  ): ConnectionIO[Option[(String, Option[LocalDate])]] =
    (fr"select title, acquisition_date from assets where deleted_at is null and tenant_id = $tenantId" ++ kwFilter(
      Some(kw.getOrElse(""))
    ) ++ fr"and acquisition_date is not null order by acquisition_date desc limit 1")
      .query[(String, Option[LocalDate])]
      .option

  def whereIs(
      kw: String,
      tenantId: UUID = DefaultTenant
  ): ConnectionIO[Option[(String, Option[String], Option[String])]] =
    sql"""select a.title, p.name, l.name
          from assets a
          left join locations l on l.id = a.location_id and l.tenant_id = $tenantId
          left join properties p on p.id = l.property_id and p.tenant_id = $tenantId
          where a.deleted_at is null and a.tenant_id = $tenantId and (a.title ilike ${"%" + kw + "%"} or a.maker ilike ${"%" + kw + "%"})
          order by a.created_at desc limit 1""".query[(String, Option[String], Option[String])].option

  def categoryValue(kw: String, tenantId: UUID = DefaultTenant): ConnectionIO[(Long, Long)] =
    sql"""select coalesce(sum(a.acquisition_cost_minor), 0), count(*)
          from assets a left join categories c on c.id = a.category_id and c.tenant_id = $tenantId
          where a.deleted_at is null and a.tenant_id = $tenantId and a.acquisition_cost_minor is not null
            and (c.name ilike ${"%" + kw + "%"} or a.title ilike ${"%" + kw + "%"} or a.maker ilike ${"%" + kw + "%"})"""
      .query[(Long, Long)]
      .unique

  def valueByCategory(tenantId: UUID): ConnectionIO[List[(String, Long)]] =
    sql"""select c.name, coalesce(sum(a.acquisition_cost_minor), 0)
          from assets a join categories c on c.id = a.category_id and c.tenant_id = $tenantId
          where a.deleted_at is null and a.tenant_id = $tenantId and a.acquisition_cost_minor is not null
          group by c.name having coalesce(sum(a.acquisition_cost_minor), 0) > 0
          order by 2 desc limit 5""".query[(String, Long)].to[List]
  def valueByCategory: ConnectionIO[List[(String, Long)]] = valueByCategory(DefaultTenant)

  def spendTotal(
      category: Option[String],
      monthsBack: Int,
      tenantId: UUID = DefaultTenant
  ): ConnectionIO[(Long, Long)] = {
    val catCond = category
      .map(c =>
        fr"and exists (select 1 from categories c where c.id = e.category_id and c.tenant_id = $tenantId and c.name ilike ${"%" + c + "%"})"
      )
      .getOrElse(Fragment.empty)
    (fr"""select coalesce(sum(e.amount_minor), 0), count(*) from expenses e
          where e.deleted_at is null and e.tenant_id = $tenantId and e.status = 'approved' and e.currency = 'GBP'
            and coalesce(e.incurred_on, e.created_at::date) >= current_date - make_interval(months => $monthsBack)""" ++ catCond)
      .query[(Long, Long)]
      .unique
  }

  def dueSoonCount(daysAhead: Int, tenantId: UUID = DefaultTenant): ConnectionIO[(Long, Long)] =
    sql"""select
            (select count(*) from tasks where tenant_id = $tenantId and due_on is not null and due_on between current_date and current_date + $daysAhead and status not in ('done', 'cancelled')),
            (select count(*) from maintenance_plans where tenant_id = $tenantId and next_due is not null and next_due between current_date and current_date + $daysAhead and active)
       """.query[(Long, Long)].unique

  private def carSyn(kw: String): String =
    if (Set("car", "cars", "auto", "automobile", "motor").contains(kw.trim.toLowerCase)) "vehicle" else kw.trim

  def serviceDueForAsset(
      kw: String,
      tenantId: UUID = DefaultTenant
  ): ConnectionIO[Option[(String, Option[LocalDate], Option[String])]] = {
    val k = "%" + carSyn(kw) + "%"
    sql"""select a.title, mp.next_due, mp.vendor
          from maintenance_plans mp join assets a on a.id = mp.asset_id
          where mp.active and mp.tenant_id = $tenantId and a.deleted_at is null and a.tenant_id = $tenantId
            and (a.title ilike $k or a.maker ilike $k or a.vertical ilike $k)
          order by mp.next_due asc nulls last limit 1"""
      .query[(String, Option[LocalDate], Option[String])]
      .option
  }

  def insuranceForAsset(
      kw: String,
      tenantId: UUID = DefaultTenant
  ): ConnectionIO[Option[(String, Boolean, Option[Long], Option[String], Option[LocalDate])]] = {
    val k = "%" + carSyn(kw) + "%"
    sql"""select a.title, ins.insured, ins.insured_value_minor, ins.insurer, ins.renewal_on
          from asset_insurance ins join assets a on a.id = ins.asset_id
          where ins.tenant_id = $tenantId and a.deleted_at is null and a.tenant_id = $tenantId
            and (a.title ilike $k or a.maker ilike $k or a.vertical ilike $k)
          order by ins.created_at desc limit 1"""
      .query[(String, Boolean, Option[Long], Option[String], Option[LocalDate])]
      .option
  }

  def lastActivityForPerson(
      stem: String,
      tenantId: UUID = DefaultTenant
  ): ConnectionIO[Option[(String, LocalDate, Boolean)]] = {
    val k = "%" + stem + "%"
    sql"""select title, start_on, (start_on <= current_date) as is_past
          from calendar_event_refs
          where tenant_id = $tenantId and deleted_at is null and start_on is not null and title ilike $k
          order by (start_on <= current_date) desc,
                   case when start_on <= current_date then current_date - start_on else start_on - current_date end asc
          limit 1"""
      .query[(String, LocalDate, Boolean)]
      .option
  }
}
