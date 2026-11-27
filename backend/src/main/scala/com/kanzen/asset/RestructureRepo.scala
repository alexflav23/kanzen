package com.kanzen.asset

import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json
import io.circe.syntax._

import java.time.LocalDate
import java.util.UUID

/** F24 / #30 — exact integer minor-unit cost allocation for split & proportional reallocation (`sum(after) == total`).
  */
object RestructureService {
  def splitCost(totalMinor: Long, n: Int): List[Long] = {
    require(n > 0, "n must be > 0")
    val base = totalMinor / n
    val rem = (totalMinor % n).toInt
    (0 until n).map(i => base + (if (i < rem) 1L else 0L)).toList
  }

  /** Allocate `totalMinor` proportionally across `weights` using exact BigInt largest-remainder arithmetic so
    * `result.sum == totalMinor` always holds without floating-point rounding.
    */
  def allocateProportional(totalMinor: Long, weights: List[Long]): List[Long] = {
    require(weights.nonEmpty, "weights must be non-empty")
    require(weights.forall(_ >= 0L), "weights must be >= 0")
    val weightSum = weights.map(BigInt(_)).sum
    require(weightSum > 0, "sum of weights must be > 0")
    val total = BigInt(totalMinor)
    val basesWithRem = weights.zipWithIndex.map { case (w, idx) =>
      val numer = total * BigInt(w)
      val q = (numer / weightSum).toLong
      val r = numer % weightSum
      (idx, q, r)
    }
    val remainderCount = (totalMinor - basesWithRem.map(_._2).sum).toInt
    val bonusIndices = basesWithRem
      .sortBy { case (idx, _, r) => (-r, idx) }
      .take(math.max(0, remainderCount))
      .map(_._1)
      .toSet
    basesWithRem
      .sortBy(_._1)
      .map { case (idx, q, _) => q + (if (bonusIndices.contains(idx)) 1L else 0L) }
  }
}

final case class AssetRestructureSnapshot(
    id: UUID,
    title: String,
    trackingMode: String,
    quantity: Int,
    categoryId: Option[UUID],
    vertical: Option[String],
    parentAssetId: Option[UUID],
    costMinor: Option[Long],
    currency: Option[String],
    restructuredFrom: Option[Json],
    supersededAt: Option[String]
)

final case class RestructureOpRecord(
    id: UUID,
    kind: String,
    inputs: Json,
    outputs: Json,
    costBasisBefore: Option[Json],
    costBasisAfter: Option[Json],
    reversible: Boolean,
    reversedBy: Option[UUID],
    performedAt: String
)

/** F24 / #30 — auditable, non-destructive restructure operations (`merge`, `split`, `regroup`, `convert`, `reallocate`,
  * and `reverse`), strictly scoped to `tenantId`.
  */
object RestructureRepo {
  def record(
      kind: String,
      inputs: Json,
      outputs: Json,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"insert into restructure_operations (tenant_id, kind, inputs, outputs) values ($tenantId, $kind, $inputs, $outputs) returning id"
      .query[UUID]
      .unique

  /** Record with the explicit cost-basis before/after (explainability + reversal). */
  def recordFull(
      kind: String,
      inputs: Json,
      outputs: Json,
      before: Json,
      after: Json,
      tenantId: UUID = Tenant.DefaultId,
      performedBy: Option[UUID] = None
  ): ConnectionIO[UUID] =
    sql"""insert into restructure_operations
            (tenant_id, kind, inputs, outputs, cost_basis_before, cost_basis_after, performed_by)
          values ($tenantId, $kind, $inputs, $outputs, $before, $after, $performedBy)
          returning id""".query[UUID].unique

  def get(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[(String, Json, Json)]] =
    sql"select kind, inputs, outputs from restructure_operations where id = $id and tenant_id = $tenantId"
      .query[(String, Json, Json)]
      .option

  def getFull(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[RestructureOpRecord]] =
    sql"""select id, kind, inputs, outputs, cost_basis_before, cost_basis_after, reversible, reversed_by, performed_at::text
          from restructure_operations
          where id = $id and tenant_id = $tenantId"""
      .query[RestructureOpRecord]
      .option

  def listOperations(tenantId: UUID, limit: Int = 30): ConnectionIO[List[RestructureOpRecord]] =
    sql"""select id, kind, inputs, outputs, cost_basis_before, cost_basis_after, reversible, reversed_by, performed_at::text
          from restructure_operations
          where tenant_id = $tenantId
          order by performed_at desc
          limit $limit"""
      .query[RestructureOpRecord]
      .to[List]

  def costBasisBefore(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[Json]] =
    sql"select cost_basis_before from restructure_operations where id = $id and tenant_id = $tenantId"
      .query[Option[Json]]
      .option
      .map(_.flatten)

  def markReversed(opId: UUID, byOpId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update restructure_operations set reversed_by = $byOpId where id = $opId and tenant_id = $tenantId".update.run

  // ---- asset lineage / cost basis (non-destructive) ---------------------------------------
  def assetSnapshot(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[AssetRestructureSnapshot]] =
    sql"""select id, title, tracking_mode, quantity, category_id, vertical, parent_asset_id,
                 acquisition_cost_minor, acquisition_currency, restructured_from, superseded_at::text
          from assets
          where id = $id and tenant_id = $tenantId and deleted_at is null"""
      .query[AssetRestructureSnapshot]
      .option

  def assetCost(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[Long]] =
    sql"select acquisition_cost_minor from assets where id = $id and tenant_id = $tenantId"
      .query[Option[Long]]
      .option
      .map(_.flatten)

  def setCost(id: UUID, costMinor: Option[Long], tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update assets set acquisition_cost_minor = $costMinor, updated_at = now() where id = $id and tenant_id = $tenantId".update.run

  def setCostAndCurrency(
      id: UUID,
      costMinor: Option[Long],
      currency: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""update assets
          set acquisition_cost_minor = $costMinor,
              acquisition_currency = $currency,
              updated_at = now()
          where id = $id and tenant_id = $tenantId""".update.run

  def setRestructuredFrom(id: UUID, lineage: Json, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update assets set restructured_from = $lineage, updated_at = now() where id = $id and tenant_id = $tenantId".update.run

  def setRestructuredFromOpt(id: UUID, lineage: Option[Json], tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update assets set restructured_from = $lineage, updated_at = now() where id = $id and tenant_id = $tenantId".update.run

  def appendLineage(id: UUID, entry: Json, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    assetSnapshot(id, tenantId).flatMap {
      case None => 0.pure[ConnectionIO]
      case Some(snap) =>
        val existingArr = snap.restructuredFrom match {
          case Some(j) if j.isArray => j.asArray.getOrElse(Vector.empty)
          case Some(j) if !j.isNull => Vector(j)
          case _ => Vector.empty
        }
        setRestructuredFrom(id, Json.fromValues(existingArr :+ entry), tenantId)
    }

  def setParentAsset(id: UUID, parentId: Option[UUID], tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""update assets set parent_asset_id = $parentId, updated_at = now()
          where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run

  def groupIdsForAsset(assetId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[UUID]] =
    sql"""select group_id from asset_group_members
          where asset_id = $assetId and tenant_id = $tenantId
          order by group_id"""
      .query[UUID]
      .to[List]

  def setGroupsForAsset(assetId: UUID, groupIds: List[UUID], tenantId: UUID = Tenant.DefaultId): ConnectionIO[Unit] =
    for {
      _ <- sql"delete from asset_group_members where asset_id = $assetId and tenant_id = $tenantId".update.run
      _ <- groupIds.distinct.traverse_ { gid =>
        sql"""insert into asset_group_members (tenant_id, group_id, asset_id)
              values ($tenantId, $gid, $assetId) on conflict do nothing""".update.run
      }
    } yield ()

  def updateConversion(
      id: UUID,
      trackingMode: String,
      quantity: Int,
      categoryId: Option[UUID],
      vertical: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""update assets
          set tracking_mode = $trackingMode,
              quantity = $quantity,
              category_id = $categoryId,
              vertical = $vertical,
              updated_at = now()
          where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run

  /** Mark an original as superseded by another asset — kept + linked, never deleted (AC5). */
  def supersede(id: UUID, by: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update assets set superseded_at = now(), superseded_by = $by where id = $id and tenant_id = $tenantId".update.run

  /** Supersede with no single survivor (e.g. a split parent). */
  def supersedeNoSurvivor(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update assets set superseded_at = now() where id = $id and tenant_id = $tenantId".update.run

  def unsupersede(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update assets set superseded_at = null, superseded_by = null where id = $id and tenant_id = $tenantId".update.run

  /** (owner_id, category_id, title, acquisition_cost_minor) — for legacy children + previews. */
  def assetBasics(
      id: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Option[(Option[UUID], Option[UUID], String, Option[Long])]] =
    sql"""select owner_id, category_id, title, acquisition_cost_minor from assets
          where id = $id and tenant_id = $tenantId and deleted_at is null"""
      .query[(Option[UUID], Option[UUID], String, Option[Long])]
      .option

  def isSuperseded(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select superseded_at is not null from assets where id = $id and tenant_id = $tenantId"
      .query[Boolean]
      .option
      .map(_.getOrElse(false))

  /** True if setting `assetId.parent_asset_id = candidateParentId` would create a hierarchy cycle. */
  def wouldCreateParentCycle(
      assetIds: Set[UUID],
      candidateParentId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Boolean] =
    if (assetIds.contains(candidateParentId)) true.pure[ConnectionIO]
    else
      sql"""with recursive anc as (
              select id, parent_asset_id from assets
              where id = $candidateParentId and tenant_id = $tenantId and deleted_at is null
              union all
              select a.id, a.parent_asset_id from assets a join anc on a.id = anc.parent_asset_id
              where a.tenant_id = $tenantId and a.deleted_at is null
            )
            select id from anc""".query[UUID].to[List].map(_.exists(assetIds.contains))

  /** A legacy/child asset: relaxed fields (approximate cost/date, optional category, note). */
  def createBare(
      ownerId: UUID,
      title: String,
      categoryId: Option[UUID],
      parentId: Option[UUID],
      costMinor: Option[Long],
      currency: Option[String],
      acquisitionDate: Option[LocalDate],
      uncertaintyNote: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into assets (tenant_id, owner_id, title, category_id, parent_asset_id, acquisition_cost_minor,
            acquisition_currency, acquisition_date, uncertainty_note)
          values ($tenantId, $ownerId, $title, $categoryId, $parentId, $costMinor, $currency, $acquisitionDate, $uncertaintyNote)
          returning id""".query[UUID].unique

  val _unusedSyntax: Json = Json.Null.asJson
}
