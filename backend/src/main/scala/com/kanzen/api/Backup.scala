package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.backup.{BackupRepo, BackupService}
import doobie.ConnectionIO
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.{Json, JsonObject}
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

/** F30 / Issue #3 — bidirectionally tenant-isolated backup/export/validate/restore, audited via `MutationBoundary`. */
object Backup {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class Archive(manifest: Json, data: Map[String, Json])
  final case class ExportResult(jobId: java.util.UUID, manifest: Json, archive: Archive)
  final case class ValidateReq(archive: Archive)
  final case class ValidateResult(valid: Boolean, errors: List[String])
  final case class RestoreReq(archive: Archive, mode: String) // dry_run | full
  final case class RestoreResult(mode: String, applied: Map[String, Int], wouldApply: Map[String, Long])

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "backup is Principal-only"))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private val invalid: (StatusCode, ApiError) =
    (StatusCode.UnprocessableEntity, ApiError(422, "invalid_archive", "Archive failed validation."))
  private val crossTenant: (StatusCode, ApiError) =
    (
      StatusCode.UnprocessableEntity,
      ApiError(422, "cross_tenant_archive", "Archive contains foreign tenant identifiers.")
    )

  private val viewA = Actions.byKey("backup:view")
  private val runA = Actions.byKey("backup:run")
  private val restoreA = Actions.byKey("backup:restore")

  private def withTenantManifest(manifest: Json, tenantId: java.util.UUID): Json =
    manifest.asObject match {
      case Some(obj: JsonObject) => Json.fromJsonObject(obj.add("tenant_id", Json.fromString(tenantId.toString)))
      case None => manifest
    }

  def export(xa: Transactor[IO], p: Principal): IO[Out[ExportResult]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        if (!a.can(runA))
          MutationBoundary.deny[ApiError, ExportResult](p, "backup.export", "export_job", err = forbidden)
        else
          MutationBoundary
            .auditedResult(p, "backup.export", "export_job")(
              for {
                sections <- BackupRepo.exportAll(p.tenantId)
                baseManifest = BackupService.archiveManifest(sections)
                manifest = withTenantManifest(baseManifest, p.tenantId)
                size = manifest.noSpaces.length.toLong + sections.values.map(_.noSpaces.length.toLong).sum
                job <- BackupRepo.recordExportJob(
                  p.userId,
                  manifest.hcursor.get[Json]("object_counts").getOrElse(Json.obj()),
                  manifest,
                  size,
                  p.tenantId
                )
              } yield ExportResult(job, manifest, Archive(manifest, sections))
            )(
              targetIdOf = res => Some(res.jobId),
              detailOf = res =>
                Json.obj(
                  "objectCounts" -> res.manifest.hcursor.get[Json]("object_counts").getOrElse(Json.obj())
                )
            )
            .map(Right(_): Out[ExportResult])
      }
      .transact(xa)

  /** AC2 — validate: recompute section checksums + schema compat + DB-backed cross-tenant PK/FK check. */
  def validate(xa: Transactor[IO], p: Principal, r: ValidateReq): IO[Out[ValidateResult]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        if (!a.can(viewA)) (Left(forbidden): Out[ValidateResult]).pure[ConnectionIO]
        else {
          val (ok, errors) = BackupService.validate(r.archive.data, r.archive.manifest, BackupService.schemaVersion)
          val manifestTenant = r.archive.manifest.hcursor.get[String]("tenant_id").toOption
          BackupRepo.validateTenancy(manifestTenant, r.archive.data, p.tenantId).map { tenantErrs =>
            val allErrors = errors ++ tenantErrs
            Right(ValidateResult(ok && tenantErrs.isEmpty, allErrors)): Out[ValidateResult]
          }
        }
      }
      .transact(xa)

  /** AC3 dry-run (writes zero domain rows) / AC4 full restore (dependency order, id-preserving, tenant-safe). */
  def restore(xa: Transactor[IO], p: Principal, r: RestoreReq): IO[Out[RestoreResult]] = {
    if (r.mode != "dry_run" && r.mode != "full") IO.pure(Left(badReq("mode must be dry_run or full")))
    else {
      val tx = for {
        a <- Authz.forUser(p.userId, p.role, p.tenantId)
        res <-
          if (!a.can(restoreA))
            MutationBoundary.deny[ApiError, RestoreResult](
              p,
              s"backup.restore.${r.mode}",
              "restore_job",
              detail = Json.obj("mode" -> r.mode.asJson),
              err = forbidden
            )
          else {
            val (ok, _) = BackupService.validate(r.archive.data, r.archive.manifest, BackupService.schemaVersion)
            val manifestTenant = r.archive.manifest.hcursor.get[String]("tenant_id").toOption
            if (!ok) (Left(invalid): Out[RestoreResult]).pure[ConnectionIO]
            else
              BackupRepo.validateTenancy(manifestTenant, r.archive.data, p.tenantId).flatMap { tenantErrs =>
                if (tenantErrs.nonEmpty) (Left(crossTenant): Out[RestoreResult]).pure[ConnectionIO]
                else if (r.mode == "dry_run") {
                  val plan = BackupRepo.tables
                    .flatMap(t => r.archive.data.get(t).map(j => t -> j.asArray.map(_.size.toLong).getOrElse(0L)))
                    .toMap
                  MutationBoundary
                    .auditedResult(p, "backup.restore.dry_run", "restore_job")(
                      BackupRepo.recordRestoreJob(p.userId, "dry_run", plan.asJson, p.tenantId)
                    )(
                      targetIdOf = jobId => Some(jobId),
                      detailOf = _ => Json.obj("mode" -> "dry_run".asJson, "wouldApply" -> plan.asJson)
                    )
                    .as(Right(RestoreResult("dry_run", Map.empty, plan)): Out[RestoreResult])
                } else
                  MutationBoundary
                    .auditedResult(p, "backup.restore.full", "restore_job")(
                      for {
                        applied <- BackupRepo.tables
                          .traverse { t =>
                            r.archive.data.get(t) match {
                              case Some(rows) => BackupRepo.restoreTable(t, rows, p.tenantId).map(n => t -> n)
                              case None => (t -> 0).pure[ConnectionIO]
                            }
                          }
                          .map(_.toMap)
                        jobId <- BackupRepo.recordRestoreJob(p.userId, "full", applied.asJson, p.tenantId)
                      } yield (jobId, RestoreResult("full", applied, Map.empty))
                    )(
                      targetIdOf = { case (jobId, _) => Some(jobId) },
                      detailOf = { case (_, rr) => Json.obj("mode" -> "full".asJson, "applied" -> rr.applied.asJson) }
                    )
                    .map { case (_, rr) => Right(rr): Out[RestoreResult] }
              }
          }
      } yield res
      tx.transact(xa)
    }
  }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val exportEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "backup" / "export")
    .errorOut(err)
    .out(jsonBody[ExportResult])
    .summary("Run a full export (self-descriptive archive + manifest)")
  val validateEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "backup" / "validate")
    .in(jsonBody[ValidateReq])
    .errorOut(err)
    .out(jsonBody[ValidateResult])
    .summary("Validate an archive (checksums + schema compat + tenant check)")
  val restoreEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "backup" / "restore")
    .in(jsonBody[RestoreReq])
    .errorOut(err)
    .out(jsonBody[RestoreResult])
    .summary("Restore (dry_run reports plan; full replays in dependency order)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    exportEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => export(xa, p)),
    validateEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: ValidateReq) => validate(xa, p, r)),
    restoreEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: RestoreReq) => restore(xa, p, r))
  )

  val endpoints: List[AnyEndpoint] = List(exportEndpoint, validateEndpoint, restoreEndpoint)
}
