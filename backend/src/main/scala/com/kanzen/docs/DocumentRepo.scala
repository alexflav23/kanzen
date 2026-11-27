package com.kanzen.docs

import cats.data.NonEmptyList
import cats.effect.IO
import cats.syntax.all._
import com.kanzen.auth.Principal
import com.kanzen.authz.{Actions, Authorizer, Level}
import com.kanzen.media.Thumbnails
import com.kanzen.s3.ObjectStore
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.syntax._

import java.time.{Instant, LocalDate}
import java.util.UUID

final case class Document(
    id: UUID,
    name: String,
    category: String,
    contentType: Option[String],
    sizeBytes: Option[Long],
    s3Key: Option[String],
    sha256: Option[String],
    visibility: String,
    source: String,
    propertyId: Option[UUID],
    immutable: Boolean,
    createdAt: Instant,
    ownerId: Option[UUID] = None,
    thumbs: Map[String, String] = Map.empty,
    thumbStatus: String = "not_applicable",
    thumbError: Option[String] = None,
    thumbAttempts: Int = 0,
    thumbUpdatedAt: Option[Instant] = None,
    tenantId: UUID = Tenant.DefaultId
)

final case class DocumentAttachmentView(
    targetType: String,
    targetId: UUID,
    role: Option[String],
    label: Option[String],
    href: Option[String],
    status: String // "accessible" | "restricted" | "deleted"
)

/** F05 / Issues #20, #28 & #35 — in-house evidence store metadata, image variant state (`thumbs`), centralized document
  * visibility enforcement (`household`, `private`, `hr_private`, `principal_private`), and safe capability-URL photo &
  * backlink resolution.
  */
object DocumentRepo {

  private type RawDocRow = (
      UUID,
      String,
      String,
      Option[String],
      Option[Long],
      Option[String],
      Option[String],
      String,
      String,
      Option[UUID],
      Boolean,
      Instant,
      Option[UUID],
      Json,
      String,
      Option[String],
      Int,
      Option[Instant],
      UUID
  )

  private def parseThumbsJson(j: Json): Map[String, String] =
    j.asObject
      .map(_.toMap.flatMap { case (k, v) => v.asString.filter(_.nonEmpty).map(k -> _) })
      .getOrElse(Map.empty)

  private def toDocument(r: RawDocRow): Document = {
    val (id, name, cat, ct, sz, key, sha, vis, src, propId, imm, catAt, ownId, thJ, thSt, thErr, thAtt, thUpd, tid) = r
    Document(
      id = id,
      name = name,
      category = cat,
      contentType = ct,
      sizeBytes = sz,
      s3Key = key,
      sha256 = sha,
      visibility = vis,
      source = src,
      propertyId = propId,
      immutable = imm,
      createdAt = catAt,
      ownerId = ownId,
      thumbs = parseThumbsJson(thJ),
      thumbStatus = thSt,
      thumbError = thErr,
      thumbAttempts = thAtt,
      thumbUpdatedAt = thUpd,
      tenantId = tid
    )
  }

  private val cols =
    fr"""id, name, category, content_type, size_bytes, s3_key, sha256, visibility, source, property_id, immutable,
         created_at, owner_id, thumbs, thumb_status, thumb_error, thumb_attempts, thumb_updated_at, tenant_id"""

  private val colsD =
    fr"""d.id, d.name, d.category, d.content_type, d.size_bytes, d.s3_key, d.sha256, d.visibility, d.source, d.property_id,
         d.immutable, d.created_at, d.owner_id, d.thumbs, d.thumb_status, d.thumb_error, d.thumb_attempts, d.thumb_updated_at, d.tenant_id"""

  /** True iff the effective principal (`p.role` + `authz`, NEVER `p.impersonatedBy`) holds `person:admin` or `*:admin`.
    */
  def canAccessHrPrivate(p: Principal, authz: Authorizer): Boolean = {
    val matchingGrants = authz.grants.filter(g =>
      (g.resource == "person" || g.resource == "*") && (g.action == "admin" || g.action == "*")
    )
    val explicitlyDenied = matchingGrants.exists(!_.allow)
    val explicitlyGranted = !explicitlyDenied && matchingGrants.exists(_.allow)
    !explicitlyDenied && (p.role == "principal" || authz.can(Level.Admin, "person") || explicitlyGranted)
  }

  /** Visibility check obeying effective-principal impersonation rules (`p.userId`, `p.role`). */
  def canAccessVisibility(
      p: Principal,
      authz: Authorizer,
      visibility: String,
      ownerId: Option[UUID] = None
  ): Boolean =
    visibility.trim.toLowerCase match {
      case "" | "household" | "public" => true
      case "principal_private" => p.role == "principal"
      case "hr_private" => canAccessHrPrivate(p, authz)
      case "private" => p.role == "principal" || ownerId.contains(p.userId)
      case _ => p.role == "principal"
    }

  /** Full document visibility + property-scope check within the caller's tenant. */
  def canAccessDocument(
      p: Principal,
      authz: Authorizer,
      scopedProperties: Set[UUID],
      d: Document
  ): Boolean =
    canAccessVisibility(p, authz, d.visibility, d.ownerId) &&
      d.propertyId.forall(pid => scopedProperties.contains(pid) && authz.canInProperty(Level.Read, "document", pid))

  /** Permission- and existence-safe batch sized URL resolver: missing, soft-deleted, missing-blob, or restricted
    * (`hr_private` / `principal_private` / `private`) photo documents degrade cleanly to `None` without errors.
    */
  def resolvePhotoUrls(
      storeOpt: Option[ObjectStore],
      xa: Transactor[IO],
      p: Principal,
      authz: Authorizer,
      scopedProperties: Set[UUID],
      docIds: Set[UUID],
      ttlSeconds: Int = 3600,
      sizeOpt: Option[String] = None
  ): IO[Map[UUID, String]] =
    (storeOpt, NonEmptyList.fromList(docIds.toList)) match {
      case (Some(st), Some(nel)) =>
        (fr"select" ++ cols ++ fr"from documents where tenant_id = ${p.tenantId} and deleted_at is null and s3_key is not null and s3_key <> '' and" ++ Fragments
          .in(fr"id", nel))
          .query[RawDocRow]
          .to[List]
          .map(_.map(toDocument))
          .transact(xa)
          .flatMap { docs =>
            docs
              .filter(d => canAccessDocument(p, authz, scopedProperties, d))
              .traverse { d =>
                d.s3Key match {
                  case Some(key) if key.nonEmpty =>
                    st.exists(key).flatMap {
                      case true =>
                        st.presignGet(key, ttlSeconds).map { rawUrl =>
                          val sized = sizeOpt.fold(rawUrl)(sz => Thumbnails.appendSizeParam(rawUrl, sz))
                          Some(d.id -> sized)
                        }
                      case false => IO.pure(None)
                    }
                  case _ => IO.pure(None)
                }
              }
              .map(_.flatten.toMap)
          }
      case _ => IO.pure(Map.empty)
    }

  def insert(
      id: UUID,
      ownerId: UUID,
      tenantId: UUID,
      name: String,
      category: String,
      contentType: Option[String],
      sizeBytes: Option[Long],
      s3Key: String,
      sha256: String,
      visibility: String,
      source: String,
      propertyId: Option[UUID],
      thumbs: Map[String, String] = Map.empty,
      thumbStatus: String = "not_applicable",
      thumbError: Option[String] = None,
      thumbAttempts: Int = 0
  ): ConnectionIO[Document] = {
    val thumbsJson = thumbs.asJson
    val updatedAt = if (thumbStatus == "not_applicable") Option.empty[Instant] else Some(Instant.now())
    (fr"""insert into documents
            (id, owner_id, tenant_id, name, category, content_type, size_bytes, s3_key, sha256,
             visibility, source, property_id, thumbs, thumb_status, thumb_error, thumb_attempts, thumb_updated_at)
          values
            ($id, $ownerId, $tenantId, $name, $category, $contentType, $sizeBytes, $s3Key, $sha256,
             $visibility, $source, $propertyId, $thumbsJson, $thumbStatus, $thumbError, $thumbAttempts, $updatedAt)
          returning""" ++ cols).query[RawDocRow].unique.map(toDocument)
  }

  def updateThumbState(
      id: UUID,
      tenantId: UUID,
      thumbs: Map[String, String],
      thumbStatus: String,
      thumbError: Option[String],
      attemptsDelta: Int
  ): ConnectionIO[Option[Document]] = {
    val thumbsJson = thumbs.asJson
    (fr"""update documents
          set thumbs = $thumbsJson,
              thumb_status = $thumbStatus,
              thumb_error = $thumbError,
              thumb_attempts = thumb_attempts + $attemptsDelta,
              thumb_updated_at = now()
          where id = $id and tenant_id = $tenantId and deleted_at is null
          returning""" ++ cols).query[RawDocRow].option.map(_.map(toDocument))
  }

  def listNeedsThumbnailBackfill(tenantIdOpt: Option[UUID], limit: Int = 200): ConnectionIO[List[Document]] = {
    val tenantCond = tenantIdOpt.fold(Fragment.empty)(tid => fr"and tenant_id = $tid")
    val rasterList = NonEmptyList.fromListUnsafe(Thumbnails.SupportedRasterTypes.toList)
    (fr"select" ++ cols ++ fr"""from documents
          where deleted_at is null
            and s3_key is not null and s3_key <> ''
            and (thumb_status <> 'ready' or thumbs = '{}'::jsonb)
            and""" ++ Fragments.in(fr"lower(split_part(coalesce(content_type, ''), ';', 1))", rasterList) ++
      tenantCond ++ fr"order by created_at asc limit $limit")
      .query[RawDocRow]
      .to[List]
      .map(_.map(toDocument))
  }

  def find(id: UUID, tenantId: UUID): ConnectionIO[Option[Document]] =
    (fr"select" ++ cols ++ fr"from documents where id = $id and tenant_id = $tenantId and deleted_at is null")
      .query[RawDocRow]
      .option
      .map(_.map(toDocument))

  /** Lookup a live document by its immutable original `s3_key` (used by signed capability `/api/blobs` variant
    * resolution).
    */
  def findByS3Key(s3Key: String): ConnectionIO[Option[Document]] =
    (fr"select" ++ cols ++ fr"from documents where s3_key = $s3Key and deleted_at is null limit 1")
      .query[RawDocRow]
      .option
      .map(_.map(toDocument))

  def findBySha256(sha: String, tenantId: UUID): ConnectionIO[Option[Document]] =
    (fr"select" ++ cols ++ fr"from documents where sha256 = $sha and tenant_id = $tenantId and deleted_at is null limit 1")
      .query[RawDocRow]
      .option
      .map(_.map(toDocument))

  def findBySha256AndVisibility(sha: String, visibility: String, tenantId: UUID): ConnectionIO[Option[Document]] =
    (fr"select" ++ cols ++ fr"from documents where sha256 = $sha and visibility = $visibility and tenant_id = $tenantId and deleted_at is null limit 1")
      .query[RawDocRow]
      .option
      .map(_.map(toDocument))

  def list(
      tenantId: UUID,
      category: Option[String],
      q: Option[String],
      from: Option[LocalDate] = None,
      to: Option[LocalDate] = None
  ): ConnectionIO[List[Document]] = {
    val conds = List(
      Some(fr"deleted_at is null"),
      Some(fr"tenant_id = $tenantId"),
      category.map(c => fr"category = $c"),
      q.map(s => fr"name ilike ${"%" + s + "%"}"),
      from.map(d => fr"created_at >= ($d::date)"),
      to.map(d => fr"created_at < ($d::date + interval '1 day')")
    ).flatten
    val where = conds.reduce((a, b) => a ++ fr"and" ++ b)
    (fr"select" ++ cols ++ fr"from documents where" ++ where ++ fr"order by created_at desc")
      .query[RawDocRow]
      .to[List]
      .map(_.map(toDocument))
  }

  def softDelete(id: UUID, tenantId: UUID): ConnectionIO[Int] =
    sql"update documents set deleted_at = now() where id = $id and tenant_id = $tenantId and deleted_at is null".update.run

  def link(
      documentId: UUID,
      targetType: String,
      targetId: UUID,
      role: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""insert into document_links (tenant_id, document_id, target_type, target_id, role)
          values ($tenantId, $documentId, $targetType, $targetId, $role)
          on conflict (document_id, target_type, target_id) do update set role = excluded.role""".update.run

  def unlink(
      documentId: UUID,
      targetType: String,
      targetId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""delete from document_links
          where document_id = $documentId and target_type = $targetType and target_id = $targetId and tenant_id = $tenantId""".update.run

  def linksFor(
      targetType: String,
      targetId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[UUID]] =
    sql"""select document_id from document_links
          where target_type = $targetType and target_id = $targetId and tenant_id = $tenantId"""
      .query[UUID]
      .to[List]

  /** The live documents attached to a target, newest first. */
  def documentsFor(targetType: String, targetId: UUID, tenantId: UUID): ConnectionIO[List[Document]] =
    documentsForWithRole(targetType, targetId, tenantId).map(_.map(_._1))

  /** The live documents attached to a target paired with their link role, newest first. */
  def documentsForWithRole(
      targetType: String,
      targetId: UUID,
      tenantId: UUID
  ): ConnectionIO[List[(Document, Option[String])]] =
    (fr"select" ++ colsD ++ fr""", dl.role
          from documents d
          join document_links dl on dl.document_id = d.id
          where dl.target_type = $targetType and dl.target_id = $targetId
            and dl.tenant_id = $tenantId and d.tenant_id = $tenantId and d.deleted_at is null
          order by d.created_at desc""")
      .query[(RawDocRow, Option[String])]
      .to[List]
      .map(_.map { case (r, role) => (toDocument(r), role) })

  /** Batch fetch live documents attached to multiple targets of `targetType` (e.g. `asset_event`), keyed by `targetId`.
    */
  def documentsForTargets(
      targetType: String,
      targetIds: List[UUID],
      tenantId: UUID
  ): ConnectionIO[Map[UUID, List[(Document, Option[String])]]] =
    NonEmptyList.fromList(targetIds.distinct) match {
      case None => Map.empty[UUID, List[(Document, Option[String])]].pure[ConnectionIO]
      case Some(nel) =>
        (fr"select dl.target_id," ++ colsD ++ fr""", dl.role
              from documents d
              join document_links dl on dl.document_id = d.id
              where dl.target_type = $targetType
                and dl.tenant_id = $tenantId and d.tenant_id = $tenantId and d.deleted_at is null
                and""" ++ Fragments.in(fr"dl.target_id", nel) ++ fr"order by d.created_at desc")
          .query[(UUID, RawDocRow, Option[String])]
          .to[List]
          .map(_.groupMap(_._1) { case (_, r, role) => (toDocument(r), role) })
    }

  /** Live documents linked directly to `property_id = propertyId` OR via `document_links (target_type = 'property')`
    * within `tenantId`.
    */
  def documentsForProperty(propertyId: UUID, tenantId: UUID): ConnectionIO[List[(Document, Option[String])]] =
    (fr"select" ++ colsD ++ fr""", dl.role
          from documents d
          left join document_links dl
            on dl.document_id = d.id and dl.target_type = 'property' and dl.target_id = $propertyId and dl.tenant_id = $tenantId
          where d.tenant_id = $tenantId
            and d.deleted_at is null
            and (d.property_id = $propertyId or dl.document_id is not null)
          order by d.created_at desc""")
      .query[(RawDocRow, Option[String])]
      .to[List]
      .map(_.map { case (r, role) => (toDocument(r), role) })

  def targetsOf(documentId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[(String, UUID)]] =
    sql"select target_type, target_id from document_links where document_id = $documentId and tenant_id = $tenantId"
      .query[(String, UUID)]
      .to[List]

  /** Resolve a single attached-to target with strict tenant + permission + soft-delete filtering (#28 AC3):
    *   - `"accessible"`: returns `label` + clickable `href`
    *   - `"restricted"`: caller lacks permission or property scope -> `label = None, href = None` (zero leak!)
    *   - `"deleted"`: target was soft-deleted / cancelled / missing in `p.tenantId` -> `label = None, href = None`
    */
  def resolveAttachmentTarget(
      p: Principal,
      authz: Authorizer,
      scopedProps: Set[UUID],
      targetType: String,
      targetId: UUID,
      role: Option[String]
  ): ConnectionIO[DocumentAttachmentView] = {
    val tid = p.tenantId
    def deleted: DocumentAttachmentView = DocumentAttachmentView(targetType, targetId, role, None, None, "deleted")
    def restricted: DocumentAttachmentView =
      DocumentAttachmentView(targetType, targetId, role, None, None, "restricted")
    def ok(label: String, href: String): DocumentAttachmentView =
      DocumentAttachmentView(targetType, targetId, role, Some(label), Some(href), "accessible")

    targetType match {
      case "asset" | "vehicle" =>
        sql"""select a.title, a.deleted_at, l.property_id
              from assets a left join locations l on l.id = a.location_id and l.tenant_id = $tid
              where a.id = $targetId and a.tenant_id = $tid"""
          .query[(String, Option[Instant], Option[UUID])]
          .option
          .map {
            case None | Some((_, Some(_), _)) => deleted
            case Some((_, None, propOpt))
                if !authz.can(Actions.byKey("asset:view")) || propOpt.exists(!scopedProps.contains(_)) =>
              restricted
            case Some((title, None, _)) => ok(title, s"/inventory/$targetId")
          }

      case "asset_event" =>
        sql"""select a.id, a.title, ae.type, a.deleted_at, l.property_id
              from asset_events ae
              join assets a on a.id = ae.asset_id and a.tenant_id = $tid
              left join locations l on l.id = a.location_id and l.tenant_id = $tid
              where ae.id = $targetId and ae.tenant_id = $tid"""
          .query[(UUID, String, String, Option[Instant], Option[UUID])]
          .option
          .map {
            case None | Some((_, _, _, Some(_), _)) => deleted
            case Some((_, _, _, None, propOpt))
                if (!authz.can(Actions.byKey("asset:view")) && !authz.can(Actions.byKey("asset_event:view"))) ||
                  propOpt.exists(!scopedProps.contains(_)) =>
              restricted
            case Some((aid, assetTitle, evType, None, _)) =>
              ok(s"$assetTitle · ${evType.replace('_', ' ')}", s"/inventory/$aid")
          }

      case "property" =>
        sql"select name, deleted_at from properties where id = $targetId and tenant_id = $tid"
          .query[(String, Option[Instant])]
          .option
          .map {
            case None | Some((_, Some(_))) => deleted
            case Some((_, None)) if !authz.can(Actions.byKey("property:view")) || !scopedProps.contains(targetId) =>
              restricted
            case Some((name, None)) => ok(name, s"/properties/$targetId")
          }

      case "person" =>
        sql"select display_name, status from users where id = $targetId and tenant_id = $tid"
          .query[(String, String)]
          .option
          .map {
            case None => deleted
            case Some((_, st)) if st == "removed" || st == "deleted" => deleted
            case Some(_) if !authz.can(Actions.byKey("person:view")) => restricted
            case Some((name, _)) => ok(name, s"/people/$targetId")
          }

      case "vendor" =>
        sql"select name, deleted_at from vendors where id = $targetId and tenant_id = $tid"
          .query[(String, Option[Instant])]
          .option
          .map {
            case None | Some((_, Some(_))) => deleted
            case Some((_, None)) if !authz.can(Actions.byKey("vendor:view")) => restricted
            case Some((name, None)) => ok(name, "/vendors")
          }

      case "product" =>
        sql"select name, deleted_at, property_id from products where id = $targetId and tenant_id = $tid"
          .query[(String, Option[Instant], Option[UUID])]
          .option
          .map {
            case None | Some((_, Some(_), _)) => deleted
            case Some((_, None, propOpt))
                if !authz.can(Actions.byKey("product:view")) || propOpt.exists(!scopedProps.contains(_)) =>
              restricted
            case Some((name, None, _)) => ok(name, "/products")
          }

      case "task" =>
        sql"""select t.title, t.status, tp.property_id
              from tasks t left join task_projects tp on tp.id = t.project_id and tp.tenant_id = $tid
              where t.id = $targetId and t.tenant_id = $tid"""
          .query[(String, String, Option[UUID])]
          .option
          .map {
            case None => deleted
            case Some((_, "cancelled", _)) => deleted
            case Some((_, _, propOpt))
                if !authz.can(Actions.byKey("task:view")) || propOpt.exists(!scopedProps.contains(_)) =>
              restricted
            case Some((title, _, _)) => ok(title, "/tasks")
          }

      case "expense" =>
        sql"select coalesce(description, category, 'Expense'), property_id from expenses where id = $targetId and tenant_id = $tid"
          .query[(String, Option[UUID])]
          .option
          .map {
            case None => deleted
            case Some((_, propOpt))
                if !authz.can(Actions.byKey("expense:view")) || propOpt.exists(!scopedProps.contains(_)) =>
              restricted
            case Some((lbl, _)) => ok(lbl, "/finance")
          }

      case "bill" =>
        sql"select payee, property_id from bills where id = $targetId and tenant_id = $tid"
          .query[(String, Option[UUID])]
          .option
          .map {
            case None => deleted
            case Some((_, propOpt))
                if !authz.can(Actions.byKey("bill:view")) || propOpt.exists(!scopedProps.contains(_)) =>
              restricted
            case Some((payee, _)) => ok(payee, "/finance")
          }

      case "receipt" =>
        sql"select coalesce(merchant, 'Receipt'), property_id from receipts where id = $targetId and tenant_id = $tid"
          .query[(String, Option[UUID])]
          .option
          .map {
            case None => deleted
            case Some((_, propOpt))
                if !authz.can(Actions.byKey("receipt:view")) || propOpt.exists(!scopedProps.contains(_)) =>
              restricted
            case Some((merchant, _)) => ok(merchant, "/finance")
          }

      case "defect" =>
        sql"select title, property_id from defects where id = $targetId and tenant_id = $tid"
          .query[(String, UUID)]
          .option
          .map {
            case None => deleted
            case Some((_, pid)) if !authz.can(Actions.byKey("defect:view")) || !scopedProps.contains(pid) =>
              restricted
            case Some((title, pid)) => ok(title, s"/properties/$pid")
          }

      case "list_item" =>
        sql"""select li.name, sl.deleted_at
              from list_items li join shopping_lists sl on sl.id = li.list_id and sl.tenant_id = $tid
              where li.id = $targetId and li.tenant_id = $tid"""
          .query[(String, Option[Instant])]
          .option
          .map {
            case None | Some((_, Some(_))) => deleted
            case Some((_, None)) if !authz.can(Actions.byKey("list:view")) => restricted
            case Some((name, None)) => ok(name, "/lists")
          }

      case "collection" =>
        sql"select name, deleted_at from collections where id = $targetId and tenant_id = $tid"
          .query[(String, Option[Instant])]
          .option
          .map {
            case None | Some((_, Some(_))) => deleted
            case Some((_, None)) if !authz.can(Actions.byKey("asset:view")) => restricted
            case Some((name, None)) => ok(name, "/collections")
          }

      case _ =>
        deleted.pure[ConnectionIO]
    }
  }

  /** Resolve all attached-to links (`document_links` + direct `property_id`) for a batch of documents in `p.tenantId`.
    */
  def attachmentsForDocuments(
      p: Principal,
      authz: Authorizer,
      scopedProps: Set[UUID],
      docs: List[Document]
  ): ConnectionIO[Map[UUID, List[DocumentAttachmentView]]] =
    NonEmptyList.fromList(docs.map(_.id).distinct) match {
      case None => Map.empty[UUID, List[DocumentAttachmentView]].pure[ConnectionIO]
      case Some(nel) =>
        for {
          rawLinks <-
            (fr"select document_id, target_type, target_id, role from document_links where tenant_id = ${p.tenantId} and" ++
              Fragments.in(fr"document_id", nel) ++ fr"order by target_type, target_id")
              .query[(UUID, String, UUID, Option[String])]
              .to[List]
          directPropLinks = docs.flatMap { d =>
            d.propertyId.flatMap { pid =>
              val alreadyLinked = rawLinks.exists { case (did, tt, tid, _) =>
                did == d.id && tt == "property" && tid == pid
              }
              if (alreadyLinked) None else Some((d.id, "property", pid, Some("property")))
            }
          }
          combined = rawLinks ++ directPropLinks
          uniqueTargets = combined.map { case (_, tt, tid, role) => (tt, tid, role) }.distinct
          resolvedPairs <- uniqueTargets.traverse { case (tt, tid, role) =>
            resolveAttachmentTarget(p, authz, scopedProps, tt, tid, role).map(v => (tt, tid, role) -> v)
          }
          byKey = resolvedPairs.toMap
        } yield combined.groupMap(_._1) { case (_, tt, tid, role) =>
          byKey((tt, tid, role))
        }
    }
}
