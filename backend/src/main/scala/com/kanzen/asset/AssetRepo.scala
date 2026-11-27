package com.kanzen.asset

import cats.data.NonEmptyList
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.time.LocalDate
import java.util.UUID

final case class Asset(
    id: UUID,
    title: String,
    maker: Option[String],
    categoryId: Option[UUID],
    vertical: Option[String],
    trackingMode: String,
    quantity: Int,
    parentAssetId: Option[UUID],
    acquisitionCostMinor: Option[Long],
    acquisitionCurrency: Option[String],
    acquisitionDate: Option[LocalDate],
    ownershipStatus: String,
    locationId: Option[UUID],
    attributes: Json,
    custodyStatus: String,
    heroDocumentId: Option[UUID]
)

final case class Category(id: UUID, name: String, parentId: Option[UUID])

/** A resolved current-location label for the asset detail (property + node). */
final case class LocationLabel(locationName: String, propertyId: UUID, propertyName: String)

/** Append-only location-move history (newest first), with resolved names. */
final case class LocationHistoryRow(
    id: UUID,
    locationName: Option[String],
    propertyName: Option[String],
    movedBy: Option[String],
    movedAt: java.time.Instant,
    note: Option[String]
)

/** Append-only custody-change history (newest first). */
final case class CustodyHistoryRow(
    id: UUID,
    custodyStatus: String,
    changedBy: Option[String],
    changedAt: java.time.Instant,
    note: Option[String]
)

/** F04 — asset registry core. Vertical attributes are a JSONB column (not EAV). */
object AssetRepo {
  private val cols =
    fr"""id, title, maker, category_id, vertical, tracking_mode, quantity, parent_asset_id,
         acquisition_cost_minor, acquisition_currency, acquisition_date, ownership_status, location_id, attributes,
         custody_status, hero_document_id"""

  def createCategory(
      name: String,
      parentId: Option[UUID],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"insert into categories (tenant_id, name, parent_id) values ($tenantId, $name, $parentId) returning id"
      .query[UUID]
      .unique

  def listCategories(tenantId: UUID): ConnectionIO[List[Category]] =
    sql"select id, name, parent_id from categories where tenant_id = $tenantId and deleted_at is null order by sort_order, name"
      .query[Category]
      .to[List]

  def listCategories: ConnectionIO[List[Category]] = listCategories(Tenant.DefaultId)

  def categoryExists(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from categories where id = $id and tenant_id = $tenantId and deleted_at is null)"
      .query[Boolean]
      .unique

  /** A category and all its descendants within `tenantId` (for faceted filtering by a parent category). */
  def categoryDescendants(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[UUID]] =
    sql"""with recursive sub as (
            select id from categories where id = $id and tenant_id = $tenantId and deleted_at is null
            union all
            select c.id from categories c join sub on c.parent_id = sub.id
            where c.tenant_id = $tenantId and c.deleted_at is null
          )
          select id from sub""".query[UUID].to[List]

  /** Convenience create (no owner/detail) — used by existing tests/seed. */
  def create(
      title: String,
      maker: Option[String],
      categoryId: UUID,
      trackingMode: String,
      quantity: Int,
      attributes: Json,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Asset] =
    (fr"""insert into assets (tenant_id, title, maker, category_id, tracking_mode, quantity, attributes)
          values ($tenantId, $title, $maker, $categoryId, $trackingMode, $quantity, $attributes)
          returning""" ++ cols).query[Asset].unique

  /** Full create with owner (house rule) + tracking/parent/acquisition/location — the API path. */
  def insert(
      ownerId: UUID,
      tenantId: UUID,
      title: String,
      maker: Option[String],
      categoryId: UUID,
      vertical: Option[String],
      trackingMode: String,
      quantity: Int,
      parentAssetId: Option[UUID],
      acquisitionCostMinor: Option[Long],
      acquisitionCurrency: Option[String],
      acquisitionDate: Option[LocalDate],
      locationId: Option[UUID],
      attributes: Json
  ): ConnectionIO[Asset] =
    (fr"""insert into assets (owner_id, tenant_id, title, maker, category_id, vertical, tracking_mode, quantity,
            parent_asset_id, acquisition_cost_minor, acquisition_currency, acquisition_date, location_id, attributes)
          values ($ownerId, $tenantId, $title, $maker, $categoryId, $vertical, $trackingMode, $quantity,
            $parentAssetId, $acquisitionCostMinor, $acquisitionCurrency, $acquisitionDate, $locationId, $attributes)
          returning""" ++ cols).query[Asset].unique

  def get(id: UUID, tenantId: UUID): ConnectionIO[Option[Asset]] =
    (fr"select" ++ cols ++ fr"from assets where id = $id and tenant_id = $tenantId and deleted_at is null")
      .query[Asset]
      .option

  def exists(id: UUID, tenantId: UUID): ConnectionIO[Boolean] =
    sql"select exists(select 1 from assets where id = $id and tenant_id = $tenantId and deleted_at is null)"
      .query[Boolean]
      .unique

  /** Edit the base entity's key facts (title/maker/category/status). */
  def update(
      id: UUID,
      title: String,
      maker: Option[String],
      categoryId: UUID,
      ownershipStatus: String,
      attributes: Option[Json] = None,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    attributes match {
      case Some(attrs) =>
        sql"""update assets set title = $title, maker = $maker, category_id = $categoryId,
                ownership_status = $ownershipStatus, attributes = $attrs, updated_at = now()
              where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run
      case None =>
        sql"""update assets set title = $title, maker = $maker, category_id = $categoryId,
                ownership_status = $ownershipStatus, updated_at = now()
              where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run
    }

  def byCategory(categoryId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[Asset]] =
    (fr"select" ++ cols ++ fr"from assets where category_id = $categoryId and tenant_id = $tenantId and deleted_at is null")
      .query[Asset]
      .to[List]

  private val cardCols =
    fr"""a.id, a.title, a.maker, a.category_id, a.vertical, a.tracking_mode, a.quantity, a.parent_asset_id,
         a.acquisition_cost_minor, a.acquisition_currency, a.acquisition_date, a.ownership_status, a.location_id,
         a.attributes, a.custody_status, a.hero_document_id, loc.property_id"""

  final case class HeroMeta(
      s3Key: Option[String],
      visibility: Option[String],
      ownerId: Option[UUID],
      propertyId: Option[UUID]
  )

  /** Faceted list for the Inventory grid, strictly constrained to `tenantId`. */
  def list(
      tenantId: UUID,
      categoryIds: Option[NonEmptyList[UUID]],
      q: Option[String],
      vertical: Option[String] = None,
      propertyId: Option[UUID] = None,
      collectionId: Option[UUID] = None,
      status: Option[String] = None,
      ownerId: Option[UUID] = None,
      tag: Option[UUID] = None,
      locationId: Option[UUID] = None,
      withPhoto: Option[Boolean] = None
  ): ConnectionIO[List[(Asset, Option[UUID], HeroMeta)]] = {
    val collJoin =
      collectionId
        .map(_ => fr"join collection_members cm on cm.asset_id = a.id and cm.tenant_id = $tenantId")
        .getOrElse(Fragment.empty)
    val tagCond =
      tag.map { t =>
        fr"""exists (
               select 1 from entity_tags et
               where et.entity_type = 'asset' and et.entity_id = a.id and et.tag_id = $t and et.tenant_id = $tenantId
               union all
               select 1 from asset_tags atg
               where atg.asset_id = a.id and atg.tag_id = $t and atg.tenant_id = $tenantId
             )"""
      }
    val heroJoin =
      fr"left join documents hd on hd.id = a.hero_document_id and hd.tenant_id = $tenantId and hd.deleted_at is null"
    val photoCond = withPhoto match {
      case Some(true) => Some(fr"hd.s3_key is not null and hd.s3_key <> ''")
      case Some(false) => Some(fr"(hd.s3_key is null or hd.s3_key = '')")
      case None => None
    }
    val conds: List[Fragment] = List(
      Some(fr"a.deleted_at is null"),
      Some(fr"a.tenant_id = $tenantId"),
      categoryIds.map(ids => Fragments.in(fr"a.category_id", ids)),
      vertical.map(v => fr"a.vertical = $v"),
      propertyId.map(pid => fr"loc.property_id = $pid"),
      locationId.map(lid => fr"a.location_id = $lid"),
      collectionId.map(cid => fr"cm.collection_id = $cid"),
      status.map(s => fr"a.ownership_status = $s"),
      ownerId.map(oid => fr"a.owner_id = $oid"),
      tagCond,
      photoCond,
      q.map(s => fr"(a.title ilike ${"%" + s + "%"} or a.maker ilike ${"%" + s + "%"})")
    ).flatten
    val where = conds.reduce((x, y) => x ++ fr"and" ++ y)
    (fr"select" ++ cardCols ++ fr", hd.s3_key, hd.visibility, hd.owner_id, hd.property_id from assets a left join locations loc on loc.id = a.location_id and loc.tenant_id = $tenantId" ++
      heroJoin ++ collJoin ++ fr"where" ++ where ++ fr"order by a.title")
      .query[(Asset, Option[UUID], HeroMeta)]
      .to[List]
  }

  /** Batch-resolve `(tag_id, tag_name)` pills for a list of assets in `tenantId` (zero N+1 queries). */
  def tagsForAssets(assetIds: List[UUID], tenantId: UUID): ConnectionIO[Map[UUID, List[(UUID, String)]]] =
    NonEmptyList.fromList(assetIds.distinct) match {
      case None => FC.pure(Map.empty[UUID, List[(UUID, String)]])
      case Some(nel) =>
        val q =
          fr"""select u.asset_id, t.id, t.name
               from (
                 select et.entity_id as asset_id, et.tag_id
                 from entity_tags et
                 where et.tenant_id = $tenantId and et.entity_type = 'asset' and""" ++ Fragments.in(
            fr"et.entity_id",
            nel
          ) ++
            fr"""union
                 select atg.asset_id, atg.tag_id
                 from asset_tags atg
                 where atg.tenant_id = $tenantId and""" ++ Fragments.in(fr"atg.asset_id", nel) ++
            fr""") u
               join tags t on t.id = u.tag_id and t.tenant_id = $tenantId
               order by t.name"""
        q.query[(UUID, UUID, String)]
          .to[List]
          .map(_.groupMap(_._1) { case (_, tid, tname) => (tid, tname) })
    }

  /** The creator of an asset (for F02 v2 Own-scope checks on the detail/single-record path). */
  def ownerOf(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[UUID]] =
    sql"select owner_id from assets where id = $id and tenant_id = $tenantId and deleted_at is null"
      .query[Option[UUID]]
      .option
      .map(_.flatten)

  // ---- move / custody / hero (W1.4) ------------------------------------------------------------
  def propertyOfLocation(locationId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[UUID]] =
    sql"select property_id from locations where id = $locationId and tenant_id = $tenantId and deleted_at is null"
      .query[UUID]
      .option

  def locationLabel(locationId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[LocationLabel]] =
    sql"""select loc.name, p.id, p.name from locations loc join properties p on p.id = loc.property_id
          where loc.id = $locationId and loc.tenant_id = $tenantId and p.tenant_id = $tenantId"""
      .query[LocationLabel]
      .option

  /** Move the asset: update its current location AND append a tenant-scoped history row. */
  def move(
      assetId: UUID,
      locationId: Option[UUID],
      actor: UUID,
      note: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    for {
      n <-
        sql"""update assets set location_id = $locationId, updated_at = now()
              where id = $assetId and tenant_id = $tenantId and deleted_at is null""".update.run
      _ <-
        if (n == 0) doobie.free.connection.unit
        else
          sql"""insert into asset_location_history (tenant_id, asset_id, location_id, moved_by, note)
                values ($tenantId, $assetId, $locationId, $actor, $note)""".update.run.map(_ => ())
    } yield n

  /** Change custody: update current custody AND append a tenant-scoped history row. */
  def changeCustody(
      assetId: UUID,
      status: String,
      actor: UUID,
      note: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    for {
      n <-
        sql"""update assets set custody_status = $status, updated_at = now()
              where id = $assetId and tenant_id = $tenantId and deleted_at is null""".update.run
      _ <-
        if (n == 0) doobie.free.connection.unit
        else
          sql"""insert into asset_custody_history (tenant_id, asset_id, custody_status, changed_by, note)
                values ($tenantId, $assetId, $status, $actor, $note)""".update.run.map(_ => ())
    } yield n

  /** F19 — a disposal/loss lifecycle event closes the asset (sets `ownership_status`). */
  def setOwnershipStatus(assetId: UUID, status: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""update assets set ownership_status = $status, updated_at = now()
          where id = $assetId and tenant_id = $tenantId and deleted_at is null""".update.run

  /** Set the asset's hero photo to a document (F05). */
  def setHero(assetId: UUID, documentId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""update assets set hero_document_id = $documentId, updated_at = now()
          where id = $assetId and tenant_id = $tenantId and deleted_at is null""".update.run

  def locationHistory(assetId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[LocationHistoryRow]] =
    sql"""select h.id, loc.name, p.name, u.display_name, h.moved_at, h.note
          from asset_location_history h
          left join locations loc on loc.id = h.location_id and loc.tenant_id = $tenantId
          left join properties p on p.id = loc.property_id and p.tenant_id = $tenantId
          left join users u on u.id = h.moved_by and u.tenant_id = $tenantId
          where h.asset_id = $assetId and h.tenant_id = $tenantId order by h.moved_at desc"""
      .query[LocationHistoryRow]
      .to[List]

  def custodyHistory(assetId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[CustodyHistoryRow]] =
    sql"""select h.id, h.custody_status, u.display_name, h.changed_at, h.note
          from asset_custody_history h left join users u on u.id = h.changed_by and u.tenant_id = $tenantId
          where h.asset_id = $assetId and h.tenant_id = $tenantId order by h.changed_at desc"""
      .query[CustodyHistoryRow]
      .to[List]
}
