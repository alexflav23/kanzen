package com.kanzen.backup

import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.{Json, JsonObject}

import java.util.UUID

/** F30 / Issue #3 — generic, dependency-ordered, bidirectionally tenant-isolated export/restore. */
object BackupRepo {

  /** Dependency order: parents before children (restore replays in this order; export uses it too). */
  val tables: List[String] = List("users", "properties", "locations", "assets", "bank_transactions")

  /** Foreign-key columns in archive tables pointing to tenant-owned parent tables. Checked before dry-run/restore so
    * forged payloads cannot attach rows to another tenant's users/properties/locations/categories/accounts.
    */
  private val fkChecks: Map[String, List[(String, String)]] = Map(
    "properties" -> List("owner_id" -> "users", "task_project_id" -> "task_projects"),
    "locations" -> List("owner_id" -> "users", "property_id" -> "properties", "parent_id" -> "locations"),
    "assets" -> List(
      "owner_id" -> "users",
      "category_id" -> "categories",
      "location_id" -> "locations",
      "parent_asset_id" -> "assets",
      "hero_document_id" -> "documents"
    ),
    "bank_transactions" -> List("account_id" -> "financial_accounts")
  )

  private def tbl(name: String): Fragment = Fragment.const(name)

  def countEntities(tenantId: UUID): ConnectionIO[Map[String, Long]] =
    tables.traverse(t => count(t, tenantId).map(t -> _)).map(_.toMap)

  def countEntities: ConnectionIO[Map[String, Long]] =
    countEntities(Tenant.DefaultId)

  def count(table: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Long] =
    (fr"select count(*) from" ++ tbl(table) ++ fr"where tenant_id = $tenantId").query[Long].unique

  /** One entity section as a JSON array of rows belonging strictly to `tenantId`. */
  def exportTable(table: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Json] =
    (fr"select coalesce(json_agg(row_to_json(t)), '[]'::json) from (select * from" ++ tbl(
      table
    ) ++ fr"where tenant_id = $tenantId) t").query[Json].unique

  /** The whole archive's data block for `tenantId`: { table -> [rows…] } in dependency order. */
  def exportAll(tenantId: UUID): ConnectionIO[Map[String, Json]] =
    tables.traverse(t => exportTable(t, tenantId).map(t -> _)).map(_.toMap)

  def exportAll: ConnectionIO[Map[String, Json]] =
    exportAll(Tenant.DefaultId)

  /** Verify no row in `data` explicitly claims a different `tenant_id`. */
  def rowsMatchTenant(data: Map[String, Json], tenantId: UUID): Boolean = {
    val expected = tenantId.toString.toLowerCase
    data.values.forall { section =>
      section.asArray.forall { arr =>
        arr.forall { row =>
          row.hcursor.get[Option[String]]("tenant_id").toOption.flatten.forall(_.toLowerCase == expected)
        }
      }
    }
  }

  private def extractUuids(rows: Json, field: String): List[UUID] =
    rows.asArray
      .getOrElse(Vector.empty)
      .flatMap(r =>
        r.hcursor.get[Option[String]](field).toOption.flatten.flatMap(s => scala.util.Try(UUID.fromString(s)).toOption)
      )
      .distinct
      .toList

  /** Check whether any incoming row `id` in `rows` already exists in another tenant. */
  def hasCrossTenantIdCollision(table: String, rows: Json, tenantId: UUID): ConnectionIO[Boolean] =
    extractUuids(rows, "id").toNel match {
      case None => false.pure[ConnectionIO]
      case Some(nel) =>
        (fr"select exists(select 1 from" ++ tbl(table) ++ fr"where" ++ Fragments.in(
          fr"id",
          nel
        ) ++ fr"and tenant_id <> $tenantId)").query[Boolean].unique
    }

  /** Check whether any foreign key in `rows` references a row owned by another tenant. */
  def hasCrossTenantForeignKey(table: String, rows: Json, tenantId: UUID): ConnectionIO[Boolean] =
    fkChecks
      .getOrElse(table, Nil)
      .traverse { case (col, targetTable) =>
        extractUuids(rows, col).toNel match {
          case None => false.pure[ConnectionIO]
          case Some(nel) =>
            (fr"select exists(select 1 from" ++ tbl(targetTable) ++ fr"where" ++ Fragments.in(
              fr"id",
              nel
            ) ++ fr"and tenant_id <> $tenantId)").query[Boolean].unique
        }
      }
      .map(_.exists(identity))

  /** Full database-backed tenancy check across `validate`, `dry_run`, and `full` restore. Never leaks details of other
    * tenants' rows — returns generic tenant-mismatch messages only.
    */
  def validateTenancy(
      manifestTenant: Option[String],
      data: Map[String, Json],
      tenantId: UUID
  ): ConnectionIO[List[String]] = {
    val expected = tenantId.toString.toLowerCase
    val manifestErrs =
      if (manifestTenant.exists(_.toLowerCase != expected)) List("archive belongs to a different tenant") else Nil
    val rowTenantErrs =
      if (!rowsMatchTenant(data, tenantId)) List("archive contains rows belonging to a different tenant") else Nil
    if (manifestErrs.nonEmpty || rowTenantErrs.nonEmpty) (manifestErrs ++ rowTenantErrs).pure[ConnectionIO]
    else
      tables
        .traverse { t =>
          val rows = data.getOrElse(t, Json.arr())
          for {
            pkColl <- hasCrossTenantIdCollision(t, rows, tenantId)
            fkColl <- hasCrossTenantForeignKey(t, rows, tenantId)
          } yield
            if (pkColl || fkColl) List(s"archive contains cross-tenant identifiers in $t")
            else Nil
        }
        .map(_.flatten)
  }

  /** Count how many rows in `rows` do not yet exist in `tenantId` (accurate dry-run new-row preview). */
  def countNewRows(table: String, rows: Json, tenantId: UUID): ConnectionIO[Int] = {
    val ids = extractUuids(rows, "id")
    ids.toNel match {
      case None => rows.asArray.map(_.size).getOrElse(0).pure[ConnectionIO]
      case Some(nel) =>
        (fr"select count(*) from" ++ tbl(table) ++ fr"where tenant_id = $tenantId and" ++ Fragments.in(fr"id", nel))
          .query[Int]
          .unique
          .map(existing => math.max(0, ids.size - existing))
    }
  }

  private def stampTenant(rows: Json, tenantId: UUID): Json =
    rows.asArray match {
      case None => rows
      case Some(arr) =>
        Json.fromValues(arr.map { r =>
          r.asObject match {
            case Some(obj: JsonObject) => Json.fromJsonObject(obj.add("tenant_id", Json.fromString(tenantId.toString)))
            case None => r
          }
        })
    }

  /** Restore one section faithfully into `tenantId` (id-preserving; existing rows untouched). Returns rows inserted. */
  def restoreTable(
      table: String,
      rows: Json,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] = {
    val stamped = stampTenant(rows, tenantId)
    (fr"insert into" ++ tbl(table) ++ fr"select * from jsonb_populate_recordset(null::" ++ tbl(
      table
    ) ++ fr", $stamped) on conflict (id) do nothing").update.run
  }

  def recordExportJob(
      ownerId: UUID,
      counts: Json,
      manifest: Json,
      sizeBytes: Long,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into export_jobs (tenant_id, owner_id, mode, status, object_counts, manifest, size_bytes, finished_at)
          values ($tenantId, $ownerId, 'full', 'completed', $counts, $manifest, $sizeBytes, now()) returning id"""
      .query[UUID]
      .unique

  def recordRestoreJob(
      ownerId: UUID,
      mode: String,
      applied: Json,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into restore_jobs (tenant_id, owner_id, mode, status, applied)
          values ($tenantId, $ownerId, $mode, 'completed', $applied) returning id"""
      .query[UUID]
      .unique
}
