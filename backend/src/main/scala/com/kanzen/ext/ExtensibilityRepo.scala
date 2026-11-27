package com.kanzen.ext

import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json
import io.circe.syntax._

import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.util.UUID
import scala.util.Try

final case class EnumOption(
    id: String,
    value: String,
    label: String,
    sortOrder: Int = 0,
    deprecated: Boolean = false
)

final case class Tag(id: UUID, name: String, usageCount: Int = 0)
final case class Taxonomy(id: UUID, name: String, appliesTo: String, isSystem: Boolean)
final case class TaxonomyNodeRow(
    id: UUID,
    parentId: Option[UUID],
    name: String,
    sortOrder: Int,
    usageCount: Int
)

final case class CustomFieldDef(
    id: UUID,
    entityType: String,
    key: String,
    label: String,
    `type`: String,
    enumValues: Option[Json],
    sensitive: Boolean,
    displayLabel: Option[String] = None,
    options: List[EnumOption] = Nil,
    required: Boolean = false,
    sortOrder: Int = 0
)

/** F33 / #29 — polymorphic tags across any entity, with distinct usage counts (`asset_tags` + `entity_tags`), deletion
  * guards, and tag merging within `tenantId`.
  */
object TagRepo {
  def createTag(
      name: String,
      slug: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"insert into tags (tenant_id, name, slug) values ($tenantId, $name, $slug) returning id".query[UUID].unique

  def exists(tagId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from tags where id = $tagId and tenant_id = $tenantId)".query[Boolean].unique

  def usageCount(tagId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""select count(*)::int from (
            select 'asset'::text as entity_type, asset_id as entity_id
            from asset_tags
            where tag_id = $tagId and tenant_id = $tenantId
            union
            select entity_type, entity_id
            from entity_tags
            where tag_id = $tagId and tenant_id = $tenantId
          ) u""".query[Int].unique

  def list(tenantId: UUID): ConnectionIO[List[Tag]] =
    sql"""select t.id, t.name,
            (select count(*)::int from (
              select 'asset'::text as entity_type, atg.asset_id as entity_id
              from asset_tags atg
              where atg.tag_id = t.id and atg.tenant_id = $tenantId
              union
              select et.entity_type, et.entity_id
              from entity_tags et
              where et.tag_id = t.id and et.tenant_id = $tenantId
            ) u) as usage_count
          from tags t
          where t.tenant_id = $tenantId
          order by t.name"""
      .query[Tag]
      .to[List]

  def list: ConnectionIO[List[Tag]] = list(Tenant.DefaultId)

  def tagEntity(
      tagId: UUID,
      entityType: String,
      entityId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""insert into entity_tags (tenant_id, tag_id, entity_type, entity_id)
          values ($tenantId, $tagId, $entityType, $entityId) on conflict do nothing""".update.run

  def untagEntity(
      tagId: UUID,
      entityType: String,
      entityId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""delete from entity_tags
          where tag_id = $tagId and entity_type = $entityType and entity_id = $entityId and tenant_id = $tenantId""".update.run

  def tagsFor(
      entityType: String,
      entityId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[String]] =
    sql"""select t.name from entity_tags et join tags t on t.id = et.tag_id
          where et.entity_type = $entityType and et.entity_id = $entityId
            and et.tenant_id = $tenantId and t.tenant_id = $tenantId""".query[String].to[List]

  /** The tags on an entity, with ids (for chip display + removal). */
  def tagsForEntity(
      entityType: String,
      entityId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[Tag]] =
    sql"""select t.id, t.name, 0 as usage_count from entity_tags et join tags t on t.id = et.tag_id
          where et.entity_type = $entityType and et.entity_id = $entityId
            and et.tenant_id = $tenantId and t.tenant_id = $tenantId
          order by t.name"""
      .query[Tag]
      .to[List]

  /** AC3 — every entity carrying a tag (across entity types) within `tenantId`, for search facets. */
  def entitiesWithTag(tagId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[(String, UUID)]] =
    sql"""select entity_type, entity_id from (
            select 'asset'::text as entity_type, asset_id as entity_id
            from asset_tags
            where tag_id = $tagId and tenant_id = $tenantId
            union
            select entity_type, entity_id
            from entity_tags
            where tag_id = $tagId and tenant_id = $tenantId
          ) u""".query[(String, UUID)].to[List]

  /** Guarded deletion: returns `Left(usageCount)` if `usageCount > 0` and `!force`; otherwise deletes links and tag. */
  def deleteGuarded(
      tagId: UUID,
      force: Boolean,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Either[Int, Int]] =
    usageCount(tagId, tenantId).flatMap { count =>
      if (count > 0 && !force) (Left(count): Either[Int, Int]).pure[ConnectionIO]
      else
        for {
          _ <- sql"delete from asset_tags where tag_id = $tagId and tenant_id = $tenantId".update.run
          _ <- sql"delete from entity_tags where tag_id = $tagId and tenant_id = $tenantId".update.run
          n <- sql"delete from tags where id = $tagId and tenant_id = $tenantId".update.run
        } yield Right(n)
    }

  /** Merge `sourceTagId` into `targetTagId` within `tenantId`, transferring all `asset_tags` & `entity_tags` links and
    * deleting `sourceTagId`.
    */
  def merge(
      sourceTagId: UUID,
      targetTagId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    for {
      countBefore <- usageCount(sourceTagId, tenantId)
      _ <- sql"""insert into asset_tags (tenant_id, asset_id, tag_id)
                 select tenant_id, asset_id, $targetTagId
                 from asset_tags
                 where tag_id = $sourceTagId and tenant_id = $tenantId
                 on conflict do nothing""".update.run
      _ <- sql"""insert into entity_tags (tenant_id, tag_id, entity_type, entity_id)
                 select tenant_id, $targetTagId, entity_type, entity_id
                 from entity_tags
                 where tag_id = $sourceTagId and tenant_id = $tenantId
                 on conflict do nothing""".update.run
      _ <- sql"delete from asset_tags where tag_id = $sourceTagId and tenant_id = $tenantId".update.run
      _ <- sql"delete from entity_tags where tag_id = $sourceTagId and tenant_id = $tenantId".update.run
      _ <- sql"delete from tags where id = $sourceTagId and tenant_id = $tenantId".update.run
    } yield countBefore
}

/** F33 / #29 — user-defined infinite taxonomies with rename, reorder (`sort_order`), reparent (cycle-guarded), and safe
  * deletion / reassignment within `tenantId`.
  */
object TaxonomyRepo {
  def create(
      name: String,
      appliesTo: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"insert into taxonomies (tenant_id, name, applies_to) values ($tenantId, $name, $appliesTo) returning id"
      .query[UUID]
      .unique

  def list(tenantId: UUID): ConnectionIO[List[Taxonomy]] =
    sql"select id, name, applies_to, is_system from taxonomies where tenant_id = $tenantId order by name"
      .query[Taxonomy]
      .to[List]

  def list: ConnectionIO[List[Taxonomy]] = list(Tenant.DefaultId)

  def addNode(
      taxonomyId: UUID,
      parentId: Option[UUID],
      name: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    addNodeWithOrder(taxonomyId, parentId, name, None, tenantId)

  def addNodeWithOrder(
      taxonomyId: UUID,
      parentId: Option[UUID],
      name: String,
      sortOrder: Option[Int],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] = {
    val nextOrder = sortOrder match {
      case Some(ord) => ord.pure[ConnectionIO]
      case None =>
        parentId match {
          case Some(pid) =>
            sql"""select coalesce(max(sort_order), -1) + 1 from taxonomy_nodes
                  where taxonomy_id = $taxonomyId and parent_id = $pid and tenant_id = $tenantId""".query[Int].unique
          case None =>
            sql"""select coalesce(max(sort_order), -1) + 1 from taxonomy_nodes
                  where taxonomy_id = $taxonomyId and parent_id is null and tenant_id = $tenantId""".query[Int].unique
        }
    }
    nextOrder.flatMap { ord =>
      sql"""insert into taxonomy_nodes (tenant_id, taxonomy_id, parent_id, name, sort_order)
            values ($tenantId, $taxonomyId, $parentId, $name, $ord) returning id"""
        .query[UUID]
        .unique
    }
  }

  def exists(taxonomyId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from taxonomies where id = $taxonomyId and tenant_id = $tenantId)".query[Boolean].unique

  def nodeExists(nodeId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from taxonomy_nodes where id = $nodeId and tenant_id = $tenantId)".query[Boolean].unique

  def nodeInTaxonomy(taxonomyId: UUID, nodeId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"""select exists(
            select 1 from taxonomy_nodes
            where id = $nodeId and taxonomy_id = $taxonomyId and tenant_id = $tenantId
          )""".query[Boolean].unique

  /** True if `candidateId == rootNodeId` or `candidateId` is inside the subtree rooted at `rootNodeId`. */
  def isInSubtree(
      rootNodeId: UUID,
      candidateId: UUID,
      taxonomyId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Boolean] =
    if (rootNodeId == candidateId) true.pure[ConnectionIO]
    else
      sql"""with recursive sub as (
              select id from taxonomy_nodes
              where id = $rootNodeId and taxonomy_id = $taxonomyId and tenant_id = $tenantId
              union all
              select n.id from taxonomy_nodes n join sub on n.parent_id = sub.id
              where n.taxonomy_id = $taxonomyId and n.tenant_id = $tenantId
            )
            select exists(select 1 from sub where id = $candidateId)""".query[Boolean].unique

  def link(
      nodeId: UUID,
      entityType: String,
      entityId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""insert into entity_taxonomy_links (tenant_id, taxonomy_node_id, entity_type, entity_id)
          values ($tenantId, $nodeId, $entityType, $entityId) on conflict do nothing""".update.run

  def nodes(taxonomyId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[(UUID, Option[UUID], String)]] =
    sql"""select id, parent_id, name from taxonomy_nodes
          where taxonomy_id = $taxonomyId and tenant_id = $tenantId
          order by sort_order asc, name asc"""
      .query[(UUID, Option[UUID], String)]
      .to[List]

  def nodeDetails(taxonomyId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[TaxonomyNodeRow]] =
    sql"""select n.id, n.parent_id, n.name, n.sort_order,
            (select count(*)::int from entity_taxonomy_links l
             where l.taxonomy_node_id = n.id and l.tenant_id = $tenantId) as usage_count
          from taxonomy_nodes n
          where n.taxonomy_id = $taxonomyId and n.tenant_id = $tenantId
          order by n.sort_order asc, n.name asc"""
      .query[TaxonomyNodeRow]
      .to[List]

  def getNodeDetail(
      taxonomyId: UUID,
      nodeId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Option[TaxonomyNodeRow]] =
    sql"""select n.id, n.parent_id, n.name, n.sort_order,
            (select count(*)::int from entity_taxonomy_links l
             where l.taxonomy_node_id = n.id and l.tenant_id = $tenantId) as usage_count
          from taxonomy_nodes n
          where n.id = $nodeId and n.taxonomy_id = $taxonomyId and n.tenant_id = $tenantId"""
      .query[TaxonomyNodeRow]
      .option

  def updateNode(
      taxonomyId: UUID,
      nodeId: UUID,
      nameOpt: Option[String],
      sortOrderOpt: Option[Int],
      parentIdOpt: Option[UUID],
      clearParent: Boolean,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Option[TaxonomyNodeRow]] =
    getNodeDetail(taxonomyId, nodeId, tenantId).flatMap {
      case None => Option.empty[TaxonomyNodeRow].pure[ConnectionIO]
      case Some(cur) =>
        val nextName = nameOpt.map(_.trim).filter(_.nonEmpty).getOrElse(cur.name)
        val nextOrder = sortOrderOpt.getOrElse(cur.sortOrder)
        val nextParent =
          if (clearParent) None
          else if (parentIdOpt.isDefined) parentIdOpt
          else cur.parentId
        sql"""update taxonomy_nodes
              set name = $nextName, sort_order = $nextOrder, parent_id = $nextParent
              where id = $nodeId and taxonomy_id = $taxonomyId and tenant_id = $tenantId""".update.run *>
          getNodeDetail(taxonomyId, nodeId, tenantId)
    }

  /** Safe taxonomy node deletion:
    *   - If node has child nodes or `entity_taxonomy_links` and neither `reassignToNodeId` nor `force` is set, returns
    *     `Left((childCount, linkCount))` so API returns `409 Conflict`.
    *   - If `reassignToNodeId` is set, reparents direct children and moves links to `reassignToNodeId`, then deletes.
    *   - If `force = true`, promotes direct children to `node.parentId`, deletes links on `nodeId`, and deletes
    *     `nodeId`.
    */
  def deleteNodeSafe(
      taxonomyId: UUID,
      nodeId: UUID,
      reassignToNodeId: Option[UUID],
      force: Boolean,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Option[Either[(Int, Int), (Int, Int)]]] =
    getNodeDetail(taxonomyId, nodeId, tenantId).flatMap {
      case None => Option.empty[Either[(Int, Int), (Int, Int)]].pure[ConnectionIO]
      case Some(cur) =>
        for {
          childCount <-
            sql"""select count(*)::int from taxonomy_nodes
                  where parent_id = $nodeId and taxonomy_id = $taxonomyId and tenant_id = $tenantId""".query[Int].unique
          linkCount = cur.usageCount
          res <-
            if ((childCount > 0 || linkCount > 0) && reassignToNodeId.isEmpty && !force)
              Some(Left((childCount, linkCount)): Either[(Int, Int), (Int, Int)]).pure[ConnectionIO]
            else
              reassignToNodeId match {
                case Some(targetId) =>
                  for {
                    _ <-
                      sql"""update taxonomy_nodes set parent_id = $targetId
                            where parent_id = $nodeId and taxonomy_id = $taxonomyId and tenant_id = $tenantId""".update.run
                    _ <-
                      sql"""insert into entity_taxonomy_links (tenant_id, taxonomy_node_id, entity_type, entity_id)
                            select tenant_id, $targetId, entity_type, entity_id
                            from entity_taxonomy_links
                            where taxonomy_node_id = $nodeId and tenant_id = $tenantId
                            on conflict do nothing""".update.run
                    _ <-
                      sql"delete from entity_taxonomy_links where taxonomy_node_id = $nodeId and tenant_id = $tenantId".update.run
                    _ <-
                      sql"delete from taxonomy_nodes where id = $nodeId and taxonomy_id = $taxonomyId and tenant_id = $tenantId".update.run
                  } yield Some(Right((childCount, linkCount)): Either[(Int, Int), (Int, Int)])
                case None =>
                  for {
                    _ <-
                      sql"""update taxonomy_nodes set parent_id = ${cur.parentId}
                            where parent_id = $nodeId and taxonomy_id = $taxonomyId and tenant_id = $tenantId""".update.run
                    _ <-
                      sql"delete from entity_taxonomy_links where taxonomy_node_id = $nodeId and tenant_id = $tenantId".update.run
                    _ <-
                      sql"delete from taxonomy_nodes where id = $nodeId and taxonomy_id = $taxonomyId and tenant_id = $tenantId".update.run
                  } yield Some(Right((childCount, linkCount)): Either[(Int, Int), (Int, Int)])
              }
        } yield res
    }

  /** The taxonomy nodes an entity is linked to within `tenantId`. */
  def linksFor(
      entityType: String,
      entityId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[(UUID, String)]] =
    sql"""select n.id, n.name from entity_taxonomy_links l join taxonomy_nodes n on n.id = l.taxonomy_node_id
          where l.entity_type = $entityType and l.entity_id = $entityId
            and l.tenant_id = $tenantId and n.tenant_id = $tenantId"""
      .query[(UUID, String)]
      .to[List]
}

/** F33 / #29 — typed custom-field definitions (including `enum` / `select` options with stable IDs, deprecation,
  * `display_label`, and atomic JSONB key/option migrations across host entities within `tenantId`).
  */
object CustomFieldRepo {

  def stableOptionId(fieldKey: String, value: String): String =
    UUID.nameUUIDFromBytes(s"cf-opt:$fieldKey:${value.trim.toLowerCase}".getBytes(StandardCharsets.UTF_8)).toString

  def normalizeOptions(
      fieldKey: String,
      optionsOpt: Option[List[EnumOption]],
      legacyValuesOpt: Option[Json]
  ): List[EnumOption] = {
    val raw: List[EnumOption] = optionsOpt match {
      case Some(opts) if opts.nonEmpty => opts
      case _ =>
        legacyValuesOpt.flatMap(_.asArray).toList.flatten.zipWithIndex.flatMap { case (j, idx) =>
          j.asString.map(_.trim).filter(_.nonEmpty).map { v =>
            EnumOption(stableOptionId(fieldKey, v), v, v, idx, deprecated = false)
          }
        }
    }
    raw.zipWithIndex
      .flatMap { case (o, idx) =>
        val v = o.value.trim
        if (v.isEmpty) None
        else {
          val lbl = if (o.label.trim.isEmpty) v else o.label.trim
          val id = if (o.id.trim.isEmpty) stableOptionId(fieldKey, v) else o.id.trim
          val ord = if (o.sortOrder == 0 && idx > 0) idx else o.sortOrder
          Some(EnumOption(id, v, lbl, ord, o.deprecated))
        }
      }
      .sortBy(o => (o.sortOrder, o.label.toLowerCase))
  }

  def parseOptionsJson(fieldKey: String, optionsJson: Json, legacyJson: Option[Json]): List[EnumOption] = {
    val parsedFromOptions = optionsJson.asArray.toList.flatten.zipWithIndex.flatMap { case (item, idx) =>
      val c = item.hcursor
      c.get[String]("value").toOption.map(_.trim).filter(_.nonEmpty).map { v =>
        val id = c.get[String]("id").toOption.map(_.trim).filter(_.nonEmpty).getOrElse(stableOptionId(fieldKey, v))
        val lbl = c.get[String]("label").toOption.map(_.trim).filter(_.nonEmpty).getOrElse(v)
        val ord = c.get[Int]("sortOrder").toOption.getOrElse(idx)
        val dep = c.get[Boolean]("deprecated").toOption.getOrElse(false)
        EnumOption(id, v, lbl, ord, dep)
      }
    }
    if (parsedFromOptions.nonEmpty) parsedFromOptions.sortBy(o => (o.sortOrder, o.label.toLowerCase))
    else normalizeOptions(fieldKey, None, legacyJson)
  }

  def optionsToJson(opts: List[EnumOption]): Json =
    Json.fromValues(
      opts.map(o =>
        Json.obj(
          "id" -> o.id.asJson,
          "value" -> o.value.asJson,
          "label" -> o.label.asJson,
          "sortOrder" -> o.sortOrder.asJson,
          "deprecated" -> o.deprecated.asJson
        )
      )
    )

  def activeValuesToJson(opts: List[EnumOption]): Option[Json] =
    if (opts.isEmpty) None
    else Some(Json.fromValues(opts.filterNot(_.deprecated).map(o => Json.fromString(o.value))))

  private type Row = (UUID, String, String, String, String, Option[Json], Boolean, Option[String], Json, Boolean, Int)

  private def toModel(r: Row): CustomFieldDef = {
    val (id, et, key, lbl, typ, enumVals, sens, disp, enumOptsJson, req, ord) = r
    val opts = parseOptionsJson(key, enumOptsJson, enumVals)
    val effectiveEnumVals = if (opts.nonEmpty) activeValuesToJson(opts) else enumVals
    CustomFieldDef(id, et, key, lbl, typ, effectiveEnumVals, sens, disp.orElse(Some(lbl)), opts, req, ord)
  }

  private val selectCols =
    fr"""select id, entity_type, key, label, type, enum_values, sensitive, display_label, enum_options, required, sort_order
         from custom_field_definitions"""

  private def hostTableOf(entityType: String): Option[Fragment] = entityType match {
    case "asset" => Some(fr"assets")
    case "vendor" => Some(fr"vendors")
    case "product" => Some(fr"products")
    case _ => None
  }

  private def rewriteHostOptionValue(
      entityType: String,
      fieldKey: String,
      fromValue: String,
      toValue: String,
      tenantId: UUID
  ): ConnectionIO[Int] =
    if (fromValue == toValue) 0.pure[ConnectionIO]
    else
      hostTableOf(entityType) match {
        case None => 0.pure[ConnectionIO]
        case Some(tbl) =>
          (fr"update" ++ tbl ++
            fr"""set attributes = jsonb_set(attributes, array[$fieldKey::text], to_jsonb($toValue::text), false)
                 where tenant_id = $tenantId and deleted_at is null and attributes ->> $fieldKey = $fromValue""").update.run
      }

  private def rewriteHostKey(
      entityType: String,
      oldKey: String,
      newKey: String,
      tenantId: UUID
  ): ConnectionIO[Int] =
    if (oldKey == newKey) 0.pure[ConnectionIO]
    else
      hostTableOf(entityType) match {
        case None => 0.pure[ConnectionIO]
        case Some(tbl) =>
          (fr"update" ++ tbl ++
            fr"""set attributes = (attributes - $oldKey) || jsonb_build_object($newKey::text, attributes -> $oldKey)
                 where tenant_id = $tenantId and deleted_at is null and jsonb_exists(attributes, $oldKey)""").update.run
      }

  def create(
      ownerId: UUID,
      entityType: String,
      key: String,
      label: String,
      typ: String,
      enumValues: Option[Json],
      sensitive: Boolean,
      tenantId: UUID = Tenant.DefaultId,
      displayLabel: Option[String] = None,
      options: Option[List[EnumOption]] = None,
      required: Boolean = false,
      sortOrder: Int = 0
  ): ConnectionIO[CustomFieldDef] = {
    val normOpts = normalizeOptions(key, options, enumValues)
    val optsJson = optionsToJson(normOpts)
    val effectiveEnumValues = if (normOpts.nonEmpty) activeValuesToJson(normOpts) else enumValues
    val disp = displayLabel.map(_.trim).filter(_.nonEmpty).getOrElse(label)
    sql"""insert into custom_field_definitions
            (tenant_id, owner_id, entity_type, key, label, display_label, type, enum_values, enum_options, sensitive, required, sort_order)
          values
            ($tenantId, $ownerId, $entityType, $key, $label, $disp, $typ, $effectiveEnumValues, $optsJson, $sensitive, $required, $sortOrder)
          returning id, entity_type, key, label, type, enum_values, sensitive, display_label, enum_options, required, sort_order"""
      .query[Row]
      .unique
      .map(toModel)
  }

  def get(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[CustomFieldDef]] =
    (selectCols ++ fr"where id = $id and tenant_id = $tenantId").query[Row].option.map(_.map(toModel))

  def listFor(entityType: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[CustomFieldDef]] =
    (selectCols ++ fr"where entity_type = $entityType and tenant_id = $tenantId order by sort_order asc, label asc")
      .query[Row]
      .to[List]
      .map(_.map(toModel))

  def update(
      id: UUID,
      labelOpt: Option[String],
      displayLabelOpt: Option[String],
      sensitiveOpt: Option[Boolean],
      requiredOpt: Option[Boolean],
      sortOrderOpt: Option[Int],
      optionsOpt: Option[List[EnumOption]],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Option[(CustomFieldDef, Int)]] =
    get(id, tenantId).flatMap {
      case None => Option.empty[(CustomFieldDef, Int)].pure[ConnectionIO]
      case Some(cur) =>
        val nextLabel = labelOpt.map(_.trim).filter(_.nonEmpty).getOrElse(cur.label)
        val nextDisp = displayLabelOpt
          .map(_.trim)
          .filter(_.nonEmpty)
          .orElse(labelOpt.map(_.trim).filter(_.nonEmpty))
          .orElse(cur.displayLabel)
          .getOrElse(nextLabel)
        val nextSens = sensitiveOpt.getOrElse(cur.sensitive)
        val nextReq = requiredOpt.getOrElse(cur.required)
        val nextOrd = sortOrderOpt.getOrElse(cur.sortOrder)
        val nextOpts = optionsOpt.fold(cur.options)(raw => normalizeOptions(cur.key, Some(raw), None))
        // Detect any in-place option value rename by matching stable option IDs!
        val prevById = cur.options.map(o => o.id -> o.value).toMap
        val valueRenames = nextOpts.flatMap { o =>
          prevById.get(o.id).filter(_ != o.value).map(oldVal => (oldVal, o.value))
        }
        val optsJson = optionsToJson(nextOpts)
        val enumVals = if (nextOpts.nonEmpty) activeValuesToJson(nextOpts) else cur.enumValues
        for {
          migratedCounts <- valueRenames.traverse { case (oldV, newV) =>
            rewriteHostOptionValue(cur.entityType, cur.key, oldV, newV, tenantId)
          }
          _ <-
            sql"""update custom_field_definitions
                  set label = $nextLabel,
                      display_label = $nextDisp,
                      sensitive = $nextSens,
                      required = $nextReq,
                      sort_order = $nextOrd,
                      enum_options = $optsJson,
                      enum_values = $enumVals,
                      updated_at = now()
                  where id = $id and tenant_id = $tenantId""".update.run
          updated <- get(id, tenantId)
        } yield updated.map(u => (u, migratedCounts.sum))
    }

  def migrateOption(
      id: UUID,
      fromValue: String,
      toValue: String,
      deprecateOld: Boolean,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Option[(CustomFieldDef, Int)]] =
    get(id, tenantId).flatMap {
      case None => Option.empty[(CustomFieldDef, Int)].pure[ConnectionIO]
      case Some(cur) =>
        val hasTarget = cur.options.exists(_.value == toValue)
        val nextMaxOrd = cur.options.map(_.sortOrder).foldLeft(-1)(math.max) + 1
        val updatedExisting = cur.options.map { o =>
          if (o.value == fromValue && deprecateOld && fromValue != toValue) o.copy(deprecated = true)
          else if (o.value == toValue) o.copy(deprecated = false)
          else o
        }
        val nextOpts =
          if (hasTarget) updatedExisting
          else
            updatedExisting :+ EnumOption(
              stableOptionId(cur.key, toValue),
              toValue,
              toValue,
              nextMaxOrd,
              deprecated = false
            )
        val optsJson = optionsToJson(nextOpts)
        val enumVals = activeValuesToJson(nextOpts)
        for {
          migrated <- rewriteHostOptionValue(cur.entityType, cur.key, fromValue, toValue, tenantId)
          _ <-
            sql"""update custom_field_definitions
                  set enum_options = $optsJson, enum_values = $enumVals, updated_at = now()
                  where id = $id and tenant_id = $tenantId""".update.run
          after <- get(id, tenantId)
        } yield after.map(a => (a, migrated))
    }

  def renameKey(
      id: UUID,
      newKey: String,
      newDisplayLabel: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Option[(String, CustomFieldDef, Int)]] =
    get(id, tenantId).flatMap {
      case None => Option.empty[(String, CustomFieldDef, Int)].pure[ConnectionIO]
      case Some(cur) =>
        sql"""select exists(
                select 1 from custom_field_definitions
                where tenant_id = $tenantId and entity_type = ${cur.entityType} and key = $newKey and id <> $id
              )""".query[Boolean].unique.flatMap {
          case true => Option.empty[(String, CustomFieldDef, Int)].pure[ConnectionIO]
          case false =>
            val nextDisp = newDisplayLabel.map(_.trim).filter(_.nonEmpty).orElse(cur.displayLabel).getOrElse(cur.label)
            for {
              migrated <- rewriteHostKey(cur.entityType, cur.key, newKey, tenantId)
              _ <-
                sql"""update custom_field_definitions
                      set key = $newKey, display_label = $nextDisp, updated_at = now()
                      where id = $id and tenant_id = $tenantId""".update.run
              after <- get(id, tenantId)
            } yield after.map(a => (cur.key, a, migrated))
        }
    }

  def delete(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"delete from custom_field_definitions where id = $id and tenant_id = $tenantId".update.run

  /** AC5 — the keys a non-Principal must not see for an entity type within `tenantId`. */
  def sensitiveKeys(entityType: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[String]] =
    sql"select key from custom_field_definitions where entity_type = $entityType and tenant_id = $tenantId and sensitive"
      .query[String]
      .to[List]
}

/** Runtime validation of entity `attributes` against tenant `CustomFieldDef` definitions (#29 AC1). */
object CustomFieldValidator {
  def validate(attrs: Json, defs: List[CustomFieldDef]): List[String] = {
    val obj = attrs.asObject.map(_.toMap).getOrElse(Map.empty[String, Json])
    defs.flatMap { d =>
      obj.get(d.key) match {
        case None =>
          if (d.required) List(s"missing required custom field: ${d.key}") else Nil
        case Some(v) if v.isNull =>
          if (d.required) List(s"missing required custom field: ${d.key}") else Nil
        case Some(v) =>
          d.`type` match {
            case "text" | "string" =>
              if (v.isString) Nil else List(s"wrong type for ${d.key}: expected text")
            case "number" | "money" =>
              if (v.isNumber) Nil else List(s"wrong type for ${d.key}: expected ${d.`type`}")
            case "bool" =>
              if (v.isBoolean) Nil else List(s"wrong type for ${d.key}: expected bool")
            case "date" =>
              if (v.asString.exists(s => Try(LocalDate.parse(s.trim)).isSuccess)) Nil
              else List(s"wrong type for ${d.key}: expected date")
            case "url" =>
              if (v.asString.exists(s => s.startsWith("http://") || s.startsWith("https://"))) Nil
              else List(s"wrong type for ${d.key}: expected url")
            case "enum" | "select" =>
              v.asString match {
                case None => List(s"wrong type for ${d.key}: expected ${d.`type`}")
                case Some(raw) =>
                  val s = raw.trim
                  if (d.options.isEmpty) Nil
                  else
                    d.options.find(_.value == s) match {
                      case Some(opt) if opt.deprecated => List(s"deprecated option '$s' for ${d.key}")
                      case Some(_) => Nil
                      case None =>
                        val active = d.options.filterNot(_.deprecated).map(_.value).mkString(", ")
                        List(s"invalid option '$s' for ${d.key}: allowed [$active]")
                    }
              }
            case _ => Nil
          }
      }
    }
  }
}

/** F33 — `attributes` helpers: strip sensitive custom-field keys for non-Principal readers (AC5). */
object Attributes {
  def strip(attributes: Json, sensitiveKeys: List[String]): Json =
    attributes.asObject match {
      case Some(o) => Json.fromJsonObject(sensitiveKeys.foldLeft(o)((acc, k) => acc.remove(k)))
      case None => attributes
    }
}
