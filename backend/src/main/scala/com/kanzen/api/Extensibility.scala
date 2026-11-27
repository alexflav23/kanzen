package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Action, Actions, Authz}
import com.kanzen.ext.{
  CustomFieldDef,
  CustomFieldRepo,
  EnumOption,
  Tag,
  TagRepo,
  Taxonomy,
  TaxonomyNodeRow,
  TaxonomyRepo
}
import doobie.ConnectionIO
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.util.UUID

/** F33 / #29 — extensibility: polymorphic tags (with usage counts, deletion guard & merge), user-defined infinite
  * taxonomies (with rename, reorder, reparent & safe delete), and typed custom-field definitions (`enum`/`select`
  * options with stable IDs, `displayLabel`, deprecation, and atomic JSONB option/key migrations).
  */
object Extensibility {
  private type Out[A] = Either[(StatusCode, ApiError), A]
  private val ENTITIES = Set("asset", "vendor", "product", "person", "property", "document", "list_item")
  private val TYPES = Set("text", "string", "number", "money", "date", "bool", "enum", "select", "url")

  final case class TagView(id: UUID, name: String, usageCount: Int = 0)
  final case class CreateTagReq(name: String)
  final case class TagLinkReq(tagId: UUID, entityType: String, entityId: UUID)
  final case class TaggedEntity(entityType: String, entityId: UUID)
  final case class MergeTagReq(mergeIntoTagId: UUID)
  final case class MergeTagResult(deletedTagId: UUID, targetTagId: UUID, migratedCount: Int)

  final case class TaxonomyView(id: UUID, name: String, appliesTo: String, isSystem: Boolean)
  final case class CreateTaxonomyReq(name: String, appliesTo: String)
  final case class NodeReq(parentId: Option[UUID], name: String, sortOrder: Option[Int] = None)
  final case class NodeView(
      id: UUID,
      parentId: Option[UUID],
      name: String,
      sortOrder: Int = 0,
      usageCount: Int = 0
  )
  final case class UpdateNodeReq(
      name: Option[String] = None,
      sortOrder: Option[Int] = None,
      parentId: Option[UUID] = None,
      clearParent: Option[Boolean] = None
  )
  final case class DeleteNodeResult(deletedNodeId: UUID, reassignedChildren: Int, migratedLinks: Int)
  final case class TaxonomyLinkReq(nodeId: UUID, entityType: String, entityId: UUID)

  final case class CustomFieldView(
      id: UUID,
      entityType: String,
      key: String,
      label: String,
      `type`: String,
      enumValues: Option[List[String]],
      sensitive: Boolean,
      displayLabel: Option[String] = None,
      options: List[EnumOption] = Nil,
      required: Boolean = false,
      sortOrder: Int = 0
  )
  final case class CreateFieldReq(
      entityType: String,
      key: String,
      label: String,
      `type`: String,
      enumValues: Option[List[String]] = None,
      sensitive: Option[Boolean] = None,
      displayLabel: Option[String] = None,
      options: Option[List[EnumOption]] = None,
      required: Option[Boolean] = None,
      sortOrder: Option[Int] = None
  )
  final case class UpdateFieldReq(
      label: Option[String] = None,
      displayLabel: Option[String] = None,
      sensitive: Option[Boolean] = None,
      required: Option[Boolean] = None,
      sortOrder: Option[Int] = None,
      options: Option[List[EnumOption]] = None
  )
  final case class MigrateFieldOptionReq(
      fromValue: String,
      toValue: String,
      deprecateOld: Option[Boolean] = None
  )
  final case class FieldMigrationResult(
      field: CustomFieldView,
      fromValue: String,
      toValue: String,
      recordsMigrated: Int
  )
  final case class RenameFieldKeyReq(newKey: String, newDisplayLabel: Option[String] = None)
  final case class RenameFieldKeyResult(
      field: CustomFieldView,
      oldKey: String,
      newKey: String,
      recordsMigrated: Int
  )
  final case class Ok(ok: Boolean)

  private def enums(j: Option[Json]): Option[List[String]] = j.flatMap(_.asArray).map(_.flatMap(_.asString).toList)
  private def tv(t: Tag): TagView = TagView(t.id, t.name, t.usageCount)
  private def xv(t: Taxonomy): TaxonomyView = TaxonomyView(t.id, t.name, t.appliesTo, t.isSystem)
  private def nv(n: TaxonomyNodeRow): NodeView = NodeView(n.id, n.parentId, n.name, n.sortOrder, n.usageCount)
  private def cv(d: CustomFieldDef): CustomFieldView =
    CustomFieldView(
      d.id,
      d.entityType,
      d.key,
      d.label,
      d.`type`,
      enums(d.enumValues),
      d.sensitive,
      d.displayLabel,
      d.options,
      d.required,
      d.sortOrder
    )

  private val forbidden: (StatusCode, ApiError) = (StatusCode.Forbidden, ApiError(403, "forbidden", "no access"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "not found"))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private def conflict(code: String, m: String): (StatusCode, ApiError) =
    (StatusCode.Conflict, ApiError(409, code, m))

  private def gate[A](p: Principal, action: Action)(q: ConnectionIO[A]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(a => if (a.can(action)) q.map(Right(_): Out[A]) else (Left(forbidden): Out[A]).pure[ConnectionIO])

  private def gateWrite[A](
      p: Principal,
      action: Action,
      auditAction: String,
      targetType: String,
      targetId: Option[UUID] = None,
      deniedDetail: Json = Json.obj()
  )(q: ConnectionIO[Out[A]]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(a =>
        if (a.can(action)) q
        else MutationBoundary.deny(p, auditAction, targetType, targetId, deniedDetail, forbidden)
      )

  // ---- tags -------------------------------------------------------------------------------
  def tags(xa: Transactor[IO], p: Principal): IO[Out[List[TagView]]] =
    gate(p, Actions.byKey("tag:view"))(TagRepo.list(p.tenantId).map(_.map(tv))).transact(xa)

  def createTag(xa: Transactor[IO], p: Principal, r: CreateTagReq): IO[Out[TagView]] =
    if (r.name.trim.isEmpty) IO.pure(Left(badReq("name required")))
    else
      gateWrite(
        p,
        Actions.byKey("tag:create"),
        "tag.create",
        "tag",
        deniedDetail = Json.obj("name" -> r.name.asJson)
      )(
        MutationBoundary
          .auditedResult(p, "tag.create", "tag")(
            TagRepo.createTag(r.name.trim, None, p.tenantId).map(id => TagView(id, r.name.trim, 0))
          )(
            targetIdOf = v => Some(v.id),
            detailOf = v => Json.obj("name" -> v.name.asJson)
          )
          .map(Right(_): Out[TagView])
      ).transact(xa)

  def deleteTag(
      xa: Transactor[IO],
      p: Principal,
      tagId: UUID,
      force: Option[Boolean] = None,
      mergeIntoTagId: Option[UUID] = None
  ): IO[Out[Ok]] =
    if (mergeIntoTagId.contains(tagId)) IO.pure(Left(badReq("cannot merge tag into itself")))
    else
      gateWrite(
        p,
        Actions.byKey("tag:delete"),
        "tag.delete",
        "tag",
        Some(tagId),
        Json.obj("force" -> force.asJson, "mergeIntoTagId" -> mergeIntoTagId.asJson)
      )(
        for {
          exists <- TagRepo.exists(tagId, p.tenantId)
          targetOk <- mergeIntoTagId.fold(true.pure[ConnectionIO])(tid => TagRepo.exists(tid, p.tenantId))
          res <-
            if (!exists || !targetOk) (Left(notFound): Out[Ok]).pure[ConnectionIO]
            else
              mergeIntoTagId match {
                case Some(targetId) =>
                  MutationBoundary
                    .auditedResult(p, "tag.merge_delete", "tag")(
                      TagRepo.merge(tagId, targetId, p.tenantId)
                    )(
                      targetIdOf = _ => Some(tagId),
                      detailOf =
                        migrated => Json.obj("mergeIntoTagId" -> targetId.asJson, "migratedCount" -> migrated.asJson)
                    )
                    .as(Right(Ok(true)): Out[Ok])
                case None =>
                  TagRepo.deleteGuarded(tagId, force.getOrElse(false), p.tenantId).flatMap {
                    case Left(inUseCount) =>
                      (Left(
                        conflict(
                          "tag_in_use",
                          s"Tag is in use on $inUseCount record(s); pass force=true or mergeIntoTagId to proceed."
                        )
                      ): Out[Ok]).pure[ConnectionIO]
                    case Right(_) =>
                      MutationBoundary
                        .audited(
                          p,
                          "tag.delete",
                          "tag",
                          Some(tagId),
                          Json.obj("force" -> force.getOrElse(false).asJson)
                        )(Ok(true).pure[ConnectionIO])
                        .map(Right(_): Out[Ok])
                  }
              }
        } yield res
      ).transact(xa)

  def mergeTag(xa: Transactor[IO], p: Principal, tagId: UUID, r: MergeTagReq): IO[Out[MergeTagResult]] =
    if (tagId == r.mergeIntoTagId) IO.pure(Left(badReq("cannot merge tag into itself")))
    else
      gateWrite(
        p,
        Actions.byKey("tag:delete"),
        "tag.merge",
        "tag",
        Some(tagId),
        Json.obj("mergeIntoTagId" -> r.mergeIntoTagId.asJson)
      )(
        for {
          srcExists <- TagRepo.exists(tagId, p.tenantId)
          dstExists <- TagRepo.exists(r.mergeIntoTagId, p.tenantId)
          res <-
            if (!srcExists || !dstExists) (Left(notFound): Out[MergeTagResult]).pure[ConnectionIO]
            else
              MutationBoundary
                .auditedResult(p, "tag.merge", "tag")(
                  TagRepo
                    .merge(tagId, r.mergeIntoTagId, p.tenantId)
                    .map(cnt => MergeTagResult(tagId, r.mergeIntoTagId, cnt))
                )(
                  targetIdOf = _ => Some(tagId),
                  detailOf =
                    mr => Json.obj("targetTagId" -> mr.targetTagId.asJson, "migratedCount" -> mr.migratedCount.asJson)
                )
                .map(Right(_): Out[MergeTagResult])
        } yield res
      ).transact(xa)

  def tagEntity(xa: Transactor[IO], p: Principal, r: TagLinkReq): IO[Out[Ok]] =
    if (!ENTITIES.contains(r.entityType)) IO.pure(Left(badReq(s"entityType must be one of ${ENTITIES.mkString(", ")}")))
    else
      gateWrite(
        p,
        Actions.byKey("tag:edit"),
        "tag.link",
        "tag",
        Some(r.tagId),
        Json.obj("entityType" -> r.entityType.asJson, "entityId" -> r.entityId.asJson)
      )(
        TagRepo.exists(r.tagId, p.tenantId).flatMap {
          case false => (Left(notFound): Out[Ok]).pure[ConnectionIO]
          case true =>
            MutationBoundary
              .audited(
                p,
                "tag.link",
                "tag",
                Some(r.tagId),
                Json.obj("entityType" -> r.entityType.asJson, "entityId" -> r.entityId.asJson)
              )(TagRepo.tagEntity(r.tagId, r.entityType, r.entityId, p.tenantId).as(Ok(true)))
              .map(Right(_): Out[Ok])
        }
      ).transact(xa)

  def entitiesWithTag(xa: Transactor[IO], p: Principal, tagId: UUID): IO[Out[List[TaggedEntity]]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        if (!a.can(Actions.byKey("tag:view"))) (Left(forbidden): Out[List[TaggedEntity]]).pure[ConnectionIO]
        else
          TagRepo.exists(tagId, p.tenantId).flatMap {
            case false => (Left(notFound): Out[List[TaggedEntity]]).pure[ConnectionIO]
            case true =>
              TagRepo
                .entitiesWithTag(tagId, p.tenantId)
                .map(es => Right(es.map { case (t, i) => TaggedEntity(t, i) }): Out[List[TaggedEntity]])
          }
      }
      .transact(xa)

  /** The tags on a given entity (asset/property/…) — for chip display + removal. */
  def tagsForEntity(xa: Transactor[IO], p: Principal, entityType: String, entityId: UUID): IO[Out[List[TagView]]] =
    if (!ENTITIES.contains(entityType)) IO.pure(Left(badReq(s"entityType must be one of ${ENTITIES.mkString(", ")}")))
    else
      gate(p, Actions.byKey("tag:view"))(TagRepo.tagsForEntity(entityType, entityId, p.tenantId).map(_.map(tv)))
        .transact(xa)

  def untagEntity(xa: Transactor[IO], p: Principal, tagId: UUID, entityType: String, entityId: UUID): IO[Out[Ok]] =
    if (!ENTITIES.contains(entityType)) IO.pure(Left(badReq(s"entityType must be one of ${ENTITIES.mkString(", ")}")))
    else
      gateWrite(
        p,
        Actions.byKey("tag:edit"),
        "tag.unlink",
        "tag",
        Some(tagId),
        Json.obj("entityType" -> entityType.asJson, "entityId" -> entityId.asJson)
      )(
        TagRepo.exists(tagId, p.tenantId).flatMap {
          case false => (Left(notFound): Out[Ok]).pure[ConnectionIO]
          case true =>
            MutationBoundary
              .audited(
                p,
                "tag.unlink",
                "tag",
                Some(tagId),
                Json.obj("entityType" -> entityType.asJson, "entityId" -> entityId.asJson)
              )(TagRepo.untagEntity(tagId, entityType, entityId, p.tenantId).as(Ok(true)))
              .map(Right(_): Out[Ok])
        }
      ).transact(xa)

  // ---- taxonomies -------------------------------------------------------------------------
  def taxonomies(xa: Transactor[IO], p: Principal): IO[Out[List[TaxonomyView]]] =
    gate(p, Actions.byKey("taxonomy:view"))(TaxonomyRepo.list(p.tenantId).map(_.map(xv))).transact(xa)

  def createTaxonomy(xa: Transactor[IO], p: Principal, r: CreateTaxonomyReq): IO[Out[TaxonomyView]] =
    if (r.name.trim.isEmpty) IO.pure(Left(badReq("name required")))
    else
      gateWrite(
        p,
        Actions.byKey("taxonomy:create"),
        "taxonomy.create",
        "taxonomy",
        deniedDetail = Json.obj("name" -> r.name.asJson, "appliesTo" -> r.appliesTo.asJson)
      )(
        MutationBoundary
          .auditedResult(p, "taxonomy.create", "taxonomy")(
            TaxonomyRepo
              .create(r.name.trim, r.appliesTo, p.tenantId)
              .map(id => TaxonomyView(id, r.name.trim, r.appliesTo, isSystem = false))
          )(
            targetIdOf = v => Some(v.id),
            detailOf = v => Json.obj("name" -> v.name.asJson, "appliesTo" -> v.appliesTo.asJson)
          )
          .map(Right(_): Out[TaxonomyView])
      ).transact(xa)

  def nodes(xa: Transactor[IO], p: Principal, taxonomyId: UUID): IO[Out[List[NodeView]]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        if (!a.can(Actions.byKey("taxonomy:view"))) (Left(forbidden): Out[List[NodeView]]).pure[ConnectionIO]
        else
          TaxonomyRepo.exists(taxonomyId, p.tenantId).flatMap {
            case false => (Left(notFound): Out[List[NodeView]]).pure[ConnectionIO]
            case true =>
              TaxonomyRepo
                .nodeDetails(taxonomyId, p.tenantId)
                .map(ns => Right(ns.map(nv)): Out[List[NodeView]])
          }
      }
      .transact(xa)

  def addNode(xa: Transactor[IO], p: Principal, taxonomyId: UUID, r: NodeReq): IO[Out[NodeView]] =
    if (r.name.trim.isEmpty) IO.pure(Left(badReq("node name required")))
    else {
      val tx = for {
        a <- Authz.forUser(p.userId, p.role, p.tenantId)
        exists <- TaxonomyRepo.exists(taxonomyId, p.tenantId)
        parentOk <- r.parentId.fold(true.pure[ConnectionIO])(pid =>
          TaxonomyRepo.nodeInTaxonomy(taxonomyId, pid, p.tenantId)
        )
        res <-
          if (!a.can(Actions.byKey("taxonomy:create")))
            MutationBoundary.deny[ApiError, NodeView](
              p,
              "taxonomy.add_node",
              "taxonomy",
              Some(taxonomyId),
              Json.obj("name" -> r.name.asJson),
              forbidden
            )
          else if (!exists || !parentOk) (Left(notFound): Out[NodeView]).pure[ConnectionIO]
          else
            MutationBoundary
              .auditedResult(p, "taxonomy.add_node", "taxonomy_node")(
                for {
                  id <- TaxonomyRepo.addNodeWithOrder(taxonomyId, r.parentId, r.name.trim, r.sortOrder, p.tenantId)
                  detail <- TaxonomyRepo.getNodeDetail(taxonomyId, id, p.tenantId)
                } yield detail.map(nv).getOrElse(NodeView(id, r.parentId, r.name.trim, r.sortOrder.getOrElse(0), 0))
              )(
                targetIdOf = v => Some(v.id),
                detailOf = v =>
                  Json.obj(
                    "taxonomyId" -> taxonomyId.asJson,
                    "name" -> v.name.asJson,
                    "sortOrder" -> v.sortOrder.asJson
                  )
              )
              .map(Right(_): Out[NodeView])
      } yield res
      tx.transact(xa)
    }

  def updateNode(
      xa: Transactor[IO],
      p: Principal,
      taxonomyId: UUID,
      nodeId: UUID,
      r: UpdateNodeReq
  ): IO[Out[NodeView]] =
    if (r.name.exists(_.trim.isEmpty)) IO.pure(Left(badReq("node name cannot be empty")))
    else if (r.parentId.contains(nodeId)) IO.pure(Left(badReq("cannot parent a node under itself")))
    else {
      val detail = Json.obj(
        "taxonomyId" -> taxonomyId.asJson,
        "name" -> r.name.asJson,
        "sortOrder" -> r.sortOrder.asJson,
        "parentId" -> r.parentId.asJson
      )
      gateWrite(p, Actions.byKey("taxonomy:edit"), "taxonomy.update_node", "taxonomy_node", Some(nodeId), detail)(
        for {
          nodeOk <- TaxonomyRepo.nodeInTaxonomy(taxonomyId, nodeId, p.tenantId)
          parentOk <- r.parentId.fold(true.pure[ConnectionIO])(pid =>
            TaxonomyRepo.nodeInTaxonomy(taxonomyId, pid, p.tenantId)
          )
          cycle <- r.parentId.fold(false.pure[ConnectionIO])(pid =>
            TaxonomyRepo.isInSubtree(nodeId, pid, taxonomyId, p.tenantId)
          )
          res <-
            if (!nodeOk || !parentOk) (Left(notFound): Out[NodeView]).pure[ConnectionIO]
            else if (cycle)
              (Left(badReq("cannot move a taxonomy node under one of its descendants")): Out[NodeView])
                .pure[ConnectionIO]
            else
              TaxonomyRepo
                .updateNode(
                  taxonomyId,
                  nodeId,
                  r.name,
                  r.sortOrder,
                  r.parentId,
                  r.clearParent.getOrElse(false),
                  p.tenantId
                )
                .flatMap {
                  case None => (Left(notFound): Out[NodeView]).pure[ConnectionIO]
                  case Some(updated) =>
                    MutationBoundary
                      .audited(p, "taxonomy.update_node", "taxonomy_node", Some(nodeId), detail)(
                        nv(updated).pure[ConnectionIO]
                      )
                      .map(Right(_): Out[NodeView])
                }
        } yield res
      ).transact(xa)
    }

  def deleteNode(
      xa: Transactor[IO],
      p: Principal,
      taxonomyId: UUID,
      nodeId: UUID,
      reassignToNodeId: Option[UUID] = None,
      force: Option[Boolean] = None
  ): IO[Out[DeleteNodeResult]] =
    if (reassignToNodeId.contains(nodeId)) IO.pure(Left(badReq("cannot reassign node to itself")))
    else {
      val detail = Json.obj(
        "taxonomyId" -> taxonomyId.asJson,
        "reassignToNodeId" -> reassignToNodeId.asJson,
        "force" -> force.asJson
      )
      gateWrite(
        p,
        Actions.byKey("taxonomy:delete"),
        "taxonomy.delete_node",
        "taxonomy_node",
        Some(nodeId),
        detail
      )(
        for {
          targetOk <- reassignToNodeId.fold(true.pure[ConnectionIO])(tid =>
            TaxonomyRepo.nodeInTaxonomy(taxonomyId, tid, p.tenantId)
          )
          targetCycle <- reassignToNodeId.fold(false.pure[ConnectionIO])(tid =>
            TaxonomyRepo.isInSubtree(nodeId, tid, taxonomyId, p.tenantId)
          )
          res <-
            if (!targetOk) (Left(notFound): Out[DeleteNodeResult]).pure[ConnectionIO]
            else if (targetCycle)
              (Left(badReq("cannot reassign to a descendant node")): Out[DeleteNodeResult]).pure[ConnectionIO]
            else
              TaxonomyRepo
                .deleteNodeSafe(taxonomyId, nodeId, reassignToNodeId, force.getOrElse(false), p.tenantId)
                .flatMap {
                  case None => (Left(notFound): Out[DeleteNodeResult]).pure[ConnectionIO]
                  case Some(Left((childCnt, linkCnt))) =>
                    (Left(
                      conflict(
                        "node_in_use",
                        s"Taxonomy node has $childCnt child node(s) and $linkCnt linked record(s); pass reassignToNodeId or force=true."
                      )
                    ): Out[DeleteNodeResult]).pure[ConnectionIO]
                  case Some(Right((reassignedChildren, migratedLinks))) =>
                    val out = DeleteNodeResult(nodeId, reassignedChildren, migratedLinks)
                    MutationBoundary
                      .audited(
                        p,
                        "taxonomy.delete_node",
                        "taxonomy_node",
                        Some(nodeId),
                        detail.deepMerge(
                          Json.obj(
                            "reassignedChildren" -> reassignedChildren.asJson,
                            "migratedLinks" -> migratedLinks.asJson
                          )
                        )
                      )(out.pure[ConnectionIO])
                      .map(Right(_): Out[DeleteNodeResult])
                }
        } yield res
      ).transact(xa)
    }

  def linkTaxonomy(xa: Transactor[IO], p: Principal, r: TaxonomyLinkReq): IO[Out[Ok]] =
    if (!ENTITIES.contains(r.entityType)) IO.pure(Left(badReq(s"entityType must be one of ${ENTITIES.mkString(", ")}")))
    else
      gateWrite(
        p,
        Actions.byKey("taxonomy:edit"),
        "taxonomy.link",
        "taxonomy_node",
        Some(r.nodeId),
        Json.obj("entityType" -> r.entityType.asJson, "entityId" -> r.entityId.asJson)
      )(
        TaxonomyRepo.nodeExists(r.nodeId, p.tenantId).flatMap {
          case false => (Left(notFound): Out[Ok]).pure[ConnectionIO]
          case true =>
            MutationBoundary
              .audited(
                p,
                "taxonomy.link",
                "taxonomy_node",
                Some(r.nodeId),
                Json.obj("entityType" -> r.entityType.asJson, "entityId" -> r.entityId.asJson)
              )(TaxonomyRepo.link(r.nodeId, r.entityType, r.entityId, p.tenantId).as(Ok(true)))
              .map(Right(_): Out[Ok])
        }
      ).transact(xa)

  // ---- custom fields ----------------------------------------------------------------------
  def customFields(xa: Transactor[IO], p: Principal, entityType: String): IO[Out[List[CustomFieldView]]] =
    gate(p, Actions.byKey("custom_field:view"))(CustomFieldRepo.listFor(entityType, p.tenantId).map(_.map(cv)))
      .transact(xa)

  def createField(xa: Transactor[IO], p: Principal, r: CreateFieldReq): IO[Out[CustomFieldView]] =
    if (!ENTITIES.contains(r.entityType)) IO.pure(Left(badReq(s"entityType must be one of ${ENTITIES.mkString(", ")}")))
    else if (r.key.trim.isEmpty || r.label.trim.isEmpty) IO.pure(Left(badReq("key and label required")))
    else if (!TYPES.contains(r.`type`)) IO.pure(Left(badReq(s"type must be one of ${TYPES.mkString(", ")}")))
    else {
      val enumJson = r.enumValues.map(vs => Json.fromValues(vs.map(Json.fromString)))
      gateWrite(
        p,
        Actions.byKey("custom_field:create"),
        "custom_field.create",
        "custom_field",
        deniedDetail = Json.obj("entityType" -> r.entityType.asJson, "key" -> r.key.asJson)
      )(
        MutationBoundary
          .auditedResult(p, "custom_field.create", "custom_field")(
            CustomFieldRepo
              .create(
                p.userId,
                r.entityType,
                r.key.trim,
                r.label.trim,
                r.`type`,
                enumJson,
                r.sensitive.getOrElse(false),
                p.tenantId,
                r.displayLabel,
                r.options,
                r.required.getOrElse(false),
                r.sortOrder.getOrElse(0)
              )
              .map(cv)
          )(
            targetIdOf = v => Some(v.id),
            detailOf = v =>
              Json.obj(
                "entityType" -> v.entityType.asJson,
                "key" -> v.key.asJson,
                "type" -> v.`type`.asJson,
                "sensitive" -> v.sensitive.asJson
              )
          )
          .map(Right(_): Out[CustomFieldView])
      ).transact(xa)
    }

  def updateField(xa: Transactor[IO], p: Principal, id: UUID, r: UpdateFieldReq): IO[Out[CustomFieldView]] =
    gateWrite(
      p,
      Actions.byKey("custom_field:edit"),
      "custom_field.update",
      "custom_field",
      Some(id)
    )(
      CustomFieldRepo
        .update(id, r.label, r.displayLabel, r.sensitive, r.required, r.sortOrder, r.options, p.tenantId)
        .flatMap {
          case None => (Left(notFound): Out[CustomFieldView]).pure[ConnectionIO]
          case Some((updated, migrated)) =>
            val view = cv(updated)
            MutationBoundary
              .audited(
                p,
                "custom_field.update",
                "custom_field",
                Some(id),
                Json.obj("key" -> view.key.asJson, "recordsMigrated" -> migrated.asJson)
              )(view.pure[ConnectionIO])
              .map(Right(_): Out[CustomFieldView])
        }
    ).transact(xa)

  def migrateFieldOption(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      r: MigrateFieldOptionReq
  ): IO[Out[FieldMigrationResult]] =
    if (r.fromValue.trim.isEmpty || r.toValue.trim.isEmpty)
      IO.pure(Left(badReq("fromValue and toValue are required")))
    else {
      val deprecate = r.deprecateOld.getOrElse(true)
      val detail = Json.obj(
        "fromValue" -> r.fromValue.trim.asJson,
        "toValue" -> r.toValue.trim.asJson,
        "deprecateOld" -> deprecate.asJson
      )
      gateWrite(
        p,
        Actions.byKey("custom_field:edit"),
        "custom_field.migrate_option",
        "custom_field",
        Some(id),
        detail
      )(
        CustomFieldRepo.migrateOption(id, r.fromValue.trim, r.toValue.trim, deprecate, p.tenantId).flatMap {
          case None => (Left(notFound): Out[FieldMigrationResult]).pure[ConnectionIO]
          case Some((updated, migrated)) =>
            val out = FieldMigrationResult(cv(updated), r.fromValue.trim, r.toValue.trim, migrated)
            MutationBoundary
              .audited(
                p,
                "custom_field.migrate_option",
                "custom_field",
                Some(id),
                detail.deepMerge(Json.obj("recordsMigrated" -> migrated.asJson))
              )(out.pure[ConnectionIO])
              .map(Right(_): Out[FieldMigrationResult])
        }
      ).transact(xa)
    }

  def renameFieldKey(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      r: RenameFieldKeyReq
  ): IO[Out[RenameFieldKeyResult]] =
    if (r.newKey.trim.isEmpty) IO.pure(Left(badReq("newKey is required")))
    else {
      val detail = Json.obj("newKey" -> r.newKey.trim.asJson, "newDisplayLabel" -> r.newDisplayLabel.asJson)
      gateWrite(
        p,
        Actions.byKey("custom_field:edit"),
        "custom_field.rename_key",
        "custom_field",
        Some(id),
        detail
      )(
        CustomFieldRepo.get(id, p.tenantId).flatMap {
          case None => (Left(notFound): Out[RenameFieldKeyResult]).pure[ConnectionIO]
          case Some(_) =>
            CustomFieldRepo.renameKey(id, r.newKey.trim, r.newDisplayLabel, p.tenantId).flatMap {
              case None =>
                (Left(conflict("duplicate_key", s"Key '${r.newKey.trim}' already exists on this entity type.")): Out[
                  RenameFieldKeyResult
                ]).pure[ConnectionIO]
              case Some((oldKey, updated, migrated)) =>
                val out = RenameFieldKeyResult(cv(updated), oldKey, r.newKey.trim, migrated)
                MutationBoundary
                  .audited(
                    p,
                    "custom_field.rename_key",
                    "custom_field",
                    Some(id),
                    detail.deepMerge(
                      Json.obj("oldKey" -> oldKey.asJson, "recordsMigrated" -> migrated.asJson)
                    )
                  )(out.pure[ConnectionIO])
                  .map(Right(_): Out[RenameFieldKeyResult])
            }
        }
      ).transact(xa)
    }

  def deleteField(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[Ok]] =
    gateWrite(p, Actions.byKey("custom_field:delete"), "custom_field.delete", "custom_field", Some(id))(
      CustomFieldRepo.delete(id, p.tenantId).flatMap {
        case 0 => (Left(notFound): Out[Ok]).pure[ConnectionIO]
        case _ =>
          MutationBoundary
            .audited(p, "custom_field.delete", "custom_field", Some(id))(Ok(true).pure[ConnectionIO])
            .map(Right(_): Out[Ok])
      }
    ).transact(xa)

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val tagsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "tags")
    .errorOut(err)
    .out(jsonBody[List[TagView]])
    .summary("All tags with usage counts")
  val extTagsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "extensibility" / "tags")
    .errorOut(err)
    .out(jsonBody[List[TagView]])
    .summary("All tags with usage counts across asset_tags and entity_tags")
  val createTagEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "tags")
    .in(jsonBody[CreateTagReq])
    .errorOut(err)
    .out(jsonBody[TagView])
    .summary("Create a tag")
  val deleteTagEndpoint = sttp.tapir.endpoint.delete
    .securityIn(bearer)
    .in("api" / "extensibility" / "tags" / path[UUID]("id"))
    .in(query[Option[Boolean]]("force"))
    .in(query[Option[UUID]]("mergeIntoTagId"))
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Guarded delete of a tag (409 if in use unless force=true or mergeIntoTagId)")
  val mergeTagEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "extensibility" / "tags" / path[UUID]("id") / "merge")
    .in(jsonBody[MergeTagReq])
    .errorOut(err)
    .out(jsonBody[MergeTagResult])
    .summary("Merge a tag into another tag within the tenant")
  val tagLinkEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "tag-links")
    .in(jsonBody[TagLinkReq])
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Tag any entity (polymorphic)")
  val taggedEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "tags" / path[UUID]("id") / "entities")
    .errorOut(err)
    .out(jsonBody[List[TaggedEntity]])
    .summary("Entities carrying a tag")
  val entityTagsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "tag-links" / path[String]("entityType") / path[UUID]("entityId"))
    .errorOut(err)
    .out(jsonBody[List[TagView]])
    .summary("Tags on an entity")
  val untagEndpoint = sttp.tapir.endpoint.delete
    .securityIn(bearer)
    .in("api" / "tag-links" / path[UUID]("tagId") / path[String]("entityType") / path[UUID]("entityId"))
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Remove a tag from an entity")

  val taxonomiesEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "taxonomies")
    .errorOut(err)
    .out(jsonBody[List[TaxonomyView]])
    .summary("All taxonomies")
  val createTaxEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "taxonomies")
    .in(jsonBody[CreateTaxonomyReq])
    .errorOut(err)
    .out(jsonBody[TaxonomyView])
    .summary("Create a taxonomy (Manager+)")
  val nodesEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "taxonomies" / path[UUID]("id") / "nodes")
    .errorOut(err)
    .out(jsonBody[List[NodeView]])
    .summary("A taxonomy's nodes")
  val addNodeEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "taxonomies" / path[UUID]("id") / "nodes")
    .in(jsonBody[NodeReq])
    .errorOut(err)
    .out(jsonBody[NodeView])
    .summary("Add a node at any depth")
  val updateNodeEndpoint = sttp.tapir.endpoint.patch
    .securityIn(bearer)
    .in("api" / "extensibility" / "taxonomies" / path[UUID]("id") / "nodes" / path[UUID]("nodeId"))
    .in(jsonBody[UpdateNodeReq])
    .errorOut(err)
    .out(jsonBody[NodeView])
    .summary("Rename, reorder, or reparent a taxonomy node")
  val deleteNodeEndpoint = sttp.tapir.endpoint.delete
    .securityIn(bearer)
    .in("api" / "extensibility" / "taxonomies" / path[UUID]("id") / "nodes" / path[UUID]("nodeId"))
    .in(query[Option[UUID]]("reassignToNodeId"))
    .in(query[Option[Boolean]]("force"))
    .errorOut(err)
    .out(jsonBody[DeleteNodeResult])
    .summary("Safely delete or reassign a taxonomy node")
  val taxLinkEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "taxonomy-links")
    .in(jsonBody[TaxonomyLinkReq])
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Categorise any entity under a node")

  val fieldsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "custom-fields")
    .in(query[String]("entityType"))
    .errorOut(err)
    .out(jsonBody[List[CustomFieldView]])
    .summary("Custom-field definitions for an entity type")
  val createFieldEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "custom-fields")
    .in(jsonBody[CreateFieldReq])
    .errorOut(err)
    .out(jsonBody[CustomFieldView])
    .summary("Define a custom field (Principal)")
  val updateFieldEndpoint = sttp.tapir.endpoint.patch
    .securityIn(bearer)
    .in("api" / "custom-fields" / path[UUID]("id"))
    .in(jsonBody[UpdateFieldReq])
    .errorOut(err)
    .out(jsonBody[CustomFieldView])
    .summary("Update a custom-field definition, display label, or enum options")
  val migrateFieldOptionEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "extensibility" / "fields" / path[UUID]("id") / "migrate-option")
    .in(jsonBody[MigrateFieldOptionReq])
    .errorOut(err)
    .out(jsonBody[FieldMigrationResult])
    .summary("Migrate an enum/select option value across tenant entities")
  val renameFieldKeyEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "extensibility" / "fields" / path[UUID]("id") / "rename-key")
    .in(jsonBody[RenameFieldKeyReq])
    .errorOut(err)
    .out(jsonBody[RenameFieldKeyResult])
    .summary("Rename a custom-field key and atomically migrate tenant JSONB attributes")
  val deleteFieldEndpoint = sttp.tapir.endpoint.delete
    .securityIn(bearer)
    .in("api" / "custom-fields" / path[UUID]("id"))
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Delete a custom-field definition")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    tagsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => tags(xa, p)),
    extTagsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => tags(xa, p)),
    createTagEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateTagReq) => createTag(xa, p, r)),
    deleteTagEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, force, mergeInto) => deleteTag(xa, p, id, force, mergeInto) }),
    mergeTagEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => mergeTag(xa, p, id, r) }),
    tagLinkEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: TagLinkReq) => tagEntity(xa, p, r)),
    taggedEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => entitiesWithTag(xa, p, id)),
    entityTagsEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (et, eid) => tagsForEntity(xa, p, et, eid) }),
    untagEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (tid, et, eid) => untagEntity(xa, p, tid, et, eid) }),
    taxonomiesEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => taxonomies(xa, p)),
    createTaxEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CreateTaxonomyReq) => createTaxonomy(xa, p, r)),
    nodesEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => nodes(xa, p, id)),
    addNodeEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => addNode(xa, p, id, r) }),
    updateNodeEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (tid, nid, r) => updateNode(xa, p, tid, nid, r) }),
    deleteNodeEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (tid, nid, reassign, force) => deleteNode(xa, p, tid, nid, reassign, force) }),
    taxLinkEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: TaxonomyLinkReq) => linkTaxonomy(xa, p, r)),
    fieldsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (et: String) => customFields(xa, p, et)),
    createFieldEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CreateFieldReq) => createField(xa, p, r)),
    updateFieldEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => updateField(xa, p, id, r) }),
    migrateFieldOptionEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => migrateFieldOption(xa, p, id, r) }),
    renameFieldKeyEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => renameFieldKey(xa, p, id, r) }),
    deleteFieldEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => deleteField(xa, p, id))
  )

  val endpoints: List[AnyEndpoint] = List(
    tagsEndpoint,
    extTagsEndpoint,
    createTagEndpoint,
    deleteTagEndpoint,
    mergeTagEndpoint,
    tagLinkEndpoint,
    taggedEndpoint,
    entityTagsEndpoint,
    untagEndpoint,
    taxonomiesEndpoint,
    createTaxEndpoint,
    nodesEndpoint,
    addNodeEndpoint,
    updateNodeEndpoint,
    deleteNodeEndpoint,
    taxLinkEndpoint,
    fieldsEndpoint,
    createFieldEndpoint,
    updateFieldEndpoint,
    migrateFieldOptionEndpoint,
    renameFieldKeyEndpoint,
    deleteFieldEndpoint
  )
}
