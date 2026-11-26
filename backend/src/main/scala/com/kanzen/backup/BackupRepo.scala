package com.kanzen.backup

import cats.syntax.all._
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.{Json, JsonObject}

import java.util.UUID

/** F30 — generic, dependency-ordered, tenant-scoped export/restore. Each entity section is exported with
  * `json_agg(row_to_json(t))` filtered to `tenant_id` and restored with `jsonb_populate_recordset(null::<table>, …)`,
  * stamping and verifying `tenant_id` so archives never leak or overwrite across tenants.
  */
object BackupRepo {

  /** Dependency order: parents before children (restore replays in this order; export uses it too). */
  val tables: List[String] = List("users", "properties", "locations", "assets", "bank_transactions")

  // table names come only from the fixed `tables` allowlist — safe to inline as a Fragment.
  private def tbl(name: String): Fragment = Fragment.const(name)

  def countEntities(tenantId: UUID): ConnectionIO[Map[String, Long]] =
    tables.traverse(t => count(t, tenantId).map(t -> _)).map(_.toMap)

  def countEntities: ConnectionIO[Map[String, Long]] =
    countEntities(com.kanzen.tenant.Tenant.DefaultId)

  def count(table: String, tenantId: UUID = com.kanzen.tenant.Tenant.DefaultId): ConnectionIO[Long] =
    (fr"select count(*) from" ++ tbl(table) ++ fr"where tenant_id = $tenantId").query[Long].unique

  /** One entity section as a JSON array of rows belonging strictly to `tenantId`. */
  def exportTable(table: String, tenantId: UUID = com.kanzen.tenant.Tenant.DefaultId): ConnectionIO[Json] =
    (fr"select coalesce(json_agg(row_to_json(t)), '[]'::json) from (select * from" ++ tbl(
      table
    ) ++ fr"where tenant_id = $tenantId) t").query[Json].unique

  /** The whole archive's data block for `tenantId`: { table -> [rows…] } in dependency order. */
  def exportAll(tenantId: UUID): ConnectionIO[Map[String, Json]] =
    tables.traverse(t => exportTable(t, tenantId).map(t -> _)).map(_.toMap)

  def exportAll: ConnectionIO[Map[String, Json]] =
    exportAll(com.kanzen.tenant.Tenant.DefaultId)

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

  /** Check whether any incoming row `id` in `rows` already exists in another tenant. */
  def hasCrossTenantIdCollision(table: String, rows: Json, tenantId: UUID): ConnectionIO[Boolean] = {
    val ids: List[UUID] = rows.asArray
      .getOrElse(Vector.empty)
      .flatMap(r => r.hcursor.get[String]("id").toOption.flatMap(s => scala.util.Try(UUID.fromString(s)).toOption))
      .toList
    ids.toNel match {
      case None => false.pure[ConnectionIO]
      case Some(nel) =>
        (fr"select exists(select 1 from" ++ tbl(table) ++ fr"where" ++ Fragments.in(
          fr"id",
          nel
        ) ++ fr"and tenant_id <> $tenantId)").query[Boolean].unique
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
      tenantId: UUID = com.kanzen.tenant.Tenant.DefaultId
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
      tenantId: UUID = com.kanzen.tenant.Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into export_jobs (tenant_id, owner_id, mode, status, object_counts, manifest, size_bytes, finished_at)
          values ($tenantId, $ownerId, 'full', 'completed', $counts, $manifest, $sizeBytes, now()) returning id"""
      .query[UUID]
      .unique

  def recordRestoreJob(
      ownerId: UUID,
      mode: String,
      applied: Json,
      tenantId: UUID = com.kanzen.tenant.Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into restore_jobs (tenant_id, owner_id, mode, status, applied) values ($tenantId, $ownerId, $mode, 'completed', $applied) returning id"""
      .query[UUID]
      .unique
}
