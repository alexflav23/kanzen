package com.kanzen.asset

import cats.data.NonEmptyList
import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

/** F04 / Issue #28 — asset collections: named groupings of registry assets with optional display-currency override and
  * batch multi-currency valuation breakdown.
  */
final case class Collection(
    id: UUID,
    name: String,
    description: Option[String],
    memberCount: Int,
    displayCurrency: Option[String] = None
)

final case class CollectionMember(
    assetId: UUID,
    title: String,
    maker: Option[String] = None,
    amountMinor: Option[Long] = None,
    currency: Option[String] = None
)

object CollectionRepo {
  def list(tenantId: UUID): ConnectionIO[List[Collection]] =
    sql"""select c.id, c.name, c.description,
            (select count(*) from collection_members m
             join assets a on a.id = m.asset_id and a.deleted_at is null and a.tenant_id = $tenantId
             where m.collection_id = c.id and m.tenant_id = $tenantId),
            c.display_currency
          from collections c
          where c.deleted_at is null and c.tenant_id = $tenantId
          order by c.name"""
      .query[(UUID, String, Option[String], Int, Option[String])]
      .to[List]
      .map(_.map { case (i, n, d, ct, dc) => Collection(i, n, d, ct, dc) })

  def list: ConnectionIO[List[Collection]] = list(Tenant.DefaultId)

  def find(id: UUID, tenantId: UUID): ConnectionIO[Option[Collection]] =
    sql"""select c.id, c.name, c.description,
            (select count(*) from collection_members m
             join assets a on a.id = m.asset_id and a.deleted_at is null and a.tenant_id = $tenantId
             where m.collection_id = c.id and m.tenant_id = $tenantId),
            c.display_currency
          from collections c
          where c.id = $id and c.deleted_at is null and c.tenant_id = $tenantId"""
      .query[(UUID, String, Option[String], Int, Option[String])]
      .option
      .map(_.map { case (i, n, d, ct, dc) => Collection(i, n, d, ct, dc) })

  def members(
      collectionId: UUID,
      tenantId: UUID = Tenant.DefaultId,
      includeMarketValue: Boolean = true
  ): ConnectionIO[List[CollectionMember]] =
    if (includeMarketValue)
      sql"""select a.id, a.title, a.maker,
                   coalesce(mv.amount_minor, a.acquisition_cost_minor),
                   coalesce(mv.currency, a.acquisition_currency)
            from collection_members m
            join assets a on a.id = m.asset_id
            left join lateral (
              select amount_minor, currency
              from asset_valuation_snapshots s
              where s.asset_id = a.id and s.tenant_id = $tenantId and s.kind = 'market'
              order by s.valued_at desc, s.created_at desc
              limit 1
            ) mv on true
            where m.collection_id = $collectionId and m.tenant_id = $tenantId
              and a.tenant_id = $tenantId and a.deleted_at is null
            order by a.title"""
        .query[(UUID, String, Option[String], Option[Long], Option[String])]
        .to[List]
        .map(_.map { case (i, t, mk, amt, ccy) => CollectionMember(i, t, mk, amt, ccy) })
    else
      sql"""select a.id, a.title, a.maker, a.acquisition_cost_minor, a.acquisition_currency
            from collection_members m
            join assets a on a.id = m.asset_id
            where m.collection_id = $collectionId and m.tenant_id = $tenantId
              and a.tenant_id = $tenantId and a.deleted_at is null
            order by a.title"""
        .query[(UUID, String, Option[String], Option[Long], Option[String])]
        .to[List]
        .map(_.map { case (i, t, mk, amt, ccy) => CollectionMember(i, t, mk, amt, ccy) })

  /** Batch fetch `(collection_id, amount_minor, currency)` for all member assets across `collectionIds` within
    * `tenantId` (zero N+1 queries).
    */
  def memberAmountsByCollection(
      collectionIds: List[UUID],
      includeMarketValue: Boolean,
      tenantId: UUID
  ): ConnectionIO[Map[UUID, List[(Long, String)]]] =
    NonEmptyList.fromList(collectionIds.distinct) match {
      case None => Map.empty[UUID, List[(Long, String)]].pure[ConnectionIO]
      case Some(nel) =>
        val q =
          if (includeMarketValue)
            fr"""select m.collection_id,
                        coalesce(mv.amount_minor, a.acquisition_cost_minor) as amt,
                        upper(trim(coalesce(mv.currency, a.acquisition_currency, 'GBP'))) as ccy
                 from collection_members m
                 join assets a on a.id = m.asset_id and a.tenant_id = $tenantId and a.deleted_at is null
                 left join lateral (
                   select amount_minor, currency
                   from asset_valuation_snapshots s
                   where s.asset_id = a.id and s.tenant_id = $tenantId and s.kind = 'market'
                   order by s.valued_at desc, s.created_at desc
                   limit 1
                 ) mv on true
                 where m.tenant_id = $tenantId
                   and coalesce(mv.amount_minor, a.acquisition_cost_minor) is not null
                   and""" ++ Fragments.in(fr"m.collection_id", nel)
          else
            fr"""select m.collection_id,
                        a.acquisition_cost_minor as amt,
                        upper(trim(coalesce(a.acquisition_currency, 'GBP'))) as ccy
                 from collection_members m
                 join assets a on a.id = m.asset_id and a.tenant_id = $tenantId and a.deleted_at is null
                 where m.tenant_id = $tenantId
                   and a.acquisition_cost_minor is not null
                   and""" ++ Fragments.in(fr"m.collection_id", nel)
        q.query[(UUID, Long, String)]
          .to[List]
          .map(_.groupMap(_._1) { case (_, amt, ccy) => (amt, ccy) })
    }

  /** The collections a given asset belongs to within `tenantId`. */
  def forAsset(assetId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[(UUID, String)]] =
    sql"""select c.id, c.name from collection_members m join collections c on c.id = m.collection_id
          where m.asset_id = $assetId and m.tenant_id = $tenantId
            and c.tenant_id = $tenantId and c.deleted_at is null
          order by c.name"""
      .query[(UUID, String)]
      .to[List]

  def exists(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from collections where id = $id and tenant_id = $tenantId and deleted_at is null)"
      .query[Boolean]
      .unique

  def create(
      ownerId: UUID,
      name: String,
      description: Option[String],
      tenantId: UUID = Tenant.DefaultId,
      displayCurrency: Option[String] = None
  ): ConnectionIO[UUID] = {
    val normCcy = displayCurrency.map(_.trim.toUpperCase).filter(_.nonEmpty)
    sql"""insert into collections (tenant_id, owner_id, name, description, display_currency)
          values ($tenantId, $ownerId, $name, $description, $normCcy) returning id"""
      .query[UUID]
      .unique
  }

  def update(
      id: UUID,
      name: String,
      description: Option[String],
      displayCurrency: Option[String],
      tenantId: UUID
  ): ConnectionIO[Int] = {
    val normCcy = displayCurrency.map(_.trim.toUpperCase).filter(c => c.nonEmpty && c != "NATIVE")
    sql"""update collections
          set name = $name,
              description = $description,
              display_currency = $normCcy
          where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run
  }

  def addMember(collectionId: UUID, assetId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""insert into collection_members (tenant_id, collection_id, asset_id)
          values ($tenantId, $collectionId, $assetId) on conflict do nothing""".update.run

  def removeMember(collectionId: UUID, assetId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""delete from collection_members
          where collection_id = $collectionId and asset_id = $assetId and tenant_id = $tenantId""".update.run
}
