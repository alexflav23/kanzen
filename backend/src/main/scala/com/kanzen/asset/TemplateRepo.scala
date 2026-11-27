package com.kanzen.asset

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.util.UUID

final case class TemplateRecord(
    id: UUID,
    verticalKey: String,
    name: Option[String],
    version: Int,
    isTenantOverride: Boolean,
    schema: Json
)

/** F22 / #29 — category template persistence (latest version per vertical, tenant override preferred over global
  * default), plus atomic JSONB key rename & enum option value migration within `tenantId`.
  */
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

  def listEffective(tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[TemplateRecord]] =
    sql"""select distinct on (vertical_key)
            id, vertical_key, name, version, (tenant_id is not null) as is_override, schema
          from category_templates
          where tenant_id = $tenantId or tenant_id is null
          order by vertical_key asc, (tenant_id is not null) desc, version desc"""
      .query[TemplateRecord]
      .to[List]

  /** Atomically versions the template with `fromKey` renamed to `toKey` AND rewrites matching `assets.attributes` JSONB
    * keys across active assets in `tenantId` for `verticalKey`.
    */
  def migrateKey(
      verticalKey: String,
      fromKey: String,
      toKey: String,
      newDisplayLabel: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Option[(UUID, Int, List[FieldDef])]] =
    sql"""select name, schema from category_templates
          where vertical_key = $verticalKey and (tenant_id = $tenantId or tenant_id is null)
          order by (tenant_id is not null) desc, version desc limit 1"""
      .query[(Option[String], Json)]
      .option
      .flatMap {
        case None => Option.empty[(UUID, Int, List[FieldDef])].pure[ConnectionIO]
        case Some((nameOpt, schemaJson)) =>
          val current = TemplateService.parseSchema(schemaJson)
          if (!current.exists(_.key == fromKey) || current.exists(f => f.key == toKey && toKey != fromKey))
            Option.empty[(UUID, Int, List[FieldDef])].pure[ConnectionIO]
          else {
            val updatedFields = current.map { f =>
              if (f.key == fromKey)
                f.copy(
                  key = toKey,
                  displayLabel = newDisplayLabel.map(_.trim).filter(_.nonEmpty).orElse(f.displayLabel)
                )
              else f
            }
            for {
              tplId <- create(verticalKey, nameOpt, TemplateService.toJson(updatedFields), tenantId)
              migrated <-
                if (fromKey == toKey) 0.pure[ConnectionIO]
                else
                  sql"""update assets
                        set attributes = (attributes - $fromKey) || jsonb_build_object($toKey::text, attributes -> $fromKey),
                            updated_at = now()
                        where tenant_id = $tenantId
                          and vertical = $verticalKey
                          and deleted_at is null
                          and jsonb_exists(attributes, $fromKey)""".update.run
            } yield Some((tplId, migrated, updatedFields))
          }
      }

  /** Atomically migrates an enum/select option value across `assets.attributes` in `tenantId` for `verticalKey` and
    * updates the template's option list (optionally deprecating `fromValue`).
    */
  def migrateOption(
      verticalKey: String,
      fieldKey: String,
      fromValue: String,
      toValue: String,
      deprecateOld: Boolean,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Option[(UUID, Int, List[FieldDef])]] =
    sql"""select name, schema from category_templates
          where vertical_key = $verticalKey and (tenant_id = $tenantId or tenant_id is null)
          order by (tenant_id is not null) desc, version desc limit 1"""
      .query[(Option[String], Json)]
      .option
      .flatMap {
        case None => Option.empty[(UUID, Int, List[FieldDef])].pure[ConnectionIO]
        case Some((nameOpt, schemaJson)) =>
          val current = TemplateService.parseSchema(schemaJson)
          current.find(_.key == fieldKey) match {
            case None => Option.empty[(UUID, Int, List[FieldDef])].pure[ConnectionIO]
            case Some(targetField) =>
              val hasTarget = targetField.options.exists(_.value == toValue)
              val nextMaxOrder = targetField.options.map(_.sortOrder).foldLeft(-1)(math.max) + 1
              val baseOpts = targetField.options.map { o =>
                if (o.value == fromValue && deprecateOld && fromValue != toValue) o.copy(deprecated = true)
                else if (o.value == toValue) o.copy(deprecated = false)
                else o
              }
              val nextOpts =
                if (hasTarget) baseOpts
                else
                  baseOpts :+ TemplateEnumOption(
                    TemplateService.stableOptionId(fieldKey, toValue),
                    toValue,
                    toValue,
                    nextMaxOrder,
                    deprecated = false
                  )
              val updatedFields = current.map(f => if (f.key == fieldKey) f.copy(options = nextOpts) else f)
              for {
                tplId <- create(verticalKey, nameOpt, TemplateService.toJson(updatedFields), tenantId)
                migrated <-
                  if (fromValue == toValue) 0.pure[ConnectionIO]
                  else
                    sql"""update assets
                          set attributes = jsonb_set(attributes, array[$fieldKey::text], to_jsonb($toValue::text), false),
                              updated_at = now()
                          where tenant_id = $tenantId
                            and vertical = $verticalKey
                            and deleted_at is null
                            and attributes ->> $fieldKey = $fromValue""".update.run
              } yield Some((tplId, migrated, updatedFields))
          }
      }

  private implicit class PureOps[A](private val a: A) extends AnyVal {
    def pure[F[_]](implicit F: cats.Applicative[F]): F[A] = F.pure(a)
  }
}
