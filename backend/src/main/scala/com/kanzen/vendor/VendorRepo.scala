package com.kanzen.vendor

import cats.data.NonEmptyList
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.LocalDate
import java.util.UUID

final case class Vendor(
    id: UUID,
    name: String,
    `type`: String,
    trade: Option[String],
    ndaUntil: Option[LocalDate],
    insuranceUntil: Option[LocalDate],
    rating: Option[BigDecimal]
)

final case class VendorMaintenanceRow(
    id: UUID,
    recordType: String, // plan | log | defect
    title: String,
    frequency: Option[String],
    date: Option[LocalDate],
    propertyId: Option[UUID],
    propertyName: Option[String],
    costMinor: Option[Long],
    currency: Option[String],
    notes: Option[String]
)

final case class VendorFinanceRow(
    id: UUID,
    recordType: String, // bill | expense
    payee: String,
    description: Option[String],
    amountMinor: Long,
    currency: String,
    status: String,
    date: Option[LocalDate],
    varianceFlag: Boolean,
    propertyId: Option[UUID],
    propertyName: Option[String]
)

final case class VendorAssetRoleRow(
    id: UUID,
    kind: String, // party | warranty | insurance | product_vendor
    role: String,
    targetId: UUID,
    title: String,
    propertyId: Option[UUID],
    propertyName: Option[String],
    detail: Option[String],
    date: Option[LocalDate]
)

/** F09 / Issue #35 — vendors with property-scoped approval, insurance selectability, and tenant-scoped connected
  * operational/financial/asset history queries.
  */
object VendorRepo {
  private val cols = fr"id, name, type, trade, nda_until, insurance_until, rating"

  def create(
      name: String,
      trade: Option[String],
      insuranceUntil: Option[LocalDate],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Vendor] =
    (fr"""insert into vendors (tenant_id, name, trade, insurance_until) values ($tenantId, $name, $trade, $insuranceUntil)
          returning""" ++ cols).query[Vendor].unique

  def insert(
      ownerId: UUID,
      tenantId: UUID,
      name: String,
      vtype: String,
      trade: Option[String],
      ndaUntil: Option[LocalDate],
      insuranceUntil: Option[LocalDate],
      rating: Option[BigDecimal]
  ): ConnectionIO[Vendor] =
    (fr"""insert into vendors (owner_id, tenant_id, name, type, trade, nda_until, insurance_until, rating)
          values ($ownerId, $tenantId, $name, $vtype, $trade, $ndaUntil, $insuranceUntil, $rating)
          returning""" ++ cols).query[Vendor].unique

  def find(id: UUID, tenantId: UUID): ConnectionIO[Option[Vendor]] =
    (fr"select" ++ cols ++ fr"from vendors where id = $id and tenant_id = $tenantId and deleted_at is null")
      .query[Vendor]
      .option

  def listAll(tenantId: UUID): ConnectionIO[List[Vendor]] =
    (fr"select" ++ cols ++ fr"from vendors where deleted_at is null and tenant_id = $tenantId order by name")
      .query[Vendor]
      .to[List]

  /** Vendors approved for any of the given properties within `tenantId` (Staff scope). */
  def listForProperties(
      propertyIds: NonEmptyList[UUID],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[Vendor]] =
    (fr"select distinct" ++ cols ++ fr"""from vendors v
          join vendor_property_link l on l.vendor_id = v.id and l.tenant_id = $tenantId
          where""" ++ Fragments.in(
      fr"l.property_id",
      propertyIds
    ) ++ fr"and v.tenant_id = $tenantId and v.deleted_at is null order by v.name")
      .query[Vendor]
      .to[List]

  def propertiesOf(vendorId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[UUID]] =
    sql"select property_id from vendor_property_link where vendor_id = $vendorId and tenant_id = $tenantId"
      .query[UUID]
      .to[List]

  def approveForProperty(
      vendorId: UUID,
      propertyId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""insert into vendor_property_link (tenant_id, vendor_id, property_id)
          values (coalesce((select tenant_id from vendors where id = $vendorId), $tenantId), $vendorId, $propertyId)
          on conflict do nothing""".update.run

  /** Vendors approved for the property within `tenantId` AND with current (non-expired) insurance. */
  def selectableFor(propertyId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[Vendor]] =
    (fr"select" ++ cols ++ fr"""from vendors v join vendor_property_link l on l.vendor_id = v.id and l.tenant_id = $tenantId
          where l.property_id = $propertyId and v.tenant_id = $tenantId and v.deleted_at is null
            and v.insurance_until is not null and v.insurance_until >= current_date order by v.name""")
      .query[Vendor]
      .to[List]

  // ---- Connected history queries (all strictly scoped to `tenantId`) ----------------------------

  def maintenanceHistory(vendorId: UUID, vendorName: String, tenantId: UUID): ConnectionIO[List[VendorMaintenanceRow]] =
    for {
      plans <-
        sql"""select mp.id, 'plan'::text, coalesce(mp.title, 'Maintenance plan'), Some_freq.f, mp.next_due,
                     mp.property_id, p.name, mp.expected_cost_minor, mp.currency, null::text
              from maintenance_plans mp
              cross join lateral (select mp.frequency as f) Some_freq
              left join properties p on p.id = mp.property_id and p.tenant_id = $tenantId and p.deleted_at is null
              where mp.tenant_id = $tenantId
                and mp.vendor is not null
                and lower(trim(mp.vendor)) = lower(trim($vendorName))
              order by mp.next_due desc nulls last, mp.created_at desc"""
          .query[VendorMaintenanceRow]
          .to[List]
      logs <-
        sql"""select ml.id, 'log'::text, coalesce(mp.title, 'Service completed'), Some_freq.f, ml.performed_on,
                     mp.property_id, p.name, ml.cost_minor, coalesce(ml.currency, mp.currency), ml.notes
              from maintenance_logs ml
              join maintenance_plans mp on mp.id = ml.plan_id and mp.tenant_id = $tenantId
              cross join lateral (select mp.frequency as f) Some_freq
              left join properties p on p.id = mp.property_id and p.tenant_id = $tenantId and p.deleted_at is null
              where ml.tenant_id = $tenantId
                and mp.vendor is not null
                and lower(trim(mp.vendor)) = lower(trim($vendorName))
              order by ml.performed_on desc nulls last, ml.created_at desc"""
          .query[VendorMaintenanceRow]
          .to[List]
      defects <-
        sql"""select d.id, 'defect'::text, d.title, d.status, d.created_at::date,
                     d.property_id, p.name, null::bigint, null::text, d.description
              from defects d
              left join properties p on p.id = d.property_id and p.tenant_id = $tenantId and p.deleted_at is null
              where d.tenant_id = $tenantId
                and d.assigned_vendor_id = $vendorId
              order by d.created_at desc"""
          .query[VendorMaintenanceRow]
          .to[List]
    } yield plans ++ logs ++ defects

  def billsForVendor(vendorName: String, tenantId: UUID): ConnectionIO[List[VendorFinanceRow]] =
    sql"""select b.id, 'bill'::text, b.payee, b.category, b.amount_minor, b.currency,
                 case when b.active then 'active' else 'inactive' end,
                 b.next_due, b.variance_flag, b.property_id, p.name
          from bills b
          left join properties p on p.id = b.property_id and p.tenant_id = $tenantId and p.deleted_at is null
          where b.tenant_id = $tenantId
            and b.deleted_at is null
            and lower(trim(b.payee)) = lower(trim($vendorName))
          order by b.next_due desc nulls last, b.created_at desc"""
      .query[VendorFinanceRow]
      .to[List]

  def expensesForVendor(vendorName: String, tenantId: UUID): ConnectionIO[List[VendorFinanceRow]] =
    sql"""select e.id, 'expense'::text, coalesce(e.payee, $vendorName), e.description, e.amount_minor, e.currency,
                 e.status, e.incurred_on, false, e.property_id, p.name
          from expenses e
          left join properties p on p.id = e.property_id and p.tenant_id = $tenantId and p.deleted_at is null
          where e.tenant_id = $tenantId
            and e.deleted_at is null
            and e.payee is not null
            and lower(trim(e.payee)) = lower(trim($vendorName))
          order by e.incurred_on desc nulls last, e.created_at desc"""
      .query[VendorFinanceRow]
      .to[List]

  def assetPartiesForVendor(vendorName: String, tenantId: UUID): ConnectionIO[List[VendorAssetRoleRow]] =
    sql"""select ap.id, 'party'::text, ap.role, a.id, a.title, loc.property_id, p.name, ap.note, ap.created_at::date
          from asset_parties ap
          join assets a on a.id = ap.asset_id and a.tenant_id = $tenantId and a.deleted_at is null
          left join locations loc on loc.id = a.location_id and loc.tenant_id = $tenantId and loc.deleted_at is null
          left join properties p on p.id = loc.property_id and p.tenant_id = $tenantId and p.deleted_at is null
          where ap.tenant_id = $tenantId
            and lower(trim(ap.name)) = lower(trim($vendorName))
          order by ap.created_at desc"""
      .query[VendorAssetRoleRow]
      .to[List]

  def assetWarrantiesForVendor(vendorName: String, tenantId: UUID): ConnectionIO[List[VendorAssetRoleRow]] =
    sql"""select aw.id, 'warranty'::text, 'warranty_provider'::text, a.id, a.title, loc.property_id, p.name,
                 case when aw.ends_on is not null then 'Ends ' || aw.ends_on::text else null end,
                 aw.ends_on
          from asset_warranties aw
          join assets a on a.id = aw.asset_id and a.tenant_id = $tenantId and a.deleted_at is null
          left join locations loc on loc.id = a.location_id and loc.tenant_id = $tenantId and loc.deleted_at is null
          left join properties p on p.id = loc.property_id and p.tenant_id = $tenantId and p.deleted_at is null
          where aw.tenant_id = $tenantId
            and aw.provider is not null
            and lower(trim(aw.provider)) = lower(trim($vendorName))
          order by aw.ends_on desc nulls last, aw.created_at desc"""
      .query[VendorAssetRoleRow]
      .to[List]

  def assetInsuranceForVendor(vendorName: String, tenantId: UUID): ConnectionIO[List[VendorAssetRoleRow]] =
    sql"""select ai.id, 'insurance'::text, 'insurer'::text, a.id, a.title, loc.property_id, p.name,
                 ai.policy_ref, ai.renewal_on
          from asset_insurance ai
          join assets a on a.id = ai.asset_id and a.tenant_id = $tenantId and a.deleted_at is null
          left join locations loc on loc.id = a.location_id and loc.tenant_id = $tenantId and loc.deleted_at is null
          left join properties p on p.id = loc.property_id and p.tenant_id = $tenantId and p.deleted_at is null
          where ai.tenant_id = $tenantId
            and ai.insured = true
            and ai.insurer is not null
            and lower(trim(ai.insurer)) = lower(trim($vendorName))
          order by ai.created_at desc"""
      .query[VendorAssetRoleRow]
      .to[List]

  def productRolesForVendor(vendorName: String, tenantId: UUID): ConnectionIO[List[VendorAssetRoleRow]] =
    sql"""select pv.id, 'product_vendor'::text,
                 case when pv.preferred then 'preferred_supplier' else 'supplier' end,
                 pr.id, pr.name, pr.property_id, p.name,
                 coalesce(pv.buy_url, pr.preferred_spec), pr.created_at::date
          from product_vendors pv
          join products pr on pr.id = pv.product_id and pr.tenant_id = $tenantId and pr.deleted_at is null
          left join properties p on p.id = pr.property_id and p.tenant_id = $tenantId and p.deleted_at is null
          where pv.tenant_id = $tenantId
            and pv.vendor_name is not null
            and lower(trim(pv.vendor_name)) = lower(trim($vendorName))
          order by pv.preferred desc, pr.name asc"""
      .query[VendorAssetRoleRow]
      .to[List]
}
