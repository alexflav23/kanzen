package com.kanzen.asset

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.util.UUID

/** F22 — category template persistence (latest version per vertical, tenant override preferred over global default). */
object TemplateRepo {

  /** Create the next version for a vertical in `tenantId` (latest-version-wins on read, preferring tenant over global).
    */
  def create(
      verticalKey: String,
      name: Option[String],
      schema: Json,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into category_templates (tenant_id, vertical_key, name, schema, version)
          values ($tenantId, $verticalKey, $name, $schema,
                  (select coalesce(max(version), 0) + 1 from category_templates
                   where vertical_key = $verticalKey and (tenant_id = $tenantId or tenant_id is null)))
          returning id""".query[UUID].unique

  def schemaFor(verticalKey: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[Json]] =
    sql"""select schema from category_templates
          where vertical_key = $verticalKey and (tenant_id = $tenantId or tenant_id is null)
          order by (tenant_id is not null) desc, version desc limit 1"""
      .query[Json]
      .option
}
