package com.kanzen.property

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

final case class Defect(
    id: UUID,
    propertyId: UUID,
    locationId: Option[UUID],
    title: String,
    description: Option[String],
    severity: String,
    status: String,
    reportedBy: Option[UUID],
    assignedVendorId: Option[UUID],
    taskId: Option[UUID]
)

/** F03 — property defects (a first-class entity), strictly scoped to `tenantId`. */
object DefectRepo {
  private val cols =
    fr"id, property_id, location_id, title, description, severity, status, reported_by, assigned_vendor_id, task_id"
  private val dCols =
    fr"""d.id, d.property_id, d.location_id, d.title, d.description, d.severity, d.status, d.reported_by,
         d.assigned_vendor_id, d.task_id, v.name"""

  def raise(
      ownerId: UUID,
      tenantId: UUID,
      propertyId: UUID,
      locationId: Option[UUID],
      title: String,
      description: Option[String],
      severity: String,
      reportedBy: UUID
  ): ConnectionIO[Defect] =
    (fr"""insert into defects (owner_id, tenant_id, property_id, location_id, title, description, severity, reported_by)
          values ($ownerId, $tenantId, $propertyId, $locationId, $title, $description, $severity, $reportedBy)
          returning""" ++ cols).query[Defect].unique

  def list(
      propertyId: UUID,
      status: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[Defect]] = {
    val base =
      fr"select" ++ cols ++ fr"from defects where property_id = $propertyId and tenant_id = $tenantId and deleted_at is null"
    val filtered = status.fold(base)(s => base ++ fr"and status = $s")
    (filtered ++ fr"order by created_at desc").query[Defect].to[List]
  }

  def listWithVendor(
      propertyId: UUID,
      status: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[(Defect, Option[String])]] = {
    val base =
      fr"select" ++ dCols ++ fr"""from defects d left join vendors v on v.id = d.assigned_vendor_id and v.tenant_id = $tenantId
            where d.property_id = $propertyId and d.tenant_id = $tenantId and d.deleted_at is null"""
    val filtered = status.fold(base)(s => base ++ fr"and d.status = $s")
    (filtered ++ fr"order by d.created_at desc").query[(Defect, Option[String])].to[List]
  }

  def find(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[Defect]] =
    (fr"select" ++ cols ++ fr"from defects where id = $id and tenant_id = $tenantId and deleted_at is null")
      .query[Defect]
      .option

  def findWithVendor(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[(Defect, Option[String])]] =
    (fr"select" ++ dCols ++ fr"""from defects d left join vendors v on v.id = d.assigned_vendor_id and v.tenant_id = $tenantId
          where d.id = $id and d.tenant_id = $tenantId and d.deleted_at is null""")
      .query[(Defect, Option[String])]
      .option

  def assignVendor(id: UUID, vendorId: Option[UUID], tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""update defects set assigned_vendor_id = $vendorId, updated_at = now()
          where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run

  def setTask(id: UUID, taskId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""update defects set task_id = $taskId, updated_at = now()
          where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run

  def setStatus(id: UUID, status: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""update defects
          set status = $status,
              resolved_at = case when $status = 'resolved' then now() else null end,
              updated_at = now()
          where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run

  def resolvedAtSet(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select resolved_at is not null from defects where id = $id and tenant_id = $tenantId".query[Boolean].unique

  def patch(
      id: UUID,
      title: String,
      description: Option[String],
      severity: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""update defects set title = $title, description = $description, severity = $severity, updated_at = now()
          where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run
}
