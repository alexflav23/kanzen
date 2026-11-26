package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.backup.{BackupCrypto, BackupRepo, BackupService}
import com.kanzen.obs.Observability
import com.kanzen.s3.ObjectStore
import doobie.ConnectionIO
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.{Decoder, Encoder, Json, JsonObject}
import io.circe.generic.auto._
import io.circe.parser.{decode => jsonDecode}
import io.circe.syntax._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.util.Base64

/** F30 / Issues #3 & #6 — Bidirectionally tenant-isolated, complete 89-table + S3-blob backup/validate/restore with
  * AES-256-GCM authenticated envelope encryption, SHA-256 tamper detection, schema compatibility checks, and
  * `MutationBoundary` auditing.
  */
object Backup {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class BlobEntry(
      key: String,
      contentType: String,
      sha256: String,
      sizeBytes: Long,
      contentB64: String
  )

  final case class EncryptedEnvelope(
      algorithm: String,
      kdfIterations: Int,
      saltB64: String,
      ivB64: String,
      ciphertextB64: String,
      manifestChecksum: String
  )

  final case class Archive(
      manifest: Json,
      data: Map[String, Json] = Map.empty,
      blobs: Option[List[BlobEntry]] = None,
      encrypted: Option[EncryptedEnvelope] = None
  )

  object Archive {
    implicit val encoder: Encoder[Archive] = Encoder.instance { a =>
      val base = List(
        Some("manifest" -> a.manifest),
        if (a.encrypted.isDefined && a.data.isEmpty) None else Some("data" -> a.data.asJson),
        a.blobs.map(b => "blobs" -> b.asJson),
        a.encrypted.map(e => "encrypted" -> e.asJson)
      ).flatten
      Json.obj(base: _*)
    }
    implicit val decoder: Decoder[Archive] = Decoder.instance { c =>
      for {
        manifest <- c.downField("manifest").as[Json]
        data <- c.downField("data").as[Option[Map[String, Json]]].map(_.getOrElse(Map.empty))
        blobs <- c.downField("blobs").as[Option[List[BlobEntry]]]
        encrypted <- c.downField("encrypted").as[Option[EncryptedEnvelope]]
      } yield Archive(manifest, data, blobs, encrypted)
    }
  }

  final case class ExportReq(passphrase: Option[String] = None, includeBlobs: Option[Boolean] = None)
  final case class ExportResult(jobId: java.util.UUID, manifest: Json, archive: Archive)
  final case class ValidateReq(archive: Archive, passphrase: Option[String] = None)
  final case class ValidateResult(valid: Boolean, errors: List[String])
  final case class RestoreReq(archive: Archive, mode: String, passphrase: Option[String] = None)
  final case class RestoreResult(
      mode: String,
      applied: Map[String, Int],
      wouldApply: Map[String, Long],
      blobsRestored: Option[Int] = None,
      wouldRestoreBlobs: Option[Int] = None
  )

  private final case class InnerPayload(data: Map[String, Json], blobs: Option[List[BlobEntry]])

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "backup is Principal-only"))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private def invalid(detail: String): (StatusCode, ApiError) =
    (StatusCode.UnprocessableEntity, ApiError(422, "invalid_archive", detail))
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

  private def openArchivePayload(
      archive: Archive,
      passphraseOpt: Option[String]
  ): Either[String, (Map[String, Json], Option[List[BlobEntry]])] =
    archive.encrypted match {
      case None =>
        if (archive.manifest.hcursor.get[Boolean]("encrypted").getOrElse(false))
          Left("archive manifest declares encryption, but encrypted envelope is missing")
        else Right((archive.data, archive.blobs))
      case Some(env) =>
        val pw = passphraseOpt.map(_.trim).filter(_.nonEmpty)
        pw match {
          case None => Left("archive is encrypted — passphrase is required")
          case Some(secret) =>
            val manifestSum = BackupService.checksum(BackupService.canonicalize(archive.manifest))
            val sealedPayload = BackupCrypto.SealedPayload(
              env.algorithm,
              env.kdfIterations,
              env.saltB64,
              env.ivB64,
              env.ciphertextB64,
              env.manifestChecksum
            )
            BackupCrypto.decrypt(sealedPayload, secret, manifestSum).flatMap { plainJson =>
              jsonDecode[InnerPayload](plainJson).left
                .map(_ => "decrypted payload is not valid archive JSON")
                .map(p => (p.data, p.blobs))
            }
        }
    }

  private def computeActualBlobChecksums(
      blobsOpt: Option[List[BlobEntry]]
  ): Either[String, Option[Map[String, String]]] =
    blobsOpt match {
      case None => Right(None)
      case Some(entries) =>
        entries
          .traverse { b =>
            scala.util
              .Try(Base64.getDecoder.decode(b.contentB64))
              .toEither
              .left
              .map(_ => s"blob '${b.key}': invalid base64 content")
              .flatMap { bytes =>
                val actualSha = BackupService.checksumBytes(bytes)
                if (actualSha != b.sha256) Left(s"blob '${b.key}': sha256 mismatch (corrupted blob entry)")
                else Right(b.key -> actualSha)
              }
          }
          .map(pairs => Some(pairs.toMap))
    }

  /** Backwards-compatible overload for direct unit/IT callers without an ObjectStore (`includeBlobs = false`). */
  def export(xa: Transactor[IO], p: Principal): IO[Out[ExportResult]] =
    exportWithStore(xa, None, p, ExportReq(passphrase = None, includeBlobs = Some(false)))

  def exportWithStore(
      xa: Transactor[IO],
      storeOpt: Option[ObjectStore],
      p: Principal,
      req: ExportReq
  ): IO[Out[ExportResult]] = {
    val authCheck = Authz.forUser(p.userId, p.role, p.tenantId).transact(xa)
    authCheck.flatMap { a =>
      if (!a.can(runA))
        MutationBoundary.deny[ApiError, ExportResult](p, "backup.export", "export_job", err = forbidden).transact(xa)
      else {
        val wantBlobs = req.includeBlobs.getOrElse(storeOpt.isDefined) && storeOpt.isDefined
        val passphraseOpt = req.passphrase.map(_.trim).filter(_.nonEmpty)
        val prog = for {
          sectionsAndKeys <- (for {
            sections <- BackupRepo.exportAll(p.tenantId)
            docKeys <-
              if (wantBlobs) BackupRepo.listTenantDocumentBlobs(p.tenantId)
              else List.empty[(String, String)].pure[ConnectionIO]
          } yield (sections, docKeys)).transact(xa)
          (sections, docKeys) = sectionsAndKeys
          blobEntries <-
            if (!wantBlobs) IO.pure(None)
            else
              docKeys
                .traverse { case (s3Key, fallbackMime) =>
                  storeOpt.get.getObject(s3Key).map {
                    case Some((ct, bytes)) =>
                      Some(
                        BlobEntry(
                          key = s3Key,
                          contentType = if (ct.nonEmpty) ct else fallbackMime,
                          sha256 = BackupService.checksumBytes(bytes),
                          sizeBytes = bytes.length.toLong,
                          contentB64 = Base64.getEncoder.encodeToString(bytes)
                        )
                      )
                    case None => None
                  }
                }
                .map(list => Some(list.flatten))
          blobSums = blobEntries.getOrElse(Nil).map(b => b.key -> b.sha256).toMap
          blobBytes = blobEntries.getOrElse(Nil).map(_.sizeBytes).sum
          baseManifest = BackupService.archiveManifest(
            sections = sections,
            blobChecksums = blobSums,
            blobBytes = blobBytes,
            encrypted = passphraseOpt.isDefined
          )
          manifest = withTenantManifest(baseManifest, p.tenantId)
          archive = passphraseOpt match {
            case None =>
              Archive(manifest = manifest, data = sections, blobs = blobEntries, encrypted = None)
            case Some(pw) =>
              val plain = InnerPayload(sections, blobEntries).asJson.noSpaces
              val manifestSum = BackupService.checksum(BackupService.canonicalize(manifest))
              val sealedPayload = BackupCrypto.encrypt(plain, pw, manifestSum)
              Archive(
                manifest = manifest,
                data = Map.empty,
                blobs = None,
                encrypted = Some(
                  EncryptedEnvelope(
                    sealedPayload.algorithm,
                    sealedPayload.kdfIterations,
                    sealedPayload.saltB64,
                    sealedPayload.ivB64,
                    sealedPayload.ciphertextB64,
                    sealedPayload.manifestChecksum
                  )
                )
              )
          }
          size = archive.asJson.noSpaces.length.toLong
          res <- MutationBoundary
            .auditedResult(p, "backup.export", "export_job")(
              BackupRepo
                .recordExportJob(
                  p.userId,
                  manifest.hcursor.get[Json]("object_counts").getOrElse(Json.obj()),
                  manifest,
                  size,
                  p.tenantId
                )
                .map(job => ExportResult(job, manifest, archive))
            )(
              targetIdOf = r => Some(r.jobId),
              detailOf = r =>
                Json.obj(
                  "encrypted" -> passphraseOpt.isDefined.asJson,
                  "blobCount" -> blobSums.size.asJson,
                  "objectCounts" -> r.manifest.hcursor.get[Json]("object_counts").getOrElse(Json.obj())
                )
            )
            .transact(xa)
          _ = Observability.recordBackup("export", ok = true)
        } yield Right(res): Out[ExportResult]
        prog.onError(_ => IO(Observability.recordBackup("export", ok = false)))
      }
    }
  }

  def validate(xa: Transactor[IO], p: Principal, r: ValidateReq): IO[Out[ValidateResult]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        if (!a.can(viewA)) (Left(forbidden): Out[ValidateResult]).pure[ConnectionIO]
        else {
          openArchivePayload(r.archive, r.passphrase) match {
            case Left(cryptoErr) =>
              (Right(ValidateResult(valid = false, List(cryptoErr))): Out[ValidateResult]).pure[ConnectionIO]
            case Right((data, blobsOpt)) =>
              computeActualBlobChecksums(blobsOpt) match {
                case Left(blobDecodeErr) =>
                  (Right(ValidateResult(valid = false, List(blobDecodeErr))): Out[ValidateResult]).pure[ConnectionIO]
                case Right(actualBlobSums) =>
                  val (ok, errors) =
                    BackupService.validate(data, r.archive.manifest, BackupService.schemaVersion, actualBlobSums)
                  val manifestTenant = r.archive.manifest.hcursor.get[String]("tenant_id").toOption
                  BackupRepo.validateTenancy(manifestTenant, data, p.tenantId).map { tenantErrs =>
                    val allErrors = errors ++ tenantErrs
                    Right(ValidateResult(ok && tenantErrs.isEmpty, allErrors)): Out[ValidateResult]
                  }
              }
          }
        }
      }
      .transact(xa)

  def restore(xa: Transactor[IO], p: Principal, r: RestoreReq): IO[Out[RestoreResult]] =
    restoreWithStore(xa, None, p, r)

  def restoreWithStore(
      xa: Transactor[IO],
      storeOpt: Option[ObjectStore],
      p: Principal,
      r: RestoreReq
  ): IO[Out[RestoreResult]] = {
    if (r.mode != "dry_run" && r.mode != "full") IO.pure(Left(badReq("mode must be dry_run or full")))
    else {
      Authz.forUser(p.userId, p.role, p.tenantId).transact(xa).flatMap { a =>
        if (!a.can(restoreA))
          MutationBoundary
            .deny[ApiError, RestoreResult](
              p,
              s"backup.restore.${r.mode}",
              "restore_job",
              detail = Json.obj("mode" -> r.mode.asJson),
              err = forbidden
            )
            .transact(xa)
        else {
          openArchivePayload(r.archive, r.passphrase) match {
            case Left(cryptoErr) =>
              Observability.recordBackup(r.mode, ok = false)
              IO.pure(Left(invalid(cryptoErr)))
            case Right((data, blobsOpt)) =>
              computeActualBlobChecksums(blobsOpt) match {
                case Left(blobErr) =>
                  Observability.recordBackup(r.mode, ok = false)
                  IO.pure(Left(invalid(blobErr)))
                case Right(actualBlobSums) =>
                  val (ok, valErrors) =
                    BackupService.validate(data, r.archive.manifest, BackupService.schemaVersion, actualBlobSums)
                  val manifestTenant = r.archive.manifest.hcursor.get[String]("tenant_id").toOption
                  if (!ok) {
                    Observability.recordBackup(r.mode, ok = false)
                    IO.pure(Left(invalid(s"Archive failed validation: ${valErrors.mkString("; ")}")))
                  } else {
                    BackupRepo.validateTenancy(manifestTenant, data, p.tenantId).transact(xa).flatMap { tenantErrs =>
                      if (tenantErrs.nonEmpty) {
                        Observability.recordBackup(r.mode, ok = false)
                        IO.pure(Left(crossTenant))
                      } else if (r.mode == "dry_run") {
                        val plan = BackupRepo.tables
                          .flatMap(t => data.get(t).map(j => t -> j.asArray.map(_.size.toLong).getOrElse(0L)))
                          .toMap
                        val blobPlanCount = blobsOpt.map(_.size)
                        MutationBoundary
                          .auditedResult(p, "backup.restore.dry_run", "restore_job")(
                            BackupRepo.recordRestoreJob(p.userId, "dry_run", plan.asJson, p.tenantId)
                          )(
                            targetIdOf = jobId => Some(jobId),
                            detailOf = _ => Json.obj("mode" -> "dry_run".asJson, "wouldApply" -> plan.asJson)
                          )
                          .transact(xa)
                          .flatTap(_ => IO(Observability.recordBackup("dry_run", ok = true)))
                          .as(
                            Right(
                              RestoreResult("dry_run", Map.empty, plan, None, blobPlanCount)
                            ): Out[RestoreResult]
                          )
                      } else {
                        val restoreBlobsIO: IO[Option[Int]] = (storeOpt, blobsOpt) match {
                          case (Some(st), Some(entries)) =>
                            entries
                              .traverse { b =>
                                st.exists(b.key).flatMap {
                                  case true => IO.pure(0)
                                  case false =>
                                    val bytes = Base64.getDecoder.decode(b.contentB64)
                                    st.put(b.key, b.contentType, bytes).as(1)
                                }
                              }
                              .map(counts => Some(counts.sum))
                          case (_, Some(_)) => IO.pure(Some(0))
                          case _ => IO.pure(None)
                        }
                        for {
                          blobsRestored <- restoreBlobsIO
                          rr <- MutationBoundary
                            .auditedResult(p, "backup.restore.full", "restore_job")(
                              for {
                                applied <- BackupRepo.tables
                                  .traverse { t =>
                                    data.get(t) match {
                                      case Some(rows) => BackupRepo.restoreTable(t, rows, p.tenantId).map(n => t -> n)
                                      case None => (t -> 0).pure[ConnectionIO]
                                    }
                                  }
                                  .map(_.toMap)
                                _ <- BackupRepo.restoreDeferredLinks(data, p.tenantId)
                                jobId <- BackupRepo.recordRestoreJob(p.userId, "full", applied.asJson, p.tenantId)
                              } yield (jobId, RestoreResult("full", applied, Map.empty, blobsRestored, None))
                            )(
                              targetIdOf = { case (jobId, _) => Some(jobId) },
                              detailOf = { case (_, rr) =>
                                Json.obj(
                                  "mode" -> "full".asJson,
                                  "blobsRestored" -> rr.blobsRestored.asJson,
                                  "applied" -> rr.applied.asJson
                                )
                              }
                            )
                            .transact(xa)
                          _ = Observability.recordBackup("full", ok = true)
                        } yield Right(rr._2): Out[RestoreResult]
                      }
                    }
                  }
              }
          }
        }
      }
    }
  }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val exportEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "backup" / "export")
    .in(stringBody)
    .errorOut(err)
    .out(jsonBody[ExportResult])
    .summary("Run a full tenant-scoped export (89 durable tables + S3 blobs + optional AES-256-GCM encryption)")

  val validateEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "backup" / "validate")
    .in(jsonBody[ValidateReq])
    .errorOut(err)
    .out(jsonBody[ValidateResult])
    .summary("Validate an archive (decryption + SHA-256 section/blob checksums + schema compat + tenant check)")

  val restoreEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "backup" / "restore")
    .in(jsonBody[RestoreReq])
    .errorOut(err)
    .out(jsonBody[RestoreResult])
    .summary("Restore (dry_run reports plan; full replays relational rows + S3 blobs in dependency order)")

  def serverEndpoints(
      a: Auth,
      xa: Transactor[IO],
      storeOpt: Option[ObjectStore] = None
  ): List[ServerEndpoint[Any, IO]] = List(
    exportEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic { p => (rawBody: String) =>
        val parsed: Either[(StatusCode, ApiError), ExportReq] =
          if (rawBody.trim.isEmpty) Right(ExportReq())
          else jsonDecode[ExportReq](rawBody).left.map(e => badReq(s"invalid JSON body: ${e.getMessage}"))
        parsed match {
          case Left(error) => IO.pure(Left(error))
          case Right(req) => exportWithStore(xa, storeOpt, p, req)
        }
      },
    validateEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: ValidateReq) => validate(xa, p, r)),
    restoreEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: RestoreReq) => restoreWithStore(xa, storeOpt, p, r))
  )

  val endpoints: List[AnyEndpoint] = List(exportEndpoint, validateEndpoint, restoreEndpoint)
}
