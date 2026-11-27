package com.kanzen.brand

import cats.data.NonEmptyList
import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

/** A brand in the global catalogue (specs/03-brand-catalogue.md). Never exposes global or cross-tenant usage counts. */
final case class Brand(
    id: UUID,
    name: String,
    category: String,
    status: String,
    aliases: List[String] = Nil
)

/** A model entry under a brand in the global catalogue (Issue #22). */
final case class BrandModel(
    id: UUID,
    brandId: UUID,
    brandName: String,
    category: String,
    name: String,
    referenceCode: Option[String],
    status: String
)

object BrandRepo {
  def norm(s: String): String = s.trim.toLowerCase

  private def attachAliases(brands: List[(UUID, String, String, String)]): ConnectionIO[List[Brand]] =
    NonEmptyList.fromList(brands.map(_._1)) match {
      case None => List.empty[Brand].pure[ConnectionIO]
      case Some(ids) =>
        (fr"select brand_id, alias from brand_aliases where" ++ Fragments.in(fr"brand_id", ids) ++ fr"order by alias")
          .query[(UUID, String)]
          .to[List]
          .map { aliasRows =>
            val byBrand = aliasRows.groupMap(_._1)(_._2)
            brands.map { case (id, name, cat, st) =>
              Brand(id, name, cat, st, byBrand.getOrElse(id, Nil))
            }
          }
    }

  /** Ranked autocomplete suggestions for a category:
    *   - With query `q`: exact name/alias → prefix name/alias → trigram fuzzy match (for `q.length >= 4`), broken by
    *     this tenant's hot cache (`brand_usage` scoped strictly to `tenantId` + `ownerId`) → global popularity →
    *     verified → alphabetical.
    *   - Without `q`: tenant hot cache → global popularity → verified → alphabetical.
    *   - Never exposes `usage_count` or any other tenant's `brand_usage`.
    */
  def search(
      category: String,
      q: Option[String],
      ownerId: UUID,
      limit: Int,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[Brand]] = {
    val cleaned = q.map(norm).filter(_.nonEmpty)
    val baseRows: ConnectionIO[List[(UUID, String, String, String)]] = cleaned match {
      case None =>
        sql"""select b.id, b.name, b.category, b.status
              from brands b
              left join brand_usage u
                on u.brand_id = b.id and u.owner_id = $ownerId and u.tenant_id = $tenantId
              where b.deleted_at is null
                and b.merged_into_id is null
                and b.category = $category
              order by coalesce(u.count, 0) desc, b.usage_count desc, (b.status = 'verified') desc, b.name
              limit $limit"""
          .query[(UUID, String, String, String)]
          .to[List]
      case Some(s) =>
        val prefix = s + "%"
        val allowFuzzy = s.length >= 4
        sql"""select b.id, b.name, b.category, b.status
              from brands b
              left join brand_usage u
                on u.brand_id = b.id and u.owner_id = $ownerId and u.tenant_id = $tenantId
              where b.deleted_at is null
                and b.merged_into_id is null
                and b.category = $category
                and (
                  b.normalized like $prefix
                  or exists (
                    select 1 from brand_aliases ba
                    where ba.brand_id = b.id and ba.normalized_alias like $prefix
                  )
                  or (
                    $allowFuzzy and (
                      word_similarity($s, b.normalized) >= 0.55
                      or similarity($s, b.normalized) >= 0.45
                      or exists (
                        select 1 from brand_aliases ba
                        where ba.brand_id = b.id and similarity($s, ba.normalized_alias) >= 0.55
                      )
                    )
                  )
                )
              order by
                case
                  when b.normalized = $s then 0
                  when exists (select 1 from brand_aliases ba where ba.brand_id = b.id and ba.normalized_alias = $s) then 1
                  when b.normalized like $prefix then 2
                  when exists (select 1 from brand_aliases ba where ba.brand_id = b.id and ba.normalized_alias like $prefix) then 3
                  else 4
                end asc,
                coalesce(u.count, 0) desc,
                greatest(similarity($s, b.normalized), word_similarity($s, b.normalized)) desc,
                b.usage_count desc,
                (b.status = 'verified') desc,
                b.name asc
              limit $limit"""
          .query[(UUID, String, String, String)]
          .to[List]
    }
    baseRows.flatMap(attachAliases)
  }

  /** Resolve a canonical active brand by ID (following `merged_into_id` if merged). */
  def findActive(id: UUID): ConnectionIO[Option[Brand]] =
    sql"""with recursive chain as (
            select id, name, category, status, deleted_at, merged_into_id, 0 as depth
            from brands where id = $id
            union all
            select b.id, b.name, b.category, b.status, b.deleted_at, b.merged_into_id, c.depth + 1
            from brands b join chain c on b.id = c.merged_into_id
            where c.depth < 5
          )
          select id, name, category, status
          from chain
          where deleted_at is null and merged_into_id is null
          order by depth desc
          limit 1"""
      .query[(UUID, String, String, String)]
      .option
      .flatMap {
        case None => Option.empty[Brand].pure[ConnectionIO]
        case Some(row) => attachAliases(List(row)).map(_.headOption)
      }

  /** Resolve an existing canonical brand in `category` by normalized name, alias, or merged_into chain. */
  private def resolveExistingInCategory(category: String, normalized: String): ConnectionIO[Option[UUID]] =
    sql"""select coalesce(b.merged_into_id, b.id)
          from brands b
          where b.category = $category
            and (
              (b.normalized = $normalized and (b.deleted_at is null or b.merged_into_id is not null))
              or exists (
                select 1 from brand_aliases ba
                where ba.brand_id = b.id
                  and ba.normalized_alias = $normalized
                  and b.deleted_at is null
                  and b.merged_into_id is null
              )
            )
          order by (b.normalized = $normalized) desc, (b.status = 'verified') desc, b.usage_count desc
          limit 1"""
      .query[UUID]
      .option
      .flatMap {
        case None => Option.empty[UUID].pure[ConnectionIO]
        case Some(cid) => findActive(cid).map(_.map(_.id))
      }

  /** Find-or-create the brand (resolving aliases & merged duplicates to the canonical brand) AND record a tenant-scoped
    * use in `brand_usage`.
    */
  def findOrCreateAndUse(
      category: String,
      name: String,
      ownerId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Brand] = {
    val n = norm(name)
    for {
      existingId <- resolveExistingInCategory(category, n)
      brandId <- existingId match {
        case Some(id) => id.pure[ConnectionIO]
        case None =>
          sql"""insert into brands (name, normalized, category, status, created_by, usage_count)
                values ($name, $n, $category, 'community', $ownerId, 0)
                on conflict (category, normalized)
                do update set deleted_at = null
                where brands.merged_into_id is null
                returning id"""
            .query[UUID]
            .option
            .flatMap {
              case Some(id) => id.pure[ConnectionIO]
              case None =>
                sql"""select coalesce(merged_into_id, id) from brands
                      where category = $category and normalized = $n"""
                  .query[UUID]
                  .unique
            }
      }
      _ <- sql"update brands set usage_count = usage_count + 1 where id = $brandId".update.run
      _ <- sql"""insert into brand_usage (tenant_id, brand_id, owner_id, count, last_used_at)
                 values ($tenantId, $brandId, $ownerId, 1, now())
                 on conflict (tenant_id, brand_id, owner_id)
                 do update set count = brand_usage.count + 1, last_used_at = now()""".update.run
      bOpt <- findActive(brandId)
      b <- bOpt.fold(
        sql"select id, name, category, status from brands where id = $brandId"
          .query[(UUID, String, String, String)]
          .unique
          .flatMap(r => attachAliases(List(r)).map(_.head))
      )(_.pure[ConnectionIO])
    } yield b
  }

  /** Autocomplete models for a specific brand ID (following `merged_into_id` if merged). */
  def searchModelsByBrandId(
      brandId: UUID,
      q: Option[String],
      limit: Int
  ): ConnectionIO[Option[List[BrandModel]]] =
    findActive(brandId).flatMap {
      case None => Option.empty[List[BrandModel]].pure[ConnectionIO]
      case Some(b) =>
        val cleaned = q.map(norm).filter(_.nonEmpty)
        val rows = cleaned match {
          case None =>
            sql"""select m.id, b.id, b.name, b.category, m.name, m.reference_code, m.status
                  from brand_models m
                  join brands b on b.id = m.brand_id
                  where m.brand_id = ${b.id} and m.deleted_at is null
                  order by m.usage_count desc, (m.status = 'verified') desc, m.name asc
                  limit $limit"""
              .query[BrandModel]
              .to[List]
          case Some(s) =>
            val prefix = s + "%"
            val sub = "%" + s + "%"
            val allowFuzzy = s.length >= 3
            sql"""select m.id, b.id, b.name, b.category, m.name, m.reference_code, m.status
                  from brand_models m
                  join brands b on b.id = m.brand_id
                  where m.brand_id = ${b.id}
                    and m.deleted_at is null
                    and (
                      m.normalized like $sub
                      or lower(coalesce(m.reference_code, '')) like $prefix
                      or ($allowFuzzy and word_similarity($s, m.normalized) >= 0.5)
                    )
                  order by
                    case
                      when m.normalized = $s or lower(coalesce(m.reference_code, '')) = $s then 0
                      when m.normalized like $prefix or lower(coalesce(m.reference_code, '')) like $prefix then 1
                      when m.normalized like $sub then 2
                      else 3
                    end asc,
                    m.usage_count desc,
                    (m.status = 'verified') desc,
                    m.name asc
                  limit $limit"""
              .query[BrandModel]
              .to[List]
        }
        rows.map(Some(_))
    }

  /** Autocomplete models across brands resolved by brand name/alias + optional category + query `q`. */
  def searchModels(
      brandQuery: Option[String],
      category: Option[String],
      q: Option[String],
      limit: Int
  ): ConnectionIO[List[BrandModel]] = {
    val bNorm = brandQuery.map(norm).filter(_.nonEmpty)
    val qNorm = q.map(norm).filter(_.nonEmpty)
    val catFrag = category.filter(_.nonEmpty).fold(Fragment.empty)(c => fr"and b.category = $c")
    val brandFrag = bNorm.fold(Fragment.empty) { bs =>
      val bp = bs + "%"
      val allowFuzzy = bs.length >= 4
      fr"""and (
            b.normalized = $bs
            or b.normalized like $bp
            or exists (
              select 1 from brand_aliases ba
              where ba.brand_id = b.id and (ba.normalized_alias = $bs or ba.normalized_alias like $bp)
            )
            or ($allowFuzzy and similarity($bs, b.normalized) >= 0.5)
          )"""
    }
    val modelFrag = qNorm.fold(Fragment.empty) { ms =>
      val mp = ms + "%"
      val msub = "%" + ms + "%"
      val allowFuzzy = ms.length >= 3
      fr"""and (
            m.normalized like $msub
            or lower(coalesce(m.reference_code, '')) like $mp
            or ($allowFuzzy and word_similarity($ms, m.normalized) >= 0.5)
          )"""
    }
    (fr"""select m.id, b.id, b.name, b.category, m.name, m.reference_code, m.status
          from brand_models m
          join brands b on b.id = m.brand_id
          where m.deleted_at is null
            and b.deleted_at is null
            and b.merged_into_id is null """ ++ catFrag ++ brandFrag ++ modelFrag ++
      fr"""order by m.usage_count desc, (m.status = 'verified') desc, b.usage_count desc, m.name asc
           limit $limit""")
      .query[BrandModel]
      .to[List]
  }

  /** Contribute or record a model under an active brand. */
  def addModel(
      brandId: UUID,
      name: String,
      referenceCode: Option[String],
      actorId: UUID
  ): ConnectionIO[Option[BrandModel]] =
    findActive(brandId).flatMap {
      case None => Option.empty[BrandModel].pure[ConnectionIO]
      case Some(b) =>
        val n = norm(name)
        val refClean = referenceCode.map(_.trim).filter(_.nonEmpty)
        for {
          _ <-
            sql"""insert into brand_models (brand_id, name, normalized, reference_code, status, usage_count, created_by)
                     values (${b.id}, ${name.trim}, $n, $refClean, 'community', 1, $actorId)
                     on conflict (brand_id, normalized)
                     do update set
                       deleted_at = null,
                       usage_count = brand_models.usage_count + 1,
                       reference_code = coalesce(brand_models.reference_code, excluded.reference_code)""".update.run
          m <- sql"""select m.id, ${b.id}, ${b.name}, ${b.category}, m.name, m.reference_code, m.status
                     from brand_models m
                     where m.brand_id = ${b.id} and m.normalized = $n"""
            .query[BrandModel]
            .unique
        } yield Some(m)
    }

  /** Add an alias to an active brand (idempotent on `(brand_id, normalized_alias)`). */
  def addAlias(brandId: UUID, alias: String, actorId: UUID): ConnectionIO[Option[Brand]] =
    findActive(brandId).flatMap {
      case None => Option.empty[Brand].pure[ConnectionIO]
      case Some(b) =>
        val na = norm(alias)
        for {
          _ <- sql"""insert into brand_aliases (brand_id, alias, normalized_alias, created_by)
                     values (${b.id}, ${alias.trim}, $na, $actorId)
                     on conflict (brand_id, normalized_alias) do nothing""".update.run
          updated <- findActive(b.id)
        } yield updated
    }

  /** Promote a community brand to `verified` (Principal moderation). */
  def verify(brandId: UUID, actorId: UUID): ConnectionIO[Option[Brand]] =
    sql"""update brands
          set status = 'verified', verified_by = $actorId, verified_at = now()
          where id = $brandId and deleted_at is null and merged_into_id is null
          returning id"""
      .query[UUID]
      .option
      .flatMap {
        case None => Option.empty[Brand].pure[ConnectionIO]
        case Some(id) => findActive(id)
      }

  /** Safely merge duplicate brand `sourceId` into canonical `targetId`:
    *   - Sums `brand_usage` strictly within each `(tenant_id, owner_id)` partition (zero cross-tenant leakage).
    *   - Registers `source`'s name + existing aliases on `target` (`on conflict do nothing`).
    *   - Moves `brand_models` and re-points `products.brand_id`.
    *   - Soft-deletes `source` and records `merged_into_id = targetId`.
    */
  def merge(sourceId: UUID, targetId: UUID, actorId: UUID): ConnectionIO[Option[Brand]] =
    for {
      srcOpt <- sql"""select id, name, normalized from brands
                      where id = $sourceId and deleted_at is null and merged_into_id is null"""
        .query[(UUID, String, String)]
        .option
      tgtOpt <- findActive(targetId)
      res <- (srcOpt, tgtOpt) match {
        case (Some((sid, sName, sNorm)), Some(tgt)) if sid != tgt.id =>
          val tid = tgt.id
          for {
            // 1. Partition-safe merge of tenant hot-cache rows: each (tenant_id, owner_id) stays strictly isolated
            _ <- sql"""insert into brand_usage (tenant_id, brand_id, owner_id, count, last_used_at)
                       select tenant_id, $tid, owner_id, count, last_used_at
                       from brand_usage
                       where brand_id = $sid
                       on conflict (tenant_id, brand_id, owner_id)
                       do update set
                         count = brand_usage.count + excluded.count,
                         last_used_at = greatest(brand_usage.last_used_at, excluded.last_used_at)""".update.run
            _ <- sql"delete from brand_usage where brand_id = $sid".update.run
            // 2. Preserve source name and aliases on target for seamless autocomplete resolution
            _ <- sql"""insert into brand_aliases (brand_id, alias, normalized_alias, created_by)
                       select $tid, $sName, $sNorm, $actorId
                       where lower(trim(${tgt.name})) <> $sNorm
                       on conflict (brand_id, normalized_alias) do nothing""".update.run
            _ <- sql"""insert into brand_aliases (brand_id, alias, normalized_alias, created_by)
                       select $tid, alias, normalized_alias, coalesce(created_by, $actorId)
                       from brand_aliases
                       where brand_id = $sid and lower(trim(${tgt.name})) <> normalized_alias
                       on conflict (brand_id, normalized_alias) do nothing""".update.run
            _ <- sql"delete from brand_aliases where brand_id = $sid".update.run
            // 3. Migrate models to target without losing popularity
            _ <-
              sql"""insert into brand_models (brand_id, name, normalized, reference_code, status, usage_count, created_by)
                       select $tid, name, normalized, reference_code, status, usage_count, created_by
                       from brand_models
                       where brand_id = $sid and deleted_at is null
                       on conflict (brand_id, normalized)
                       do update set
                         usage_count = brand_models.usage_count + excluded.usage_count,
                         reference_code = coalesce(brand_models.reference_code, excluded.reference_code),
                         status = case
                           when brand_models.status = 'verified' or excluded.status = 'verified' then 'verified'
                           else 'community'
                         end""".update.run
            _ <- sql"update brand_models set deleted_at = now() where brand_id = $sid and deleted_at is null".update.run
            // 4. Re-point product references and transitive merges, transfer global ranking weight, and retire source
            _ <- sql"update products set brand_id = $tid where brand_id = $sid".update.run
            _ <- sql"update brands set merged_into_id = $tid where merged_into_id = $sid".update.run
            _ <- sql"""update brands
                       set usage_count = usage_count + coalesce((select usage_count from brands where id = $sid), 0)
                       where id = $tid""".update.run
            _ <- sql"update brands set deleted_at = now(), merged_into_id = $tid where id = $sid".update.run
            merged <- findActive(tid)
          } yield merged
        case _ => Option.empty[Brand].pure[ConnectionIO]
      }
    } yield res
}
