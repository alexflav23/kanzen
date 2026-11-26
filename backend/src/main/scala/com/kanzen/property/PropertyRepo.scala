package com.kanzen.property

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

final case class Property(id: UUID, name: String, jurisdiction: Option[String], defaultCurrency: String, status: String)
final case class PropertyCounts(rooms: Int, assets: Int, bills: Int, vendors: Int)

final case class PropertyParticulars(
    address: Option[String],
    propType: Option[String],
    ownership: Option[String],
    buildingManagement: Option[String],
    taskProjectName: Option[String],
    googleCalendarId: Option[String],
    driveFolder: Option[String],
    onepasswordVault: Option[String]
)
final case class Location(
    id: UUID,
    propertyId: UUID,
    parentId: Option[UUID],
    kind: String,
    name: String,
    floor: Option[String],
    area: Option[String],
    notes: Option[String],
    sortOrder: Int
)

/** F03 — properties + typed nested location tree, strictly scoped to `tenantId`. */
object PropertyRepo {
  def create(
      name: String,
      address: Option[String],
      jurisdiction: Option[String],
      currency: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Property] =
    sql"""insert into properties (tenant_id, name, address, jurisdiction, default_currency)
          values ($tenantId, $name, $address, $jurisdiction, $currency)
          returning id, name, jurisdiction, default_currency, status""".query[Property].unique

  def insert(
      ownerId: UUID,
      tenantId: UUID,
      name: String,
      address: Option[String],
      jurisdiction: Option[String],
      propType: Option[String],
      ownership: Option[String],
      currency: String
  ): ConnectionIO[Property] =
    sql"""insert into properties (owner_id, tenant_id, name, address, jurisdiction, type, ownership, default_currency)
          values ($ownerId, $tenantId, $name, $address, $jurisdiction, $propType, $ownership, $currency)
          returning id, name, jurisdiction, default_currency, status""".query[Property].unique

  def findProperty(id: UUID, tenantId: UUID): ConnectionIO[Option[Property]] =
    sql"select id, name, jurisdiction, default_currency, status from properties where id = $id and tenant_id = $tenantId and deleted_at is null"
      .query[Property]
      .option

  def patchProperty(
      id: UUID,
      name: String,
      address: Option[String],
      jurisdiction: Option[String],
      propType: Option[String],
      ownership: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""update properties set name = $name, address = $address, jurisdiction = $jurisdiction,
            type = $propType, ownership = $ownership, updated_at = now()
          where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run

  def archive(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""update properties set status = 'archived', updated_at = now()
          where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run

  def list(tenantId: UUID): ConnectionIO[List[Property]] =
    sql"select id, name, jurisdiction, default_currency, status from properties where deleted_at is null and tenant_id = $tenantId order by name"
      .query[Property]
      .to[List]

  def listForPrincipal(tenantId: UUID, userId: UUID): ConnectionIO[List[Property]] =
    sql"""select id, name, jurisdiction, default_currency, status
          from properties p
          where p.deleted_at is null and p.tenant_id = $tenantId
            and (not exists (select 1 from user_property_scopes s where s.user_id = $userId and s.tenant_id = $tenantId)
                 or exists (select 1 from user_property_scopes s
                            where s.user_id = $userId and s.property_id = p.id and s.tenant_id = $tenantId))
          order by name""".query[Property].to[List]

  def locationCount(propertyId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"select count(*) from locations where property_id = $propertyId and tenant_id = $tenantId and deleted_at is null"
      .query[Int]
      .unique

  def assetCount(propertyId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""select count(*) from assets a join locations l on a.location_id = l.id
          where l.property_id = $propertyId and l.tenant_id = $tenantId
            and a.tenant_id = $tenantId and a.deleted_at is null""".query[Int].unique

  def billCount(propertyId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"select count(*) from bills where property_id = $propertyId and tenant_id = $tenantId and deleted_at is null"
      .query[Int]
      .unique

  def vendorCount(propertyId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"select count(*) from vendor_property_link where property_id = $propertyId and tenant_id = $tenantId"
      .query[Int]
      .unique

  def particulars(propertyId: UUID, tenantId: UUID): ConnectionIO[PropertyParticulars] =
    sql"""select p.address, p.type, p.ownership, p.building_management, tp.name,
                 p.google_calendar_id, p.drive_folder, p.onepassword_vault
          from properties p
          left join task_projects tp on tp.id = p.task_project_id and tp.tenant_id = $tenantId
          where p.id = $propertyId and p.tenant_id = $tenantId""".query[PropertyParticulars].unique

  def countsFor(propertyId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[PropertyCounts] =
    for {
      rooms <- locationCount(propertyId, tenantId)
      assets <- assetCount(propertyId, tenantId)
      bills <- billCount(propertyId, tenantId)
      vendors <- vendorCount(propertyId, tenantId)
    } yield PropertyCounts(rooms, assets, bills, vendors)

  def listForPrincipalWithCounts(tenantId: UUID, userId: UUID): ConnectionIO[List[(Property, PropertyCounts)]] =
    sql"""select p.id, p.name, p.jurisdiction, p.default_currency, p.status,
            (select count(*) from locations l where l.property_id = p.id and l.tenant_id = $tenantId and l.deleted_at is null),
            (select count(*) from assets a join locations l on a.location_id = l.id and l.tenant_id = $tenantId
               where l.property_id = p.id and a.tenant_id = $tenantId and a.deleted_at is null),
            (select count(*) from bills b where b.property_id = p.id and b.tenant_id = $tenantId and b.deleted_at is null),
            (select count(*) from vendor_property_link v where v.property_id = p.id and v.tenant_id = $tenantId)
          from properties p
          where p.deleted_at is null and p.tenant_id = $tenantId
            and (not exists (select 1 from user_property_scopes s where s.user_id = $userId and s.tenant_id = $tenantId)
                 or exists (select 1 from user_property_scopes s where s.user_id = $userId and s.property_id = p.id and s.tenant_id = $tenantId))
          order by p.name"""
      .query[(UUID, String, Option[String], String, String, Int, Int, Int, Int)]
      .to[List]
      .map(_.map { case (id, n, j, c, s, r, a, b, v) => (Property(id, n, j, c, s), PropertyCounts(r, a, b, v)) })

  private val locCols =
    fr"id, property_id, parent_id, kind, name, floor, area, notes, sort_order"

  def addLocation(
      propertyId: UUID,
      parentId: Option[UUID],
      kind: String,
      name: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Location] =
    (fr"""insert into locations (tenant_id, property_id, parent_id, kind, name)
          values ($tenantId, $propertyId, $parentId, $kind, $name)
          returning""" ++ locCols).query[Location].unique

  def insertLocation(
      ownerId: UUID,
      tenantId: UUID,
      propertyId: UUID,
      parentId: Option[UUID],
      kind: String,
      name: String,
      floor: Option[String],
      area: Option[String],
      notes: Option[String]
  ): ConnectionIO[Location] =
    (fr"""insert into locations (owner_id, tenant_id, property_id, parent_id, kind, name, floor, area, notes)
          values ($ownerId, $tenantId, $propertyId, $parentId, $kind, $name, $floor, $area, $notes)
          returning""" ++ locCols).query[Location].unique

  def locations(propertyId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[Location]] =
    (fr"select" ++ locCols ++ fr"from locations where property_id = $propertyId and tenant_id = $tenantId and deleted_at is null order by sort_order, name")
      .query[Location]
      .to[List]

  def findLocation(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[Location]] =
    (fr"select" ++ locCols ++ fr"from locations where id = $id and tenant_id = $tenantId and deleted_at is null")
      .query[Location]
      .option

  def renameLocation(
      id: UUID,
      name: String,
      notes: Option[String],
      floor: Option[String],
      area: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""update locations set name = $name, notes = $notes, floor = $floor, area = $area, updated_at = now()
          where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run

  def reparent(id: UUID, newParent: Option[UUID], tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update locations set parent_id = $newParent, updated_at = now() where id = $id and tenant_id = $tenantId and deleted_at is null".update.run

  def childCount(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"select count(*) from locations where parent_id = $id and tenant_id = $tenantId and deleted_at is null"
      .query[Int]
      .unique

  def assetCountAtLocation(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"select count(*) from assets where location_id = $id and tenant_id = $tenantId and deleted_at is null"
      .query[Int]
      .unique

  def taskProjectId(propertyId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[UUID]] =
    sql"select task_project_id from properties where id = $propertyId and tenant_id = $tenantId"
      .query[Option[UUID]]
      .option
      .map(_.flatten)

  def softDeleteLocation(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update locations set deleted_at = now() where id = $id and tenant_id = $tenantId and deleted_at is null".update.run
}
