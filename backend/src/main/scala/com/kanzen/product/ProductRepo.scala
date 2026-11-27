package com.kanzen.product

import cats.data.NonEmptyList
import cats.syntax.all._
import com.kanzen.authz.Authorizer
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.time.Instant
import java.util.UUID

/** F35 — when is a product due reorder? Supports both canonical `out_of_stock` and legacy `out`. */
object ProductService {
  def needsReorder(stockStatus: String): Boolean =
    stockStatus == "out" || stockStatus == "out_of_stock" || stockStatus == "low"

  /** Derive canonical stock status from resulting quantity and optional `minStockQty` policy. */
  def deriveStockStatus(
      resultingQty: BigDecimal,
      minStockQty: Option[BigDecimal],
      reason: String
  ): String = reason match {
    case "mark_out" => "out_of_stock"
    case "mark_low" => "low"
    case _ =>
      if (resultingQty <= BigDecimal(0)) "out_of_stock"
      else if (minStockQty.exists(m => resultingQty <= m)) "low"
      else "in_stock"
  }
}

final case class Product(id: UUID, name: String, stockStatus: String, preferredSpec: Option[String])

/** Enriched product row for shelf listing + filtering (Issue #22). */
final case class ProductListRow(
    id: UUID,
    name: String,
    stockStatus: String,
    preferredSpec: Option[String],
    unit: Option[String],
    vendor: Option[String],
    buyUrl: Option[String],
    propertyId: Option[UUID] = None,
    propertyName: Option[String] = None,
    locationId: Option[UUID] = None,
    locationName: Option[String] = None,
    taxonomyNodeId: Option[UUID] = None,
    taxonomyNodeName: Option[String] = None,
    preferredVendorId: Option[UUID] = None,
    brandId: Option[UUID] = None,
    brandName: Option[String] = None,
    currentQty: BigDecimal = BigDecimal(0),
    minStockQty: Option[BigDecimal] = None,
    reorderQty: Option[BigDecimal] = None,
    manualCadenceDays: Option[BigDecimal] = None
)

final case class ProductVendorRow(
    id: UUID,
    productId: UUID,
    vendorId: Option[UUID],
    vendorName: Option[String],
    buyUrl: Option[String],
    sku: Option[String],
    unitPriceMinor: Option[Long],
    currency: Option[String],
    leadTimeDays: Option[Int],
    isPreferred: Boolean,
    createdAt: Instant
)

final case class StockMovementRow(
    id: UUID,
    productId: UUID,
    deltaQty: BigDecimal,
    resultingQty: BigDecimal,
    previousStatus: Option[String],
    resultingStatus: String,
    reason: String,
    notes: Option[String],
    actorId: Option[UUID],
    actorName: Option[String],
    createdAt: Instant
)

final case class ProductDocumentRef(
    id: UUID,
    name: String,
    category: String,
    contentType: Option[String],
    sizeBytes: Option[Long],
    visibility: String,
    propertyId: Option[UUID],
    role: Option[String],
    createdAt: Instant
)

final case class ProductTaskRef(
    id: UUID,
    title: String,
    status: String,
    priority: String
)

final case class ProductListItemRef(
    id: UUID,
    listId: UUID,
    listName: String,
    name: String,
    qty: Int,
    status: String
)

/** F35 / Issue #22 — Products, preferred suppliers, immutable stock movements, and linked records, strictly scoped to
  * `tenantId` and `property_ids` scope.
  */
object ProductRepo {

  /** Compute effective property scope for a user combining `user_property_scopes`, recursive `team_property_scopes`,
    * and `Authorizer.propertyScope("product")` (`permission_rules.property_ids`). `None` = unrestricted across tenant;
    * `Some(set)` = restricted strictly to `set` (empty set = zero properties accessible).
    */
  def effectivePropertyScope(
      userId: UUID,
      authz: Authorizer,
      tenantId: UUID
  ): ConnectionIO[Option[Set[UUID]]] =
    sql"""with recursive my_teams as (
            select t.id, t.parent_team_id
            from teams t join team_members m on m.team_id = t.id
            where m.user_id = $userId and m.tenant_id = $tenantId and t.tenant_id = $tenantId and t.deleted_at is null
            union
            select p.id, p.parent_team_id
            from teams p join my_teams c on p.id = c.parent_team_id
            where p.tenant_id = $tenantId and p.deleted_at is null
          )
          select property_id from user_property_scopes where user_id = $userId and tenant_id = $tenantId
          union
          select property_id from team_property_scopes where team_id in (select id from my_teams) and tenant_id = $tenantId"""
      .query[UUID]
      .to[Set]
      .map { dbScopes =>
        val userTeamOpt = if (dbScopes.nonEmpty) Some(dbScopes) else None
        val ruleOpt = authz.propertyScope("product")
        (userTeamOpt, ruleOpt) match {
          case (Some(a), Some(b)) => Some(a intersect b)
          case (Some(a), None) => Some(a)
          case (None, Some(b)) => Some(b)
          case (None, None) => None
        }
      }

  def create(
      name: String,
      preferredSpec: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Product] =
    sql"""insert into products (tenant_id, name, preferred_spec)
          values ($tenantId, $name, $preferredSpec)
          returning id, name, stock_status, preferred_spec""".query[Product].unique

  def insertOwned(
      ownerId: UUID,
      name: String,
      preferredSpec: Option[String],
      unit: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Product] =
    sql"""insert into products (tenant_id, owner_id, name, preferred_spec, unit)
          values ($tenantId, $ownerId, $name, $preferredSpec, $unit)
          returning id, name, stock_status, preferred_spec""".query[Product].unique

  def insertEnriched(
      ownerId: UUID,
      tenantId: UUID,
      name: String,
      preferredSpec: Option[String],
      unit: Option[String],
      propertyId: Option[UUID],
      locationId: Option[UUID],
      taxonomyNodeId: Option[UUID],
      preferredVendorId: Option[UUID],
      brandId: Option[UUID],
      currentQty: BigDecimal,
      minStockQty: Option[BigDecimal],
      reorderQty: Option[BigDecimal],
      manualCadenceDays: Option[BigDecimal],
      stockStatus: String
  ): ConnectionIO[UUID] =
    sql"""insert into products (
            tenant_id, owner_id, name, preferred_spec, unit,
            property_id, location_id, taxonomy_node_id, preferred_vendor_id, brand_id,
            current_qty, min_stock_qty, reorder_qty, manual_cadence_days, stock_status
          ) values (
            $tenantId, $ownerId, $name, $preferredSpec, $unit,
            $propertyId, $locationId, $taxonomyNodeId, $preferredVendorId, $brandId,
            $currentQty, $minStockQty, $reorderQty, $manualCadenceDays, $stockStatus
          ) returning id""".query[UUID].unique

  def updateProduct(
      id: UUID,
      tenantId: UUID,
      name: String,
      preferredSpec: Option[String],
      unit: Option[String],
      propertyId: Option[UUID],
      locationId: Option[UUID],
      taxonomyNodeId: Option[UUID],
      preferredVendorId: Option[UUID],
      brandId: Option[UUID],
      minStockQty: Option[BigDecimal],
      reorderQty: Option[BigDecimal],
      manualCadenceDays: Option[BigDecimal]
  ): ConnectionIO[Int] =
    sql"""update products
          set name = $name,
              preferred_spec = $preferredSpec,
              unit = $unit,
              property_id = $propertyId,
              location_id = $locationId,
              taxonomy_node_id = $taxonomyNodeId,
              preferred_vendor_id = $preferredVendorId,
              brand_id = $brandId,
              min_stock_qty = $minStockQty,
              reorder_qty = $reorderQty,
              manual_cadence_days = $manualCadenceDays
          where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run

  def list(tenantId: UUID): ConnectionIO[List[Product]] =
    sql"select id, name, stock_status, preferred_spec from products where tenant_id = $tenantId and deleted_at is null order by name"
      .query[Product]
      .to[List]

  def list: ConnectionIO[List[Product]] = list(Tenant.DefaultId)

  private final case class ProductRowPart1(
      id: UUID,
      name: String,
      stockStatus: String,
      preferredSpec: Option[String],
      unit: Option[String],
      vendor: Option[String],
      buyUrl: Option[String],
      propertyId: Option[UUID],
      propertyName: Option[String],
      locationId: Option[UUID],
      locationName: Option[String]
  )

  private final case class ProductRowPart2(
      taxonomyNodeId: Option[UUID],
      taxonomyNodeName: Option[String],
      preferredVendorId: Option[UUID],
      brandId: Option[UUID],
      brandName: Option[String],
      currentQty: BigDecimal,
      minStockQty: Option[BigDecimal],
      reorderQty: Option[BigDecimal],
      manualCadenceDays: Option[BigDecimal]
  )

  private def combineRow(p1: ProductRowPart1, p2: ProductRowPart2): ProductListRow =
    ProductListRow(
      p1.id,
      p1.name,
      p1.stockStatus,
      p1.preferredSpec,
      p1.unit,
      p1.vendor,
      p1.buyUrl,
      p1.propertyId,
      p1.propertyName,
      p1.locationId,
      p1.locationName,
      p2.taxonomyNodeId,
      p2.taxonomyNodeName,
      p2.preferredVendorId,
      p2.brandId,
      p2.brandName,
      p2.currentQty,
      p2.minStockQty,
      p2.reorderQty,
      p2.manualCadenceDays
    )

  private def queryProducts(whereExtra: Fragment, tenantId: UUID): ConnectionIO[List[ProductListRow]] =
    (fr"""select p.id,
                 p.name,
                 p.stock_status,
                 p.preferred_spec,
                 p.unit,
                 coalesce(v.vendor_name, vd.name),
                 v.buy_url,
                 p.property_id,
                 pr.name,
                 p.location_id,
                 loc.name,
                 p.taxonomy_node_id,
                 tn.name,
                 p.preferred_vendor_id,
                 p.brand_id,
                 br.name,
                 p.current_qty,
                 p.min_stock_qty,
                 p.reorder_qty,
                 p.manual_cadence_days
          from products p
          left join lateral (
            select vendor_name, buy_url
            from product_vendors
            where product_id = p.id and tenant_id = $tenantId
            order by preferred desc, created_at asc
            limit 1
          ) v on true
          left join vendors vd on vd.id = p.preferred_vendor_id and vd.tenant_id = $tenantId and vd.deleted_at is null
          left join properties pr on pr.id = p.property_id and pr.tenant_id = $tenantId and pr.deleted_at is null
          left join locations loc on loc.id = p.location_id and loc.tenant_id = $tenantId and loc.deleted_at is null
          left join taxonomy_nodes tn on tn.id = p.taxonomy_node_id and tn.tenant_id = $tenantId
          left join brands br on br.id = p.brand_id and br.deleted_at is null
          where p.tenant_id = $tenantId and p.deleted_at is null """ ++ whereExtra ++
      fr"order by p.name")
      .query[(ProductRowPart1, ProductRowPart2)]
      .to[List]
      .map(_.map { case (p1, p2) => combineRow(p1, p2) })

  /** List enriched with preferred vendor + property + location + classification, filtered by tenant and property scope.
    */
  def listViewFiltered(
      tenantId: UUID,
      propertyScope: Option[Set[UUID]],
      propertyId: Option[UUID] = None,
      locationId: Option[UUID] = None,
      stockStatus: Option[String] = None,
      q: Option[String] = None
  ): ConnectionIO[List[ProductListRow]] = {
    val propFilter = propertyId.fold(Fragment.empty)(pid => fr"and p.property_id = $pid")
    val locFilter = locationId.fold(Fragment.empty)(lid => fr"and p.location_id = $lid")
    val statusFilter = stockStatus.filter(_.nonEmpty).fold(Fragment.empty) {
      case "out" | "out_of_stock" => fr"and p.stock_status in ('out', 'out_of_stock')"
      case st => fr"and p.stock_status = $st"
    }
    val qFilter = q.map(_.trim).filter(_.nonEmpty).fold(Fragment.empty) { s =>
      val pat = "%" + s + "%"
      fr"and (p.name ilike $pat or coalesce(p.preferred_spec, '') ilike $pat)"
    }
    val extra = propFilter ++ locFilter ++ statusFilter ++ qFilter
    propertyScope match {
      case Some(allowed) =>
        NonEmptyList.fromList(allowed.toList) match {
          case None => List.empty[ProductListRow].pure[ConnectionIO]
          case Some(nel) => queryProducts(extra ++ fr"and" ++ Fragments.in(fr"p.property_id", nel), tenantId)
        }
      case None => queryProducts(extra, tenantId)
    }
  }

  def listView(tenantId: UUID): ConnectionIO[List[ProductListRow]] =
    listViewFiltered(tenantId, None)

  def listView: ConnectionIO[List[ProductListRow]] = listView(Tenant.DefaultId)

  def findInScope(
      id: UUID,
      propertyScope: Option[Set[UUID]],
      tenantId: UUID
  ): ConnectionIO[Option[ProductListRow]] =
    propertyScope match {
      case Some(allowed) =>
        NonEmptyList.fromList(allowed.toList) match {
          case None => Option.empty[ProductListRow].pure[ConnectionIO]
          case Some(nel) =>
            queryProducts(fr"and p.id = $id and" ++ Fragments.in(fr"p.property_id", nel), tenantId).map(_.headOption)
        }
      case None =>
        queryProducts(fr"and p.id = $id", tenantId).map(_.headOption)
    }

  def attributesOf(id: UUID, tenantId: UUID): ConnectionIO[Json] =
    sql"select attributes from products where id = $id and tenant_id = $tenantId and deleted_at is null"
      .query[Json]
      .option
      .map(_.getOrElse(Json.obj()))

  def exists(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from products where id = $id and tenant_id = $tenantId and deleted_at is null)"
      .query[Boolean]
      .unique

  /** Validate referenced tenant entities (`property_id`, `location_id`, `taxonomy_node_id`, `preferred_vendor_id`,
    * `brand_id`). Returns `Left(errorMessage)` on mismatch or cross-tenant ID.
    */
  def validateReferences(
      tenantId: UUID,
      propertyId: Option[UUID],
      locationId: Option[UUID],
      taxonomyNodeId: Option[UUID],
      preferredVendorId: Option[UUID],
      brandId: Option[UUID]
  ): ConnectionIO[Either[String, Option[UUID]]] =
    for {
      propOk <- propertyId.fold(true.pure[ConnectionIO]) { pid =>
        sql"select exists(select 1 from properties where id = $pid and tenant_id = $tenantId and deleted_at is null)"
          .query[Boolean]
          .unique
      }
      locPropOpt <- locationId.fold(Option.empty[Option[UUID]].pure[ConnectionIO]) { lid =>
        sql"select property_id from locations where id = $lid and tenant_id = $tenantId and deleted_at is null"
          .query[UUID]
          .option
          .map(Some(_))
      }
      taxOk <- taxonomyNodeId.fold(true.pure[ConnectionIO]) { tid =>
        sql"select exists(select 1 from taxonomy_nodes where id = $tid and tenant_id = $tenantId)"
          .query[Boolean]
          .unique
      }
      vendOk <- preferredVendorId.fold(true.pure[ConnectionIO]) { vid =>
        sql"select exists(select 1 from vendors where id = $vid and tenant_id = $tenantId and deleted_at is null)"
          .query[Boolean]
          .unique
      }
      brandOk <- brandId.fold(true.pure[ConnectionIO]) { bid =>
        sql"select exists(select 1 from brands where id = $bid and deleted_at is null)"
          .query[Boolean]
          .unique
      }
    } yield {
      if (!propOk) Left("property not found in tenant")
      else if (locPropOpt.contains(None)) Left("location not found in tenant")
      else if (locPropOpt.flatten.exists(lp => propertyId.exists(_ != lp)))
        Left("location does not belong to the specified property")
      else if (!taxOk) Left("taxonomy node not found in tenant")
      else if (!vendOk) Left("preferred vendor not found in tenant")
      else if (!brandOk) Left("brand not found in catalogue")
      else Right(propertyId.orElse(locPropOpt.flatten))
    }

  // ── Preferred & alternate suppliers (product_vendors) ──────────────────────

  def addVendor(
      productId: UUID,
      vendorName: Option[String],
      buyUrl: Option[String],
      preferred: Boolean,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""insert into product_vendors (tenant_id, product_id, vendor_name, buy_url, preferred)
          values ($tenantId, $productId, $vendorName, $buyUrl, $preferred)""".update.run

  def listVendorsForProduct(productId: UUID, tenantId: UUID): ConnectionIO[List[ProductVendorRow]] =
    sql"""select pv.id,
                 pv.product_id,
                 pv.vendor_id,
                 coalesce(pv.vendor_name, v.name),
                 pv.buy_url,
                 pv.sku,
                 pv.unit_price_minor,
                 pv.currency,
                 pv.lead_time_days,
                 pv.preferred,
                 pv.created_at
          from product_vendors pv
          left join vendors v on v.id = pv.vendor_id and v.tenant_id = $tenantId and v.deleted_at is null
          where pv.product_id = $productId and pv.tenant_id = $tenantId
          order by pv.preferred desc, pv.created_at asc"""
      .query[ProductVendorRow]
      .to[List]

  def createProductVendor(
      tenantId: UUID,
      productId: UUID,
      vendorId: Option[UUID],
      vendorName: Option[String],
      buyUrl: Option[String],
      sku: Option[String],
      unitPriceMinor: Option[Long],
      currency: Option[String],
      leadTimeDays: Option[Int],
      isPreferred: Boolean
  ): ConnectionIO[ProductVendorRow] =
    for {
      resolvedName <- (vendorName.map(_.trim).filter(_.nonEmpty), vendorId) match {
        case (Some(n), _) => (Some(n): Option[String]).pure[ConnectionIO]
        case (None, Some(vid)) =>
          sql"select name from vendors where id = $vid and tenant_id = $tenantId and deleted_at is null"
            .query[String]
            .option
        case (None, None) => Option.empty[String].pure[ConnectionIO]
      }
      _ <-
        if (isPreferred)
          sql"update product_vendors set preferred = false where product_id = $productId and tenant_id = $tenantId".update.run.void *>
            vendorId.traverse_(vid =>
              sql"update products set preferred_vendor_id = $vid where id = $productId and tenant_id = $tenantId".update.run.void
            )
        else ().pure[ConnectionIO]
      pvid <- sql"""insert into product_vendors (
                      tenant_id, product_id, vendor_id, vendor_name, buy_url, sku, unit_price_minor, currency, lead_time_days, preferred
                    ) values (
                      $tenantId, $productId, $vendorId, $resolvedName, $buyUrl, $sku, $unitPriceMinor, $currency, $leadTimeDays, $isPreferred
                    ) returning id""".query[UUID].unique
      rows <- listVendorsForProduct(productId, tenantId)
    } yield rows.find(_.id == pvid).get

  def updateProductVendor(
      tenantId: UUID,
      productId: UUID,
      pvId: UUID,
      vendorId: Option[UUID],
      vendorName: Option[String],
      buyUrl: Option[String],
      sku: Option[String],
      unitPriceMinor: Option[Long],
      currency: Option[String],
      leadTimeDays: Option[Int],
      isPreferred: Boolean
  ): ConnectionIO[Option[ProductVendorRow]] =
    sql"select exists(select 1 from product_vendors where id = $pvId and product_id = $productId and tenant_id = $tenantId)"
      .query[Boolean]
      .unique
      .flatMap {
        case false => Option.empty[ProductVendorRow].pure[ConnectionIO]
        case true =>
          for {
            resolvedName <- (vendorName.map(_.trim).filter(_.nonEmpty), vendorId) match {
              case (Some(n), _) => (Some(n): Option[String]).pure[ConnectionIO]
              case (None, Some(vid)) =>
                sql"select name from vendors where id = $vid and tenant_id = $tenantId and deleted_at is null"
                  .query[String]
                  .option
              case (None, None) => Option.empty[String].pure[ConnectionIO]
            }
            _ <-
              if (isPreferred)
                sql"update product_vendors set preferred = false where product_id = $productId and tenant_id = $tenantId and id <> $pvId".update.run.void *>
                  sql"update products set preferred_vendor_id = $vendorId where id = $productId and tenant_id = $tenantId".update.run.void
              else ().pure[ConnectionIO]
            _ <- sql"""update product_vendors
                       set vendor_id = $vendorId,
                           vendor_name = $resolvedName,
                           buy_url = $buyUrl,
                           sku = $sku,
                           unit_price_minor = $unitPriceMinor,
                           currency = $currency,
                           lead_time_days = $leadTimeDays,
                           preferred = $isPreferred
                       where id = $pvId and product_id = $productId and tenant_id = $tenantId""".update.run
            rows <- listVendorsForProduct(productId, tenantId)
          } yield rows.find(_.id == pvId)
      }

  def deleteProductVendor(tenantId: UUID, productId: UUID, pvId: UUID): ConnectionIO[Int] =
    sql"delete from product_vendors where id = $pvId and product_id = $productId and tenant_id = $tenantId".update.run

  // ── Immutable stock movements & stock status transitions ───────────────────

  /** Legacy direct status setter preserved for repository test compatibility; API callers record audited movements. */
  def setStock(id: UUID, status: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update products set stock_status = $status where id = $id and tenant_id = $tenantId and deleted_at is null".update.run

  def recordMovement(
      tenantId: UUID,
      productId: UUID,
      deltaQty: BigDecimal,
      reason: String,
      notes: Option[String],
      actorId: Option[UUID],
      explicitStatus: Option[String] = None,
      countedQtyOverride: Option[BigDecimal] = None
  ): ConnectionIO[Option[StockMovementRow]] =
    sql"""select current_qty, min_stock_qty, stock_status
          from products
          where id = $productId and tenant_id = $tenantId and deleted_at is null"""
      .query[(BigDecimal, Option[BigDecimal], String)]
      .option
      .flatMap {
        case None => Option.empty[StockMovementRow].pure[ConnectionIO]
        case Some((currQty, minQty, prevStatus)) =>
          val (effectiveDelta, resultingQty) = countedQtyOverride match {
            case Some(counted) =>
              val bounded = counted.max(BigDecimal(0))
              (bounded - currQty, bounded)
            case None if reason == "mark_out" =>
              (-currQty, BigDecimal(0))
            case None =>
              val res = (currQty + deltaQty).max(BigDecimal(0))
              (res - currQty, res)
          }
          val resultingStatus = explicitStatus.getOrElse(ProductService.deriveStockStatus(resultingQty, minQty, reason))
          for {
            mid <- sql"""insert into product_stock_movements (
                           tenant_id, product_id, delta_qty, resulting_qty, previous_status, resulting_status, reason, notes, actor_id
                         ) values (
                           $tenantId, $productId, $effectiveDelta, $resultingQty, $prevStatus, $resultingStatus, $reason, $notes, $actorId
                         ) returning id""".query[UUID].unique
            _ <- sql"""update products
                       set current_qty = $resultingQty,
                           stock_status = $resultingStatus
                       where id = $productId and tenant_id = $tenantId and deleted_at is null""".update.run
            movements <- listMovements(productId, tenantId)
          } yield movements.find(_.id == mid)
      }

  def listMovements(productId: UUID, tenantId: UUID): ConnectionIO[List[StockMovementRow]] =
    sql"""select m.id,
                 m.product_id,
                 m.delta_qty,
                 m.resulting_qty,
                 m.previous_status,
                 m.resulting_status,
                 m.reason,
                 m.notes,
                 m.actor_id,
                 u.display_name,
                 m.created_at
          from product_stock_movements m
          left join users u on u.id = m.actor_id and u.tenant_id = $tenantId
          where m.product_id = $productId and m.tenant_id = $tenantId
          order by m.created_at desc, m.id desc"""
      .query[StockMovementRow]
      .to[List]

  // ── Polymorphic links (documents, tasks, shopping-list items) ──────────────

  def linkedDocuments(
      productId: UUID,
      tenantId: UUID,
      isPrincipal: Boolean,
      propertyScope: Option[Set[UUID]]
  ): ConnectionIO[List[ProductDocumentRef]] =
    sql"""select d.id, d.name, d.category, d.content_type, d.size_bytes, d.visibility, d.property_id, dl.role, d.created_at
          from documents d
          join document_links dl on dl.document_id = d.id and dl.tenant_id = $tenantId
          where dl.target_type = 'product'
            and dl.target_id = $productId
            and d.tenant_id = $tenantId
            and d.deleted_at is null
          order by d.created_at desc"""
      .query[ProductDocumentRef]
      .to[List]
      .map { docs =>
        docs.filter { d =>
          (isPrincipal || d.visibility != "principal_private") &&
          propertyScope.forall(allowed => d.propertyId.forall(allowed.contains))
        }
      }

  def linkDocumentToProduct(
      tenantId: UUID,
      productId: UUID,
      documentId: UUID,
      role: Option[String]
  ): ConnectionIO[Boolean] =
    sql"select exists(select 1 from documents where id = $documentId and tenant_id = $tenantId and deleted_at is null)"
      .query[Boolean]
      .unique
      .flatMap {
        case false => false.pure[ConnectionIO]
        case true =>
          sql"""insert into document_links (tenant_id, document_id, target_type, target_id, role)
                values ($tenantId, $documentId, 'product', $productId, $role)
                on conflict (document_id, target_type, target_id) do update set role = excluded.role""".update.run
            .as(true)
      }

  def unlinkDocumentFromProduct(tenantId: UUID, productId: UUID, documentId: UUID): ConnectionIO[Int] =
    sql"""delete from document_links
          where tenant_id = $tenantId and document_id = $documentId and target_type = 'product' and target_id = $productId""".update.run

  def linkedTasks(productId: UUID, tenantId: UUID): ConnectionIO[List[ProductTaskRef]] =
    sql"""select t.id, t.title, t.status, t.priority
          from task_links tl
          join tasks t on t.id = tl.task_id and t.tenant_id = $tenantId and t.status <> 'cancelled'
          where tl.target_type = 'product' and tl.target_id = $productId and tl.tenant_id = $tenantId
          order by t.created_at desc"""
      .query[ProductTaskRef]
      .to[List]

  def linkTaskToProduct(tenantId: UUID, productId: UUID, taskId: UUID): ConnectionIO[Boolean] =
    sql"select exists(select 1 from tasks where id = $taskId and tenant_id = $tenantId and status <> 'cancelled')"
      .query[Boolean]
      .unique
      .flatMap {
        case false => false.pure[ConnectionIO]
        case true =>
          sql"""insert into task_links (tenant_id, task_id, target_type, target_id)
                values ($tenantId, $taskId, 'product', $productId)
                on conflict do nothing""".update.run
            .as(true)
      }

  def unlinkTaskFromProduct(tenantId: UUID, productId: UUID, taskId: UUID): ConnectionIO[Int] =
    sql"""delete from task_links
          where tenant_id = $tenantId and task_id = $taskId and target_type = 'product' and target_id = $productId""".update.run

  def linkedListItems(productId: UUID, tenantId: UUID): ConnectionIO[List[ProductListItemRef]] =
    sql"""select li.id, li.list_id, sl.name, li.name, li.qty, li.status
          from list_items li
          join shopping_lists sl on sl.id = li.list_id and sl.tenant_id = $tenantId and sl.deleted_at is null
          where li.tenant_id = $tenantId and li.product_id = $productId
          order by li.created_at desc"""
      .query[ProductListItemRef]
      .to[List]

  /** owner + property of a product (for the F34 event envelope). */
  def ownerAndProperty(
      id: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Option[(Option[UUID], Option[UUID])]] =
    sql"select owner_id, property_id from products where id = $id and tenant_id = $tenantId"
      .query[(Option[UUID], Option[UUID])]
      .option

  def needingReorder(tenantId: UUID): ConnectionIO[List[Product]] =
    sql"""select id, name, stock_status, preferred_spec
          from products
          where tenant_id = $tenantId and stock_status in ('out', 'out_of_stock', 'low') and deleted_at is null
          order by name"""
      .query[Product]
      .to[List]

  def needingReorder: ConnectionIO[List[Product]] = needingReorder(Tenant.DefaultId)
}
