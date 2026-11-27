package com.kanzen.nl

import cats.data.NonEmptyList
import cats.syntax.all._
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.LocalDate
import java.util.UUID

/** F32 / Issue #17 — READ-ONLY execution of structured NL intents, strictly scoped to BOTH `tenantId` AND the caller's
  * authorized `allowedProperties` (`None` = all properties in tenant; `Some(set)` = strictly limited to `set`).
  */
object NlQueryRepo {
  private val DefaultTenant = com.kanzen.tenant.Tenant.DefaultId

  private def kwFilter(kw: Option[String], alias: String = ""): Fragment = {
    val pfx = if (alias.isEmpty) "" else alias + "."
    kw.map { k =>
      val pat = "%" + k + "%"
      fr"and (" ++ Fragment.const(s"${pfx}title") ++ fr"ilike $pat or" ++
        Fragment.const(s"${pfx}maker") ++ fr"ilike $pat or" ++
        Fragment.const(s"${pfx}vertical") ++ fr"ilike $pat)"
    }.getOrElse(Fragment.empty)
  }

  private def assetPropScope(allowedProps: Option[Set[UUID]], assetAlias: String = "a"): Fragment =
    allowedProps match {
      case None => Fragment.empty
      case Some(ids) =>
        NonEmptyList.fromList(ids.toList) match {
          case None => fr"and false"
          case Some(nel) =>
            fr"and exists (select 1 from locations loc_sc where loc_sc.id =" ++
              Fragment.const(s"$assetAlias.location_id") ++
              fr"and loc_sc.tenant_id =" ++ Fragment.const(s"$assetAlias.tenant_id") ++
              fr"and" ++ Fragments.in(fr"loc_sc.property_id", nel) ++ fr")"
        }
    }

  private def colPropScope(allowedProps: Option[Set[UUID]], colName: String): Fragment =
    allowedProps match {
      case None => Fragment.empty
      case Some(ids) =>
        NonEmptyList.fromList(ids.toList) match {
          case None => fr"and false"
          case Some(nel) => fr"and" ++ Fragments.in(Fragment.const(colName), nel)
        }
    }

  def countAssets(
      kw: Option[String],
      tenantId: UUID = DefaultTenant,
      allowedProps: Option[Set[UUID]] = None
  ): ConnectionIO[Long] =
    (fr"select count(*) from assets a where a.deleted_at is null and a.tenant_id = $tenantId" ++
      kwFilter(kw, "a") ++ assetPropScope(allowedProps, "a"))
      .query[Long]
      .unique

  def listAssetsWithIds(
      kw: Option[String],
      tenantId: UUID = DefaultTenant,
      allowedProps: Option[Set[UUID]] = None
  ): ConnectionIO[List[(UUID, String, Option[String], Option[String])]] = {
    val cat = kw
      .map(k =>
        fr"and (c.name ilike ${"%" + k + "%"} or a.title ilike ${"%" + k + "%"} or a.maker ilike ${"%" + k + "%"} or a.vertical ilike ${"%" + k + "%"})"
      )
      .getOrElse(Fragment.empty)
    (fr"""select a.id, a.title, a.maker, c.name
          from assets a left join categories c on c.id = a.category_id and c.tenant_id = $tenantId
          where a.deleted_at is null and a.tenant_id = $tenantId""" ++ cat ++ assetPropScope(allowedProps, "a") ++
      fr"order by c.name nulls last, a.title limit 40")
      .query[(UUID, String, Option[String], Option[String])]
      .to[List]
  }

  def listAssets(
      kw: Option[String],
      tenantId: UUID = DefaultTenant
  ): ConnectionIO[List[(String, Option[String], Option[String])]] =
    listAssetsWithIds(kw, tenantId, None).map(_.map { case (_, t, m, c) => (t, m, c) })

  def lastPurchaseWithId(
      kw: Option[String],
      tenantId: UUID = DefaultTenant,
      allowedProps: Option[Set[UUID]] = None
  ): ConnectionIO[Option[(UUID, String, Option[LocalDate])]] =
    (fr"select a.id, a.title, a.acquisition_date from assets a where a.deleted_at is null and a.tenant_id = $tenantId" ++
      kwFilter(Some(kw.getOrElse("")), "a") ++ assetPropScope(allowedProps, "a") ++
      fr"and a.acquisition_date is not null order by a.acquisition_date desc limit 1")
      .query[(UUID, String, Option[LocalDate])]
      .option

  def lastPurchase(
      kw: Option[String],
      tenantId: UUID = DefaultTenant
  ): ConnectionIO[Option[(String, Option[LocalDate])]] =
    lastPurchaseWithId(kw, tenantId, None).map(_.map { case (_, t, d) => (t, d) })

  def whereIsWithId(
      kw: String,
      tenantId: UUID = DefaultTenant,
      allowedProps: Option[Set[UUID]] = None
  ): ConnectionIO[Option[(UUID, String, Option[String], Option[String])]] =
    (fr"""select a.id, a.title, p.name, l.name
          from assets a
          left join locations l on l.id = a.location_id and l.tenant_id = $tenantId
          left join properties p on p.id = l.property_id and p.tenant_id = $tenantId
          where a.deleted_at is null and a.tenant_id = $tenantId
            and (a.title ilike ${"%" + kw + "%"} or a.maker ilike ${"%" + kw + "%"})""" ++
      assetPropScope(allowedProps, "a") ++ fr"order by a.created_at desc limit 1")
      .query[(UUID, String, Option[String], Option[String])]
      .option

  def whereIs(
      kw: String,
      tenantId: UUID = DefaultTenant
  ): ConnectionIO[Option[(String, Option[String], Option[String])]] =
    whereIsWithId(kw, tenantId, None).map(_.map { case (_, t, p, l) => (t, p, l) })

  def categoryValue(
      kw: String,
      tenantId: UUID = DefaultTenant,
      allowedProps: Option[Set[UUID]] = None
  ): ConnectionIO[(Long, Long)] =
    (fr"""select coalesce(sum(a.acquisition_cost_minor), 0), count(*)
          from assets a left join categories c on c.id = a.category_id and c.tenant_id = $tenantId
          where a.deleted_at is null and a.tenant_id = $tenantId and a.acquisition_cost_minor is not null
            and (c.name ilike ${"%" + kw + "%"} or a.title ilike ${"%" + kw + "%"} or a.maker ilike ${"%" + kw + "%"})""" ++
      assetPropScope(allowedProps, "a"))
      .query[(Long, Long)]
      .unique

  def valueByCategory(tenantId: UUID, allowedProps: Option[Set[UUID]] = None): ConnectionIO[List[(String, Long)]] =
    (fr"""select c.name, coalesce(sum(a.acquisition_cost_minor), 0)
          from assets a join categories c on c.id = a.category_id and c.tenant_id = $tenantId
          where a.deleted_at is null and a.tenant_id = $tenantId and a.acquisition_cost_minor is not null""" ++
      assetPropScope(allowedProps, "a") ++
      fr"""group by c.name having coalesce(sum(a.acquisition_cost_minor), 0) > 0
           order by 2 desc limit 5""").query[(String, Long)].to[List]

  def valueByCategory: ConnectionIO[List[(String, Long)]] = valueByCategory(DefaultTenant, None)

  def spendTotal(
      category: Option[String],
      monthsBack: Int,
      tenantId: UUID = DefaultTenant,
      allowedProps: Option[Set[UUID]] = None
  ): ConnectionIO[(Long, Long)] = {
    val catCond = category
      .map(c =>
        fr"and exists (select 1 from categories c where c.id = e.category_id and c.tenant_id = $tenantId and c.name ilike ${"%" + c + "%"})"
      )
      .getOrElse(Fragment.empty)
    (fr"""select coalesce(sum(e.amount_minor), 0), count(*) from expenses e
          where e.deleted_at is null and e.tenant_id = $tenantId and e.status = 'approved' and e.currency = 'GBP'
            and coalesce(e.incurred_on, e.created_at::date) >= current_date - make_interval(months => $monthsBack)""" ++
      catCond ++ colPropScope(allowedProps, "e.property_id"))
      .query[(Long, Long)]
      .unique
  }

  def topExpenses(
      category: Option[String],
      monthsBack: Int,
      tenantId: UUID,
      allowedProps: Option[Set[UUID]] = None
  ): ConnectionIO[List[(UUID, String, Long, String)]] = {
    val catCond = category
      .map(c =>
        fr"and exists (select 1 from categories c where c.id = e.category_id and c.tenant_id = $tenantId and c.name ilike ${"%" + c + "%"})"
      )
      .getOrElse(Fragment.empty)
    (fr"""select e.id, coalesce(e.payee, e.description, 'Expense'), e.amount_minor, e.currency
          from expenses e
          where e.deleted_at is null and e.tenant_id = $tenantId and e.status = 'approved'
            and coalesce(e.incurred_on, e.created_at::date) >= current_date - make_interval(months => $monthsBack)""" ++
      catCond ++ colPropScope(allowedProps, "e.property_id") ++
      fr"order by e.amount_minor desc limit 3")
      .query[(UUID, String, Long, String)]
      .to[List]
  }

  def dueSoonCount(
      daysAhead: Int,
      tenantId: UUID = DefaultTenant,
      includeTasks: Boolean = true,
      includeMaint: Boolean = true,
      taskAllowedProps: Option[Set[UUID]] = None,
      assigneePersonId: Option[UUID] = None
  ): ConnectionIO[(Long, Long)] = {
    val taskPropFrag = taskAllowedProps match {
      case None => Fragment.empty
      case Some(ids) =>
        NonEmptyList.fromList(ids.toList) match {
          case None => fr"and false"
          case Some(nel) =>
            fr"and (t.project_id is null or exists (select 1 from task_projects tp where tp.id = t.project_id and tp.tenant_id = $tenantId and" ++
              Fragments.in(fr"tp.property_id", nel) ++ fr"))"
        }
    }
    val assigneeFrag = assigneePersonId.fold(Fragment.empty)(pid => fr"and t.assignee_id = $pid")
    val tasksQ: ConnectionIO[Long] =
      if (!includeTasks) 0L.pure[ConnectionIO]
      else
        (fr"""select count(*) from tasks t
              where t.tenant_id = $tenantId and t.due_on is not null
                and t.due_on between current_date and current_date + $daysAhead
                and t.status not in ('done', 'cancelled')""" ++ taskPropFrag ++ assigneeFrag)
          .query[Long]
          .unique

    val maintQ: ConnectionIO[Long] =
      if (!includeMaint) 0L.pure[ConnectionIO]
      else
        sql"""select count(*) from maintenance_plans
              where tenant_id = $tenantId and next_due is not null
                and next_due between current_date and current_date + $daysAhead and active"""
          .query[Long]
          .unique

    (tasksQ, maintQ).tupled
  }

  private def carSyn(kw: String): String =
    if (Set("car", "cars", "auto", "automobile", "motor").contains(kw.trim.toLowerCase)) "vehicle" else kw.trim

  def serviceDueForAssetWithId(
      kw: String,
      tenantId: UUID = DefaultTenant,
      allowedProps: Option[Set[UUID]] = None
  ): ConnectionIO[Option[(UUID, String, Option[LocalDate], Option[String])]] = {
    val k = "%" + carSyn(kw) + "%"
    (fr"""select a.id, a.title, mp.next_due, mp.vendor
          from maintenance_plans mp join assets a on a.id = mp.asset_id
          where mp.active and mp.tenant_id = $tenantId and a.deleted_at is null and a.tenant_id = $tenantId
            and (a.title ilike $k or a.maker ilike $k or a.vertical ilike $k)""" ++
      assetPropScope(allowedProps, "a") ++ fr"order by mp.next_due asc nulls last limit 1")
      .query[(UUID, String, Option[LocalDate], Option[String])]
      .option
  }

  def serviceDueForAsset(
      kw: String,
      tenantId: UUID = DefaultTenant
  ): ConnectionIO[Option[(String, Option[LocalDate], Option[String])]] =
    serviceDueForAssetWithId(kw, tenantId, None).map(_.map { case (_, t, d, v) => (t, d, v) })

  def insuranceForAssetWithId(
      kw: String,
      tenantId: UUID = DefaultTenant,
      allowedProps: Option[Set[UUID]] = None
  ): ConnectionIO[Option[(UUID, String, Boolean, Option[Long], Option[String], Option[LocalDate])]] = {
    val k = "%" + carSyn(kw) + "%"
    (fr"""select a.id, a.title, ins.insured, ins.insured_value_minor, ins.insurer, ins.renewal_on
          from asset_insurance ins join assets a on a.id = ins.asset_id
          where ins.tenant_id = $tenantId and a.deleted_at is null and a.tenant_id = $tenantId
            and (a.title ilike $k or a.maker ilike $k or a.vertical ilike $k)""" ++
      assetPropScope(allowedProps, "a") ++ fr"order by ins.created_at desc limit 1")
      .query[(UUID, String, Boolean, Option[Long], Option[String], Option[LocalDate])]
      .option
  }

  def insuranceForAsset(
      kw: String,
      tenantId: UUID = DefaultTenant
  ): ConnectionIO[Option[(String, Boolean, Option[Long], Option[String], Option[LocalDate])]] =
    insuranceForAssetWithId(kw, tenantId, None).map(_.map { case (_, t, i, v, in, r) => (t, i, v, in, r) })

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
