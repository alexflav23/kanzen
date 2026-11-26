package com.kanzen.product

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

/** F35 — when is a product due reorder? */
object ProductService {
  def needsReorder(stockStatus: String): Boolean = stockStatus == "out" || stockStatus == "low"
}

final case class Product(id: UUID, name: String, stockStatus: String, preferredSpec: Option[String])

/** A product row enriched with its preferred vendor + buy-link (F35 §5 — "where to buy"). */
final case class ProductListRow(
    id: UUID,
    name: String,
    stockStatus: String,
    preferredSpec: Option[String],
    unit: Option[String],
    vendor: Option[String],
    buyUrl: Option[String]
)

/** F35 — consumables/products with stock status + preferred vendors (buy links). */
object ProductRepo {
  def create(
      name: String,
      preferredSpec: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Product] =
    sql"""insert into products (tenant_id, name, preferred_spec) values ($tenantId, $name, $preferredSpec)
          returning id, name, stock_status, preferred_spec""".query[Product].unique

  def insertOwned(
      ownerId: UUID,
      name: String,
      preferredSpec: Option[String],
      unit: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Product] =
    sql"""insert into products (tenant_id, owner_id, name, preferred_spec, unit) values ($tenantId, $ownerId, $name, $preferredSpec, $unit)
          returning id, name, stock_status, preferred_spec""".query[Product].unique

  def list(tenantId: UUID): ConnectionIO[List[Product]] =
    sql"select id, name, stock_status, preferred_spec from products where tenant_id = $tenantId and deleted_at is null order by name"
      .query[Product]
      .to[List]

  def list: ConnectionIO[List[Product]] = list(Tenant.DefaultId)

  /** List enriched with each product's preferred vendor + buy-link (preferred first, else any). */
  def listView(tenantId: UUID): ConnectionIO[List[ProductListRow]] =
    sql"""select p.id, p.name, p.stock_status, p.preferred_spec, p.unit, v.vendor_name, v.buy_url
          from products p
          left join lateral (
            select vendor_name, buy_url from product_vendors
            where product_id = p.id and tenant_id = $tenantId order by preferred desc limit 1
          ) v on true
          where p.tenant_id = $tenantId and p.deleted_at is null
          order by p.name"""
      .query[ProductListRow]
      .to[List]

  def listView: ConnectionIO[List[ProductListRow]] = listView(Tenant.DefaultId)

  def exists(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from products where id = $id and tenant_id = $tenantId and deleted_at is null)"
      .query[Boolean]
      .unique

  def addVendor(
      productId: UUID,
      vendorName: Option[String],
      buyUrl: Option[String],
      preferred: Boolean,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""insert into product_vendors (tenant_id, product_id, vendor_name, buy_url, preferred)
          values ($tenantId, $productId, $vendorName, $buyUrl, $preferred)""".update.run

  def setStock(id: UUID, status: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update products set stock_status = $status where id = $id and tenant_id = $tenantId and deleted_at is null".update.run

  /** owner + property of a product (for the F34 event envelope). */
  def ownerAndProperty(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[(UUID, Option[UUID])]] =
    sql"select owner_id, property_id from products where id = $id and tenant_id = $tenantId"
      .query[(UUID, Option[UUID])]
      .option

  def needingReorder(tenantId: UUID): ConnectionIO[List[Product]] =
    sql"select id, name, stock_status, preferred_spec from products where tenant_id = $tenantId and stock_status in ('out','low') and deleted_at is null"
      .query[Product]
      .to[List]

  def needingReorder: ConnectionIO[List[Product]] = needingReorder(Tenant.DefaultId)
}
