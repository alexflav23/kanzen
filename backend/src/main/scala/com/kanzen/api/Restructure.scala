package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.asset.{AssetRepo, GroupRepo, RestructureOpRecord, RestructureRepo, RestructureService}
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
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

import java.time.LocalDate
import java.util.UUID

/** F24 / #30 — legacy onboarding + non-destructive, auditable, reversible restructure (`merge`, `split`, `regroup`,
  * `convert`, `reallocate`, and `reverse`), strictly scoped to `p.tenantId`.
  */
object Restructure {
  private type Out[A] = Either[(StatusCode, ApiError), A]
  private val TRACKING_MODES = Set("unique", "grouped_quantity", "structured_set")

  final case class LegacyCreateReq(
      title: String,
      categoryId: Option[UUID],
      costMinor: Option[Long],
      currency: Option[String],
      acquisitionDate: Option[LocalDate],
      uncertaintyNote: Option[String]
  )
  final case class Created(id: UUID)

  final case class MergeReq(survivorId: UUID, mergedId: UUID)
  final case class MergeResult(opId: UUID, survivorId: UUID, mergedId: UUID, combinedCostMinor: Long)

  final case class SplitReq(assetId: UUID, intoCount: Int)
  final case class SplitResult(opId: UUID, parentId: UUID, childIds: List[UUID], allocatedMinor: List[Long])

  final case class RegroupReq(
      assetIds: List[UUID],
      targetGroupId: Option[UUID] = None,
      removeFromGroupId: Option[UUID] = None,
      parentAssetId: Option[UUID] = None,
      clearParent: Option[Boolean] = None,
      confirmed: Option[Boolean] = None,
      note: Option[String] = None
  )
  final case class RegroupResult(
      opId: UUID,
      assetIds: List[UUID],
      targetGroupId: Option[UUID],
      parentAssetId: Option[UUID]
  )

  final case class ConvertReq(
      assetId: UUID,
      targetTrackingMode: Option[String] = None,
      targetQuantity: Option[Int] = None,
      targetCategoryId: Option[UUID] = None,
      targetVertical: Option[String] = None,
      confirmed: Option[Boolean] = None,
      note: Option[String] = None
  )
  final case class ConvertResult(
      opId: UUID,
      assetId: UUID,
      trackingMode: String,
      quantity: Int,
      categoryId: Option[UUID],
      vertical: Option[String],
      preservedCostMinor: Option[Long],
      preservedCurrency: Option[String]
  )

  final case class AssetAllocationIn(
      assetId: UUID,
      costMinor: Option[Long] = None,
      weight: Option[Long] = None
  )
  final case class ReallocateReq(
      allocations: List[AssetAllocationIn],
      mode: Option[String] = None,
      confirmed: Option[Boolean] = None,
      note: Option[String] = None
  )
  final case class AssetAllocationOut(assetId: UUID, beforeMinor: Long, afterMinor: Long, currency: Option[String])
  final case class ReallocateResult(
      opId: UUID,
      totalMinor: Long,
      currency: Option[String],
      allocations: List[AssetAllocationOut]
  )

  final case class ReverseResult(opId: UUID, reverseOpId: UUID, kind: String)
  final case class RestructureOpView(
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

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to assets"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "No such asset."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private def conflict(m: String): (StatusCode, ApiError) = (StatusCode.Conflict, ApiError(409, "conflict", m))

  private def canWrite(p: Principal): ConnectionIO[Boolean] =
    Authz.forUser(p.userId, p.role, p.tenantId).map(_.can(Actions.byKey("asset:restructure")))

  private def toOpView(r: RestructureOpRecord): RestructureOpView =
    RestructureOpView(
      r.id,
      r.kind,
      r.inputs,
      r.outputs,
      r.costBasisBefore,
      r.costBasisAfter,
      r.reversible,
      r.reversedBy,
      r.performedAt
    )

  def listOperations(xa: Transactor[IO], p: Principal): IO[Out[List[RestructureOpView]]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        if (!a.can(Actions.byKey("asset:view"))) (Left(forbidden): Out[List[RestructureOpView]]).pure[ConnectionIO]
        else
          RestructureRepo.listOperations(p.tenantId).map(ops => Right(ops.map(toOpView)): Out[List[RestructureOpView]])
      }
      .transact(xa)

  def legacyCreate(xa: Transactor[IO], p: Principal, r: LegacyCreateReq): IO[Out[Created]] =
    if (r.title.trim.isEmpty) IO.pure(Left(badReq("title required")))
    else
      canWrite(p)
        .flatMap {
          case false =>
            MutationBoundary.deny[ApiError, Created](
              p,
              "asset.legacy_create",
              "asset",
              detail = Json.obj("title" -> r.title.asJson),
              err = forbidden
            )
          case true =>
            r.categoryId.fold(true.pure[ConnectionIO])(cid => AssetRepo.categoryExists(cid, p.tenantId)).flatMap {
              case false => (Left(notFound): Out[Created]).pure[ConnectionIO]
              case true =>
                MutationBoundary
                  .auditedResult(p, "asset.legacy_create", "asset")(
                    RestructureRepo
                      .createBare(
                        p.userId,
                        r.title,
                        r.categoryId,
                        None,
                        r.costMinor,
                        r.currency,
                        r.acquisitionDate,
                        r.uncertaintyNote,
                        p.tenantId
                      )
                      .map(Created)
                  )(
                    targetIdOf = c => Some(c.id),
                    detailOf = _ => Json.obj("title" -> r.title.asJson, "costMinor" -> r.costMinor.asJson)
                  )
                  .map(Right(_): Out[Created])
            }
        }
        .transact(xa)

  def merge(xa: Transactor[IO], p: Principal, r: MergeReq): IO[Out[MergeResult]] = {
    if (r.survivorId == r.mergedId) IO.pure(Left(badReq("cannot merge an asset into itself")))
    else {
      val tx = for {
        w <- canWrite(p)
        sv <- RestructureRepo.assetCost(r.survivorId, p.tenantId).map(_.getOrElse(0L))
        mc <- RestructureRepo.assetCost(r.mergedId, p.tenantId).map(_.getOrElse(0L))
        sExists <- AssetRepo.exists(r.survivorId, p.tenantId)
        mExists <- AssetRepo.exists(r.mergedId, p.tenantId)
        already <- RestructureRepo.isSuperseded(r.mergedId, p.tenantId)
        res <-
          if (!w)
            MutationBoundary.deny[ApiError, MergeResult](
              p,
              "asset.merge",
              "restructure_operation",
              Some(r.survivorId),
              Json.obj("survivorId" -> r.survivorId.asJson, "mergedId" -> r.mergedId.asJson),
              forbidden
            )
          else if (!sExists || !mExists) (Left(notFound): Out[MergeResult]).pure[ConnectionIO]
          else if (already) (Left(conflict("merged asset is already superseded")): Out[MergeResult]).pure[ConnectionIO]
          else {
            val combined = sv + mc
            val before = Json.obj(
              "survivor" -> Json.obj("id" -> r.survivorId.asJson, "costMinor" -> sv.asJson),
              "merged" -> Json.obj("id" -> r.mergedId.asJson, "costMinor" -> mc.asJson)
            )
            val after = Json.obj("survivor" -> Json.obj("id" -> r.survivorId.asJson, "costMinor" -> combined.asJson))
            MutationBoundary
              .auditedResult(p, "asset.merge", "restructure_operation")(
                for {
                  _ <- RestructureRepo.setCost(r.survivorId, Some(combined), p.tenantId)
                  _ <- RestructureRepo.setRestructuredFrom(
                    r.survivorId,
                    List(r.survivorId, r.mergedId).asJson,
                    p.tenantId
                  )
                  _ <- RestructureRepo.supersede(r.mergedId, r.survivorId, p.tenantId)
                  op <- RestructureRepo.recordFull("merge", before, after, before, after, p.tenantId, Some(p.userId))
                } yield MergeResult(op, r.survivorId, r.mergedId, combined)
              )(
                targetIdOf = mr => Some(mr.opId),
                detailOf = mr =>
                  Json.obj(
                    "survivorId" -> mr.survivorId.asJson,
                    "mergedId" -> mr.mergedId.asJson,
                    "combinedCostMinor" -> mr.combinedCostMinor.asJson
                  )
              )
              .map(Right(_): Out[MergeResult])
          }
      } yield res
      tx.transact(xa)
    }
  }

  def split(xa: Transactor[IO], p: Principal, r: SplitReq): IO[Out[SplitResult]] = {
    if (r.intoCount < 2) IO.pure(Left(badReq("intoCount must be >= 2")))
    else {
      val tx = for {
        w <- canWrite(p)
        snapOpt <- RestructureRepo.assetSnapshot(r.assetId, p.tenantId)
        res <-
          if (!w)
            MutationBoundary.deny[ApiError, SplitResult](
              p,
              "asset.split",
              "restructure_operation",
              Some(r.assetId),
              Json.obj("intoCount" -> r.intoCount.asJson),
              forbidden
            )
          else
            snapOpt match {
              case None => (Left(notFound): Out[SplitResult]).pure[ConnectionIO]
              case Some(snap) if snap.supersededAt.isDefined =>
                (Left(conflict("asset is already superseded")): Out[SplitResult]).pure[ConnectionIO]
              case Some(snap) =>
                RestructureRepo.assetBasics(r.assetId, p.tenantId).flatMap { basicsOpt =>
                  val owner = basicsOpt.flatMap(_._1).getOrElse(p.userId)
                  val total = snap.costMinor.getOrElse(0L)
                  val allocs = RestructureService.splitCost(total, r.intoCount)
                  MutationBoundary
                    .auditedResult(p, "asset.split", "restructure_operation")(
                      for {
                        children <- allocs.zipWithIndex.traverse { case (alloc, i) =>
                          RestructureRepo
                            .createBare(
                              owner,
                              s"${snap.title} (${i + 1}/${r.intoCount})",
                              snap.categoryId,
                              Some(r.assetId),
                              Some(alloc),
                              snap.currency,
                              None,
                              None,
                              p.tenantId
                            )
                            .flatTap(cid =>
                              RestructureRepo.setRestructuredFrom(cid, List(r.assetId).asJson, p.tenantId)
                            )
                        }
                        _ <- RestructureRepo.supersedeNoSurvivor(r.assetId, p.tenantId)
                        before = Json.obj(
                          "parent" -> Json.obj(
                            "id" -> r.assetId.asJson,
                            "costMinor" -> total.asJson,
                            "currency" -> snap.currency.asJson
                          )
                        )
                        after = Json.obj(
                          "children" -> children
                            .zip(allocs)
                            .map { case (id, a) =>
                              Json.obj(
                                "id" -> id.asJson,
                                "costMinor" -> a.asJson,
                                "currency" -> snap.currency.asJson
                              )
                            }
                            .asJson
                        )
                        op <- RestructureRepo
                          .recordFull("split", before, after, before, after, p.tenantId, Some(p.userId))
                      } yield SplitResult(op, r.assetId, children, allocs)
                    )(
                      targetIdOf = sr => Some(sr.opId),
                      detailOf = sr => Json.obj("parentId" -> sr.parentId.asJson, "childIds" -> sr.childIds.asJson)
                    )
                    .map(Right(_): Out[SplitResult])
                }
            }
      } yield res
      tx.transact(xa)
    }
  }

  /** Issue #30 — Regroup assets into/between `asset_groups` and/or parent/child hierarchy (`parent_asset_id`) while
    * preserving cost provenance and full reversibility.
    */
  def regroup(xa: Transactor[IO], p: Principal, r: RegroupReq): IO[Out[RegroupResult]] = {
    val distinctIds = r.assetIds.distinct
    if (distinctIds.isEmpty) IO.pure(Left(badReq("assetIds must be non-empty")))
    else if (r.confirmed.contains(false))
      IO.pure(Left(badReq("Explicit confirmation (confirmed=true) is required for restructure operations")))
    else if (
      r.targetGroupId.isEmpty && r.removeFromGroupId.isEmpty && r.parentAssetId.isEmpty && !r.clearParent.contains(true)
    )
      IO.pure(Left(badReq("Specify targetGroupId, removeFromGroupId, parentAssetId, or clearParent")))
    else {
      val tx = for {
        w <- canWrite(p)
        snaps <- distinctIds.traverse(id => RestructureRepo.assetSnapshot(id, p.tenantId))
        tgtGroupOk <- r.targetGroupId.fold(true.pure[ConnectionIO])(gid => GroupRepo.exists(gid, p.tenantId))
        rmGroupOk <- r.removeFromGroupId.fold(true.pure[ConnectionIO])(gid => GroupRepo.exists(gid, p.tenantId))
        parentOk <- r.parentAssetId.fold(true.pure[ConnectionIO])(pid => AssetRepo.exists(pid, p.tenantId))
        cycle <- r.parentAssetId.fold(false.pure[ConnectionIO])(pid =>
          RestructureRepo.wouldCreateParentCycle(distinctIds.toSet, pid, p.tenantId)
        )
        res <-
          if (!w)
            MutationBoundary.deny[ApiError, RegroupResult](
              p,
              "asset.regroup",
              "restructure_operation",
              distinctIds.headOption,
              Json.obj("assetIds" -> distinctIds.asJson),
              forbidden
            )
          else if (snaps.exists(_.isEmpty) || !tgtGroupOk || !rmGroupOk || !parentOk)
            (Left(notFound): Out[RegroupResult]).pure[ConnectionIO]
          else if (snaps.flatten.exists(_.supersededAt.isDefined))
            (Left(conflict("cannot regroup a superseded asset")): Out[RegroupResult]).pure[ConnectionIO]
          else if (cycle)
            (Left(badReq("parentAssetId would create a parent-child hierarchy cycle")): Out[RegroupResult])
              .pure[ConnectionIO]
          else {
            val loaded = snaps.flatten
            MutationBoundary
              .auditedResult(p, "asset.regroup", "restructure_operation")(
                for {
                  prevGroups <- loaded.traverse(s => RestructureRepo.groupIdsForAsset(s.id, p.tenantId).map(s.id -> _))
                  prevGroupMap = prevGroups.toMap
                  _ <- loaded.traverse_ { s =>
                    val updateParent =
                      if (r.clearParent.contains(true)) RestructureRepo.setParentAsset(s.id, None, p.tenantId).void
                      else
                        r.parentAssetId.fold(doobie.free.connection.unit)(pid =>
                          RestructureRepo.setParentAsset(s.id, Some(pid), p.tenantId).void
                        )
                    val rmGrp = r.removeFromGroupId.fold(doobie.free.connection.unit)(gid =>
                      GroupRepo.removeMember(gid, s.id, p.tenantId).void
                    )
                    val addGrp = r.targetGroupId.fold(doobie.free.connection.unit)(gid =>
                      GroupRepo.addMember(gid, s.id, p.tenantId).void
                    )
                    val lineageEntry = Json.obj(
                      "op" -> "regroup".asJson,
                      "targetGroupId" -> r.targetGroupId.asJson,
                      "parentAssetId" -> r.parentAssetId.asJson,
                      "note" -> r.note.asJson
                    )
                    updateParent *> rmGrp *> addGrp *> RestructureRepo
                      .appendLineage(s.id, lineageEntry, p.tenantId)
                      .void
                  }
                  afterGroups <- loaded.traverse(s => RestructureRepo.groupIdsForAsset(s.id, p.tenantId).map(s.id -> _))
                  afterGroupMap = afterGroups.toMap
                  effectiveParent =
                    if (r.clearParent.contains(true)) None else r.parentAssetId
                  costSnap = Json.fromValues(
                    loaded.map(s =>
                      Json.obj(
                        "id" -> s.id.asJson,
                        "costMinor" -> s.costMinor.asJson,
                        "currency" -> s.currency.asJson
                      )
                    )
                  )
                  beforeJson = Json.obj(
                    "assets" -> Json.fromValues(
                      loaded.map(s =>
                        Json.obj(
                          "id" -> s.id.asJson,
                          "parentAssetId" -> s.parentAssetId.asJson,
                          "groupIds" -> prevGroupMap.getOrElse(s.id, Nil).asJson,
                          "restructuredFrom" -> s.restructuredFrom.getOrElse(Json.Null),
                          "costMinor" -> s.costMinor.asJson,
                          "currency" -> s.currency.asJson
                        )
                      )
                    ),
                    "costBasis" -> costSnap
                  )
                  afterJson = Json.obj(
                    "assets" -> Json.fromValues(
                      loaded.map { s =>
                        val nextPar =
                          if (r.clearParent.contains(true)) None
                          else r.parentAssetId.orElse(s.parentAssetId)
                        Json.obj(
                          "id" -> s.id.asJson,
                          "parentAssetId" -> nextPar.asJson,
                          "groupIds" -> afterGroupMap.getOrElse(s.id, Nil).asJson,
                          "costMinor" -> s.costMinor.asJson,
                          "currency" -> s.currency.asJson
                        )
                      }
                    ),
                    "note" -> r.note.asJson,
                    "costBasis" -> costSnap
                  )
                  opId <- RestructureRepo.recordFull(
                    "regroup",
                    beforeJson,
                    afterJson,
                    beforeJson,
                    afterJson,
                    p.tenantId,
                    Some(p.userId)
                  )
                } yield RegroupResult(opId, distinctIds, r.targetGroupId, effectiveParent)
              )(
                targetIdOf = rr => Some(rr.opId),
                detailOf = rr =>
                  Json.obj(
                    "assetIds" -> rr.assetIds.asJson,
                    "targetGroupId" -> rr.targetGroupId.asJson,
                    "parentAssetId" -> rr.parentAssetId.asJson
                  )
              )
              .map(Right(_): Out[RegroupResult])
          }
      } yield res
      tx.transact(xa)
    }
  }

  /** Issue #30 — Convert an asset between `unique` and `grouped_quantity` (or `structured_set` / category / vertical
    * reclassification) while strictly preserving acquisition cost & currency provenance.
    */
  def convert(xa: Transactor[IO], p: Principal, r: ConvertReq): IO[Out[ConvertResult]] =
    if (r.confirmed.contains(false))
      IO.pure(Left(badReq("Explicit confirmation (confirmed=true) is required for restructure operations")))
    else if (r.targetTrackingMode.exists(m => !TRACKING_MODES.contains(m)))
      IO.pure(Left(badReq(s"targetTrackingMode must be one of ${TRACKING_MODES.mkString(", ")}")))
    else if (r.targetQuantity.exists(_ < 1))
      IO.pure(Left(badReq("targetQuantity must be >= 1")))
    else if (r.targetTrackingMode.contains("unique") && r.targetQuantity.exists(_ != 1))
      IO.pure(Left(badReq("unique tracking mode requires quantity = 1")))
    else {
      val tx = for {
        w <- canWrite(p)
        snapOpt <- RestructureRepo.assetSnapshot(r.assetId, p.tenantId)
        catOk <- r.targetCategoryId.fold(true.pure[ConnectionIO])(cid => AssetRepo.categoryExists(cid, p.tenantId))
        res <-
          if (!w)
            MutationBoundary.deny[ApiError, ConvertResult](
              p,
              "asset.convert",
              "restructure_operation",
              Some(r.assetId),
              Json.obj("targetTrackingMode" -> r.targetTrackingMode.asJson),
              forbidden
            )
          else if (!catOk) (Left(notFound): Out[ConvertResult]).pure[ConnectionIO]
          else
            snapOpt match {
              case None => (Left(notFound): Out[ConvertResult]).pure[ConnectionIO]
              case Some(snap) if snap.supersededAt.isDefined =>
                (Left(conflict("cannot convert a superseded asset")): Out[ConvertResult]).pure[ConnectionIO]
              case Some(snap) =>
                val nextMode = r.targetTrackingMode.getOrElse(snap.trackingMode)
                val nextQty =
                  if (nextMode == "unique") 1
                  else r.targetQuantity.getOrElse(snap.quantity)
                val nextCat = r.targetCategoryId.orElse(snap.categoryId)
                val nextVert = r.targetVertical.map(_.trim).filter(_.nonEmpty).orElse(snap.vertical)
                val beforeJson = Json.obj(
                  "asset" -> Json.obj(
                    "id" -> snap.id.asJson,
                    "trackingMode" -> snap.trackingMode.asJson,
                    "quantity" -> snap.quantity.asJson,
                    "categoryId" -> snap.categoryId.asJson,
                    "vertical" -> snap.vertical.asJson,
                    "costMinor" -> snap.costMinor.asJson,
                    "currency" -> snap.currency.asJson,
                    "restructuredFrom" -> snap.restructuredFrom.getOrElse(Json.Null)
                  )
                )
                val afterJson = Json.obj(
                  "asset" -> Json.obj(
                    "id" -> snap.id.asJson,
                    "trackingMode" -> nextMode.asJson,
                    "quantity" -> nextQty.asJson,
                    "categoryId" -> nextCat.asJson,
                    "vertical" -> nextVert.asJson,
                    "costMinor" -> snap.costMinor.asJson,
                    "currency" -> snap.currency.asJson
                  ),
                  "note" -> r.note.asJson
                )
                MutationBoundary
                  .auditedResult(p, "asset.convert", "restructure_operation")(
                    for {
                      _ <- RestructureRepo.updateConversion(
                        snap.id,
                        nextMode,
                        nextQty,
                        nextCat,
                        nextVert,
                        p.tenantId
                      )
                      _ <- RestructureRepo.appendLineage(
                        snap.id,
                        Json.obj(
                          "op" -> "convert".asJson,
                          "fromMode" -> snap.trackingMode.asJson,
                          "toMode" -> nextMode.asJson,
                          "fromQuantity" -> snap.quantity.asJson,
                          "toQuantity" -> nextQty.asJson,
                          "note" -> r.note.asJson
                        ),
                        p.tenantId
                      )
                      opId <- RestructureRepo.recordFull(
                        "convert",
                        beforeJson,
                        afterJson,
                        beforeJson,
                        afterJson,
                        p.tenantId,
                        Some(p.userId)
                      )
                    } yield ConvertResult(
                      opId,
                      snap.id,
                      nextMode,
                      nextQty,
                      nextCat,
                      nextVert,
                      snap.costMinor,
                      snap.currency
                    )
                  )(
                    targetIdOf = cr => Some(cr.opId),
                    detailOf = cr =>
                      Json.obj(
                        "assetId" -> cr.assetId.asJson,
                        "trackingMode" -> cr.trackingMode.asJson,
                        "quantity" -> cr.quantity.asJson,
                        "preservedCostMinor" -> cr.preservedCostMinor.asJson
                      )
                  )
                  .map(Right(_): Out[ConvertResult])
            }
      } yield res
      tx.transact(xa)
    }

  /** Issue #30 — Reallocate acquisition cost minor-unit basis proportionally or explicitly across peer/child assets,
    * enforcing exact conservation (`sum(after) == sum(before)`) and full reversibility.
    */
  def reallocate(xa: Transactor[IO], p: Principal, r: ReallocateReq): IO[Out[ReallocateResult]] = {
    val ids = r.allocations.map(_.assetId)
    if (ids.size < 2) IO.pure(Left(badReq("reallocate requires at least 2 assets")))
    else if (ids.distinct.size != ids.size) IO.pure(Left(badReq("duplicate assetId in allocations")))
    else if (r.confirmed.contains(false))
      IO.pure(Left(badReq("Explicit confirmation (confirmed=true) is required before reallocating cost basis")))
    else {
      val tx = for {
        w <- canWrite(p)
        snaps <- r.allocations.traverse(a => RestructureRepo.assetSnapshot(a.assetId, p.tenantId).map(a -> _))
        res <-
          if (!w)
            MutationBoundary.deny[ApiError, ReallocateResult](
              p,
              "asset.reallocate",
              "restructure_operation",
              ids.headOption,
              Json.obj("assetIds" -> ids.asJson),
              forbidden
            )
          else if (snaps.exists(_._2.isEmpty))
            (Left(notFound): Out[ReallocateResult]).pure[ConnectionIO]
          else {
            val pairs = snaps.collect { case (in, Some(s)) => (in, s) }
            val currencies = pairs.flatMap(_._2.currency.map(_.trim.toUpperCase).filter(_.nonEmpty)).distinct
            if (pairs.exists(_._2.supersededAt.isDefined))
              (Left(conflict("cannot reallocate cost across a superseded asset")): Out[ReallocateResult])
                .pure[ConnectionIO]
            else if (currencies.size > 1)
              (Left(badReq(s"cannot reallocate across mixed currencies (${currencies.mkString(", ")})")): Out[
                ReallocateResult
              ]).pure[ConnectionIO]
            else {
              val sharedCurrency = currencies.headOption
              val beforeTotal = pairs.map(_._2.costMinor.getOrElse(0L)).sum
              val useProportional =
                r.mode.exists(_.trim.equalsIgnoreCase("proportional")) ||
                  (pairs.forall(_._1.costMinor.isEmpty) && pairs.forall(_._1.weight.isDefined))

              val computedEither: Either[String, List[Long]] =
                if (useProportional) {
                  val weights = pairs.map { case (in, s) => in.weight.getOrElse(s.quantity.toLong) }
                  if (weights.exists(_ < 0L) || weights.sum <= 0L)
                    Left("proportional weights must be non-negative with positive sum")
                  else Right(RestructureService.allocateProportional(beforeTotal, weights))
                } else {
                  if (pairs.exists(_._1.costMinor.isEmpty))
                    Left("explicit reallocation requires costMinor on every asset (or mode='proportional')")
                  else {
                    val explicit = pairs.flatMap(_._1.costMinor)
                    if (explicit.exists(_ < 0L)) Left("costMinor allocations must be >= 0")
                    else if (explicit.sum != beforeTotal)
                      Left(
                        s"cost basis not conserved: before=$beforeTotal minor units, after=${explicit.sum} minor units"
                      )
                    else Right(explicit)
                  }
                }

              computedEither match {
                case Left(errMsg) => (Left(badReq(errMsg)): Out[ReallocateResult]).pure[ConnectionIO]
                case Right(afterCosts) =>
                  val outItems = pairs.zip(afterCosts).map { case ((_, s), afterMinor) =>
                    val effCurrency = s.currency.orElse(if (afterMinor > 0L) sharedCurrency else None)
                    AssetAllocationOut(s.id, s.costMinor.getOrElse(0L), afterMinor, effCurrency)
                  }
                  val beforeJson = Json.obj(
                    "totalMinor" -> beforeTotal.asJson,
                    "currency" -> sharedCurrency.asJson,
                    "assets" -> Json.fromValues(
                      pairs.map { case (_, s) =>
                        Json.obj(
                          "id" -> s.id.asJson,
                          "hasCost" -> s.costMinor.isDefined.asJson,
                          "costMinor" -> s.costMinor.asJson,
                          "currency" -> s.currency.asJson,
                          "restructuredFrom" -> s.restructuredFrom.getOrElse(Json.Null)
                        )
                      }
                    )
                  )
                  val afterJson = Json.obj(
                    "totalMinor" -> beforeTotal.asJson,
                    "currency" -> sharedCurrency.asJson,
                    "note" -> r.note.asJson,
                    "assets" -> Json.fromValues(
                      outItems.map(o =>
                        Json.obj(
                          "id" -> o.assetId.asJson,
                          "costMinor" -> o.afterMinor.asJson,
                          "currency" -> o.currency.asJson
                        )
                      )
                    )
                  )
                  MutationBoundary
                    .auditedResult(p, "asset.reallocate", "restructure_operation")(
                      for {
                        _ <- outItems.traverse_ { item =>
                          RestructureRepo.setCostAndCurrency(
                            item.assetId,
                            Some(item.afterMinor),
                            item.currency,
                            p.tenantId
                          ) *>
                            RestructureRepo.appendLineage(
                              item.assetId,
                              Json.obj(
                                "op" -> "reallocate".asJson,
                                "beforeMinor" -> item.beforeMinor.asJson,
                                "afterMinor" -> item.afterMinor.asJson,
                                "note" -> r.note.asJson
                              ),
                              p.tenantId
                            )
                        }
                        opId <- RestructureRepo.recordFull(
                          "reallocate",
                          beforeJson,
                          afterJson,
                          beforeJson,
                          afterJson,
                          p.tenantId,
                          Some(p.userId)
                        )
                      } yield ReallocateResult(opId, beforeTotal, sharedCurrency, outItems)
                    )(
                      targetIdOf = rr => Some(rr.opId),
                      detailOf = rr =>
                        Json.obj(
                          "totalMinor" -> rr.totalMinor.asJson,
                          "currency" -> rr.currency.asJson,
                          "assetCount" -> rr.allocations.size.asJson
                        )
                    )
                    .map(Right(_): Out[ReallocateResult])
              }
            }
          }
      } yield res
      tx.transact(xa)
    }
  }

  def reverse(xa: Transactor[IO], p: Principal, opId: UUID): IO[Out[ReverseResult]] = {
    val tx = for {
      w <- canWrite(p)
      op <- RestructureRepo.getFull(opId, p.tenantId)
      res <-
        if (!w)
          MutationBoundary.deny[ApiError, ReverseResult](
            p,
            "asset.restructure_reverse",
            "restructure_operation",
            Some(opId),
            err = forbidden
          )
        else
          op match {
            case None => (Left(notFound): Out[ReverseResult]).pure[ConnectionIO]
            case Some(rec) if rec.reversedBy.isDefined =>
              (Left(conflict("operation has already been reversed")): Out[ReverseResult]).pure[ConnectionIO]
            case Some(rec) =>
              MutationBoundary
                .auditedResult(p, "asset.restructure_reverse", "restructure_operation")(
                  doReverse(rec.id, rec.kind, rec.outputs, p.tenantId).map(rid => ReverseResult(opId, rid, rec.kind))
                )(
                  targetIdOf = rr => Some(rr.reverseOpId),
                  detailOf = rr => Json.obj("reversedOpId" -> opId.asJson, "kind" -> rr.kind.asJson)
                )
                .map(Right(_): Out[ReverseResult])
          }
    } yield res
    tx.transact(xa)
  }

  private def doReverse(opId: UUID, kind: String, outputs: Json, tenantId: UUID): ConnectionIO[UUID] = kind match {
    case "merge" =>
      RestructureRepo.costBasisBefore(opId, tenantId).flatMap { before =>
        val c = before.map(_.hcursor).getOrElse(Json.obj().hcursor)
        val survivorId = c.downField("survivor").get[UUID]("id").toOption
        val survCost = c.downField("survivor").get[Long]("costMinor").toOption
        val mergedId = c.downField("merged").get[UUID]("id").toOption
        for {
          _ <- survivorId.traverse_(id => RestructureRepo.setCost(id, survCost, tenantId))
          _ <- survivorId.traverse_(id => RestructureRepo.setRestructuredFrom(id, Json.Null, tenantId))
          _ <- mergedId.traverse_(id => RestructureRepo.unsupersede(id, tenantId))
          rid <- RestructureRepo.record(
            "reverse_merge",
            outputs,
            Json.obj("restored" -> before.getOrElse(Json.obj())),
            tenantId
          )
          _ <- RestructureRepo.markReversed(opId, rid, tenantId)
        } yield rid
      }

    case "split" =>
      val children =
        outputs.hcursor.downField("children").values.toList.flatten.flatMap(_.hcursor.get[UUID]("id").toOption)
      val parentId = outputs.hcursor.downField("parent").get[UUID]("id").toOption
      for {
        _ <- children.traverse_(cid => RestructureRepo.supersedeNoSurvivor(cid, tenantId))
        _ <- RestructureRepo
          .costBasisBefore(opId, tenantId)
          .flatMap(b =>
            b.flatMap(_.hcursor.downField("parent").get[UUID]("id").toOption)
              .orElse(parentId)
              .traverse_(pid => RestructureRepo.unsupersede(pid, tenantId))
          )
        rid <- RestructureRepo.record("reverse_split", outputs, Json.obj(), tenantId)
        _ <- RestructureRepo.markReversed(opId, rid, tenantId)
      } yield rid

    case "regroup" =>
      RestructureRepo.costBasisBefore(opId, tenantId).flatMap { beforeOpt =>
        val items = beforeOpt.flatMap(_.hcursor.downField("assets").values).toList.flatten
        for {
          _ <- items.traverse_ { item =>
            val c = item.hcursor
            c.get[UUID]("id").toOption.traverse_ { id =>
              val prevParent = c.get[Option[UUID]]("parentAssetId").toOption.flatten
              val prevGroups = c.get[List[UUID]]("groupIds").toOption.getOrElse(Nil)
              val prevLineage = c.downField("restructuredFrom").focus.filterNot(_.isNull)
              RestructureRepo.setParentAsset(id, prevParent, tenantId) *>
                RestructureRepo.setGroupsForAsset(id, prevGroups, tenantId) *>
                RestructureRepo.setRestructuredFromOpt(id, prevLineage, tenantId).void
            }
          }
          rid <- RestructureRepo.record(
            "reverse_regroup",
            outputs,
            Json.obj("restored" -> beforeOpt.getOrElse(Json.obj())),
            tenantId
          )
          _ <- RestructureRepo.markReversed(opId, rid, tenantId)
        } yield rid
      }

    case "convert" =>
      RestructureRepo.costBasisBefore(opId, tenantId).flatMap { beforeOpt =>
        val ac = beforeOpt.map(_.hcursor.downField("asset"))
        val restoreTx = ac.flatMap(_.get[UUID]("id").toOption).traverse_ { id =>
          val mode = ac.flatMap(_.get[String]("trackingMode").toOption).getOrElse("unique")
          val qty = ac.flatMap(_.get[Int]("quantity").toOption).getOrElse(1)
          val cat = ac.flatMap(_.get[Option[UUID]]("categoryId").toOption).flatten
          val vert = ac.flatMap(_.get[Option[String]]("vertical").toOption).flatten
          val prevLineage = ac.flatMap(_.downField("restructuredFrom").focus).filterNot(_.isNull)
          RestructureRepo.updateConversion(id, mode, qty, cat, vert, tenantId) *>
            RestructureRepo.setRestructuredFromOpt(id, prevLineage, tenantId).void
        }
        for {
          _ <- restoreTx
          rid <- RestructureRepo.record(
            "reverse_convert",
            outputs,
            Json.obj("restored" -> beforeOpt.getOrElse(Json.obj())),
            tenantId
          )
          _ <- RestructureRepo.markReversed(opId, rid, tenantId)
        } yield rid
      }

    case "reallocate" =>
      RestructureRepo.costBasisBefore(opId, tenantId).flatMap { beforeOpt =>
        val items = beforeOpt.flatMap(_.hcursor.downField("assets").values).toList.flatten
        for {
          _ <- items.traverse_ { item =>
            val c = item.hcursor
            c.get[UUID]("id").toOption.traverse_ { id =>
              val hasCost = c.get[Boolean]("hasCost").toOption.getOrElse(true)
              val prevCost = if (hasCost) c.get[Option[Long]]("costMinor").toOption.flatten else None
              val prevCcy = c.get[Option[String]]("currency").toOption.flatten
              val prevLineage = c.downField("restructuredFrom").focus.filterNot(_.isNull)
              RestructureRepo.setCostAndCurrency(id, prevCost, prevCcy, tenantId) *>
                RestructureRepo.setRestructuredFromOpt(id, prevLineage, tenantId).void
            }
          }
          rid <- RestructureRepo.record(
            "reverse_reallocate",
            outputs,
            Json.obj("restored" -> beforeOpt.getOrElse(Json.obj())),
            tenantId
          )
          _ <- RestructureRepo.markReversed(opId, rid, tenantId)
        } yield rid
      }

    case _ =>
      for {
        rid <- RestructureRepo.record("reverse_noop", Json.obj(), Json.obj(), tenantId)
        _ <- RestructureRepo.markReversed(opId, rid, tenantId)
      } yield rid
  }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val operationsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "restructure" / "operations")
    .errorOut(err)
    .out(jsonBody[List[RestructureOpView]])
    .summary("List recent restructure operations in the tenant")
  val legacyEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "assets" / "legacy")
    .in(jsonBody[LegacyCreateReq])
    .errorOut(err)
    .out(jsonBody[Created])
    .summary("Create a legacy asset (relaxed validation)")
  val mergeEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "assets" / "merge")
    .in(jsonBody[MergeReq])
    .errorOut(err)
    .out(jsonBody[MergeResult])
    .summary("Merge two assets (lineage + cost preserved)")
  val splitEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "assets" / "split")
    .in(jsonBody[SplitReq])
    .errorOut(err)
    .out(jsonBody[SplitResult])
    .summary("Split an asset into children (cost allocated)")
  val regroupEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "assets" / "regroup")
    .in(jsonBody[RegroupReq])
    .errorOut(err)
    .out(jsonBody[RegroupResult])
    .summary("Regroup assets into groups or parent/child sets with lineage")
  val convertEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "assets" / "convert")
    .in(jsonBody[ConvertReq])
    .errorOut(err)
    .out(jsonBody[ConvertResult])
    .summary("Convert asset tracking mode or vertical while preserving cost provenance")
  val reallocateEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "assets" / "reallocate")
    .in(jsonBody[ReallocateReq])
    .errorOut(err)
    .out(jsonBody[ReallocateResult])
    .summary("Reallocate integer minor-unit cost basis across assets (sum conserved)")
  val reverseEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "restructure" / path[UUID]("opId") / "reverse")
    .errorOut(err)
    .out(jsonBody[ReverseResult])
    .summary("Reverse a restructure operation")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    operationsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => listOperations(xa, p)),
    legacyEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: LegacyCreateReq) => legacyCreate(xa, p, r)),
    mergeEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: MergeReq) => merge(xa, p, r)),
    splitEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: SplitReq) => split(xa, p, r)),
    regroupEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: RegroupReq) => regroup(xa, p, r)),
    convertEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: ConvertReq) => convert(xa, p, r)),
    reallocateEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: ReallocateReq) => reallocate(xa, p, r)),
    reverseEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => reverse(xa, p, id))
  )

  val endpoints: List[AnyEndpoint] = List(
    operationsEndpoint,
    legacyEndpoint,
    mergeEndpoint,
    splitEndpoint,
    regroupEndpoint,
    convertEndpoint,
    reallocateEndpoint,
    reverseEndpoint
  )
}
