package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Action, Actions, Authz}
import com.kanzen.quality.{DataQualityRepo, QualityFlag, RegistryHealth, ScanRunRecord}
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

/** F23 / #29 — tenant-safe completeness scoring (cached), registry health, explainable data-quality flags
  * (`unknown_key`, `suspected_duplicate`, `anomaly`, completeness), observable scans, and flag routing (`resolve`,
  * `dismiss`, `route_to_merge`).
  */
object DataQuality {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class Completeness(score: Int, missing: List[String], cached: Boolean = false)
  final case class FlagView(
      id: UUID,
      assetId: Option[UUID],
      assetTitle: Option[String],
      kind: String,
      severity: String,
      detail: Json = Json.obj(),
      status: String = "open",
      createdAt: Option[String] = None
  )
  final case class HealthView(total: Long, photographedPct: Int, categorisedPct: Int, locatedPct: Int, proofPct: Int)
  final case class ScanResult(flagsRaised: Int)
  final case class QualityScanReq(idempotencyKey: Option[String] = None)
  final case class DetailedScanView(
      scanRunId: UUID,
      flagsRaised: Int,
      assetsScanned: Int,
      duplicatesFound: Int,
      anomaliesFound: Int,
      unknownKeysFound: Int,
      deduplicated: Boolean
  )
  final case class ScanRunView(
      id: UUID,
      triggerMode: String,
      idempotencyKey: Option[String],
      assetsScanned: Int,
      flagsRaised: Int,
      duplicatesFound: Int,
      anomaliesFound: Int,
      unknownKeysFound: Int,
      durationMs: Long,
      createdAt: String
  )
  final case class FlagActionReq(
      action: String,
      survivorAssetId: Option[UUID] = None,
      note: Option[String] = None
  )
  final case class FlagActionResult(ok: Boolean, status: String, routedOpId: Option[UUID] = None)
  final case class Ok(ok: Boolean)

  private def fv(f: QualityFlag): FlagView =
    FlagView(f.id, f.assetId, f.assetTitle, f.kind, f.severity, f.detail, f.status, Some(f.createdAt))
  private def srv(r: ScanRunRecord): ScanRunView =
    ScanRunView(
      r.id,
      r.triggerMode,
      r.idempotencyKey,
      r.assetsScanned,
      r.flagsRaised,
      r.duplicatesFound,
      r.anomaliesFound,
      r.unknownKeysFound,
      r.durationMs,
      r.createdAt
    )
  private def pct(n: Long, total: Long): Int = if (total <= 0) 0 else ((n * 100) / total).toInt
  private def hv(h: RegistryHealth): HealthView =
    HealthView(
      h.total,
      pct(h.photographed, h.total),
      pct(h.categorised, h.total),
      pct(h.located, h.total),
      pct(h.proofed, h.total)
    )

  private val forbidden: (StatusCode, ApiError) = (StatusCode.Forbidden, ApiError(403, "forbidden", "no access"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "Not found."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private def conflict(m: String): (StatusCode, ApiError) = (StatusCode.Conflict, ApiError(409, "conflict", m))

  private def gate[A](p: Principal, action: Action)(q: ConnectionIO[A]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(a => if (a.can(action)) q.map(Right(_): Out[A]) else (Left(forbidden): Out[A]).pure[ConnectionIO])

  def completeness(xa: Transactor[IO], p: Principal, assetId: UUID): IO[Out[Completeness]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        if (!a.can(Actions.byKey("asset:view"))) (Left(forbidden): Out[Completeness]).pure[ConnectionIO]
        else
          DataQualityRepo.completenessCached(assetId, p.tenantId).map {
            case None => Left(notFound)
            case Some((sc, miss, hit)) => Right(Completeness(sc, miss, hit))
          }
      }
      .transact(xa)

  def registryHealth(xa: Transactor[IO], p: Principal): IO[Out[HealthView]] =
    gate(p, Actions.byKey("asset:view"))(DataQualityRepo.registryHealth(p.tenantId).map(hv)).transact(xa)

  def stream(xa: Transactor[IO], p: Principal): IO[Out[List[FlagView]]] =
    gate(p, Actions.byKey("data_quality:view"))(DataQualityRepo.openFlags(p.tenantId).map(_.map(fv))).transact(xa)

  def scanRuns(xa: Transactor[IO], p: Principal): IO[Out[List[ScanRunView]]] =
    gate(p, Actions.byKey("data_quality:view"))(DataQualityRepo.listScanRuns(p.tenantId).map(_.map(srv))).transact(xa)

  def scan(xa: Transactor[IO], p: Principal): IO[Out[ScanResult]] =
    scanDetailed(xa, p, None).map(_.map(d => ScanResult(d.flagsRaised)))

  def scanDetailed(xa: Transactor[IO], p: Principal, reqOpt: Option[QualityScanReq] = None): IO[Out[DetailedScanView]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        if (!a.can(Actions.byKey("data_quality:scan")))
          MutationBoundary.deny[ApiError, DetailedScanView](p, "data_quality.scan", "data_quality", err = forbidden)
        else
          MutationBoundary
            .auditedResult(p, "data_quality.scan", "data_quality")(
              DataQualityRepo
                .scanDetailed(
                  p.tenantId,
                  triggerMode = "manual",
                  idempotencyKey = reqOpt.flatMap(_.idempotencyKey),
                  triggeredBy = Some(p.userId)
                )
                .map(s =>
                  DetailedScanView(
                    s.scanRunId,
                    s.flagsRaised,
                    s.assetsScanned,
                    s.duplicatesFound,
                    s.anomaliesFound,
                    s.unknownKeysFound,
                    s.deduplicated
                  )
                )
            )(
              targetIdOf = d => Some(d.scanRunId),
              detailOf = d =>
                Json.obj(
                  "flagsRaised" -> d.flagsRaised.asJson,
                  "assetsScanned" -> d.assetsScanned.asJson,
                  "duplicatesFound" -> d.duplicatesFound.asJson,
                  "anomaliesFound" -> d.anomaliesFound.asJson,
                  "unknownKeysFound" -> d.unknownKeysFound.asJson
                )
            )
            .map(Right(_): Out[DetailedScanView])
      }
      .transact(xa)

  def resolve(xa: Transactor[IO], p: Principal, flagId: UUID, status: String): IO[Out[Ok]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        val actKey = s"data_quality.$status"
        if (!a.can(Actions.byKey("data_quality:edit")))
          MutationBoundary.deny[ApiError, Ok](p, actKey, "data_quality_flag", Some(flagId), err = forbidden)
        else
          MutationBoundary
            .audited(
              p,
              actKey,
              "data_quality_flag",
              Some(flagId),
              Json.obj("status" -> status.asJson)
            )(DataQualityRepo.setStatus(flagId, status, p.tenantId))
            .map(n => if (n > 0) Right(Ok(true)): Out[Ok] else Left(notFound))
      }
      .transact(xa)

  def actOnFlag(xa: Transactor[IO], p: Principal, flagId: UUID, req: FlagActionReq): IO[Out[FlagActionResult]] =
    req.action.trim.toLowerCase match {
      case "resolve" | "resolved" =>
        resolveWithNote(xa, p, flagId, "resolved", req.note)
      case "dismiss" | "dismissed" =>
        resolveWithNote(xa, p, flagId, "dismissed", req.note)
      case "route_to_merge" | "merge" =>
        val detail = Json.obj(
          "action" -> "route_to_merge".asJson,
          "survivorAssetId" -> req.survivorAssetId.asJson,
          "note" -> req.note.asJson
        )
        val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { a =>
          if (!a.can(Actions.byKey("data_quality:edit")) || !a.can(Actions.byKey("asset:restructure")))
            MutationBoundary.deny[ApiError, FlagActionResult](
              p,
              "data_quality.route_to_merge",
              "data_quality_flag",
              Some(flagId),
              detail,
              forbidden
            )
          else
            DataQualityRepo.routeFlagToMerge(flagId, req.survivorAssetId, req.note, p.tenantId).flatMap {
              case Left("not_found") => (Left(notFound): Out[FlagActionResult]).pure[ConnectionIO]
              case Left("conflict") =>
                (Left(conflict("Duplicate asset has already been superseded.")): Out[FlagActionResult])
                  .pure[ConnectionIO]
              case Left(_) =>
                (Left(badReq("Flag must reference two distinct active assets to route to merge.")): Out[
                  FlagActionResult
                ]).pure[ConnectionIO]
              case Right(opId) =>
                val out = FlagActionResult(ok = true, status = "merged", routedOpId = Some(opId))
                MutationBoundary
                  .audited(
                    p,
                    "data_quality.route_to_merge",
                    "data_quality_flag",
                    Some(flagId),
                    detail.deepMerge(Json.obj("routedOpId" -> opId.asJson))
                  )(out.pure[ConnectionIO])
                  .map(Right(_): Out[FlagActionResult])
            }
        }
        tx.transact(xa)
      case other =>
        IO.pure(Left(badReq(s"action must be one of resolve, dismiss, route_to_merge (got '$other')")))
    }

  private def resolveWithNote(
      xa: Transactor[IO],
      p: Principal,
      flagId: UUID,
      status: String,
      note: Option[String]
  ): IO[Out[FlagActionResult]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        val actKey = s"data_quality.$status"
        if (!a.can(Actions.byKey("data_quality:edit")))
          MutationBoundary.deny[ApiError, FlagActionResult](
            p,
            actKey,
            "data_quality_flag",
            Some(flagId),
            err = forbidden
          )
        else
          DataQualityRepo.getFlag(flagId, p.tenantId).flatMap {
            case None => (Left(notFound): Out[FlagActionResult]).pure[ConnectionIO]
            case Some(_) =>
              MutationBoundary
                .audited(
                  p,
                  actKey,
                  "data_quality_flag",
                  Some(flagId),
                  Json.obj("status" -> status.asJson, "note" -> note.asJson)
                )(DataQualityRepo.setStatus(flagId, status, p.tenantId, note))
                .as(Right(FlagActionResult(ok = true, status = status, routedOpId = None)): Out[FlagActionResult])
          }
      }
      .transact(xa)

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val completenessEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "assets" / path[UUID]("id") / "completeness")
    .errorOut(err)
    .out(jsonBody[Completeness])
    .summary("An asset's cached completeness score + improve hints")
  val healthEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "insights" / "registry-health")
    .errorOut(err)
    .out(jsonBody[HealthView])
    .summary("Registry health aggregate")
  val streamEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "data-quality")
    .errorOut(err)
    .out(jsonBody[List[FlagView]])
    .summary("Open data-quality flags (with explainable evidence)")
  val scanEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "data-quality" / "scan")
    .errorOut(err)
    .out(jsonBody[ScanResult])
    .summary("Scan the registry and raise flags (Principal)")
  val qualityScanEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "quality" / "scan")
    .in(jsonBody[Option[QualityScanReq]])
    .errorOut(err)
    .out(jsonBody[DetailedScanView])
    .summary("Run idempotent, observable quality, duplicate, anomaly & schema-drift scan")
  val qualityScansListEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "quality" / "scans")
    .errorOut(err)
    .out(jsonBody[List[ScanRunView]])
    .summary("Recent quality scan runs for the tenant")
  val patchFlagEndpoint = sttp.tapir.endpoint.patch
    .securityIn(bearer)
    .in("api" / "quality" / "flags" / path[UUID]("id"))
    .in(jsonBody[FlagActionReq])
    .errorOut(err)
    .out(jsonBody[FlagActionResult])
    .summary("Resolve, dismiss, or route a quality/duplicate flag to merge")
  val resolveEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "data-quality" / path[UUID]("flagId") / "resolve")
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Resolve a flag")
  val dismissEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "data-quality" / path[UUID]("flagId") / "dismiss")
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Dismiss a flag (false positive)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    completenessEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => completeness(xa, p, id)),
    healthEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => registryHealth(xa, p)),
    streamEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => stream(xa, p)),
    scanEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => scan(xa, p)),
    qualityScanEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: Option[QualityScanReq]) => scanDetailed(xa, p, r)),
    qualityScansListEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => scanRuns(xa, p)),
    patchFlagEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => actOnFlag(xa, p, id, r) }),
    resolveEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => resolve(xa, p, id, "resolved")),
    dismissEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => resolve(xa, p, id, "dismissed"))
  )

  val endpoints: List[AnyEndpoint] =
    List(
      completenessEndpoint,
      healthEndpoint,
      streamEndpoint,
      scanEndpoint,
      qualityScanEndpoint,
      qualityScansListEndpoint,
      patchFlagEndpoint,
      resolveEndpoint,
      dismissEndpoint
    )
}
