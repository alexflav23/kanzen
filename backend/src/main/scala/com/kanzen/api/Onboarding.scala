package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Action, Actions, Authz}
import com.kanzen.onboarding.{CsvParser, ImportBatchRecord, ImportRowRecord, OnboardingRepo}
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

/** F24 / F32 / #30 — Bulk CSV/tabular onboarding staging, column mapping, deterministic scope/duplicate/schema
  * validation, explicit human-confirmed resumable/idempotent commit, and safe tenant-scoped undo.
  */
object Onboarding {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class ImportBatchView(
      id: UUID,
      targetDomain: String,
      filename: String,
      headers: List[String],
      columnMapping: Map[String, String],
      status: String,
      summaryReport: Json,
      idempotencyKey: Option[String],
      createdBy: UUID,
      committedAt: Option[String],
      undoneAt: Option[String],
      createdAt: String
  )

  final case class ImportRowView(
      id: UUID,
      batchId: UUID,
      rowNumber: Int,
      rawData: Map[String, String],
      normalizedData: Json,
      validationErrors: List[String],
      duplicateOfId: Option[UUID],
      duplicateReason: Option[String],
      resolution: String,
      committedEntityId: Option[UUID]
  )

  final case class ImportBatchDetailView(
      batch: ImportBatchView,
      rows: List[ImportRowView],
      canonicalFields: List[String]
  )

  final case class UploadImportReq(
      targetDomain: String,
      filename: String,
      csvContent: String,
      idempotencyKey: Option[String] = None
  )

  final case class ApplyMappingReq(columnMapping: Map[String, String])

  final case class UpdateImportRowReq(
      rawData: Option[Map[String, String]] = None,
      resolution: Option[String] = None
  )

  final case class CommitImportReq(confirmed: Boolean, idempotencyKey: Option[String] = None)
  final case class CommitImportResult(
      batch: ImportBatchView,
      alreadyCommitted: Boolean
  )

  final case class UndoImportResult(
      batch: ImportBatchView,
      revertedCount: Int
  )

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to bulk onboarding for this domain"))
  private val notFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "Import batch or row not found."))
  private def badReq(m: String): (StatusCode, ApiError) =
    (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private def conflict(m: String): (StatusCode, ApiError) =
    (StatusCode.Conflict, ApiError(409, "conflict", m))

  private def writeActionFor(domain: String): Action = domain match {
    case "assets" => Actions.byKey("asset:create")
    case "vendors" => Actions.byKey("vendor:create")
    case "products" => Actions.byKey("product:create")
    case "people" => Actions.byKey("person:create")
    case _ => Actions.byKey("asset:create")
  }

  private def readActionFor(domain: String): Action = domain match {
    case "assets" => Actions.byKey("asset:view")
    case "vendors" => Actions.byKey("vendor:view")
    case "products" => Actions.byKey("product:view")
    case "people" => Actions.byKey("person:view")
    case _ => Actions.byKey("asset:view")
  }

  private def bv(b: ImportBatchRecord): ImportBatchView =
    ImportBatchView(
      b.id,
      b.targetDomain,
      b.filename,
      b.headers,
      b.columnMapping,
      b.status,
      b.summaryReport,
      b.idempotencyKey,
      b.createdBy,
      b.committedAt,
      b.undoneAt,
      b.createdAt
    )

  private def rv(r: ImportRowRecord): ImportRowView =
    ImportRowView(
      r.id,
      r.batchId,
      r.rowNumber,
      r.rawData,
      r.normalizedData,
      r.validationErrors,
      r.duplicateOfId,
      r.duplicateReason,
      r.resolution,
      r.committedEntityId
    )

  def listBatches(xa: Transactor[IO], p: Principal): IO[Out[List[ImportBatchView]]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        val anyRead = OnboardingRepo.SupportedDomains.exists(d => a.can(readActionFor(d)))
        if (!anyRead) (Left(forbidden): Out[List[ImportBatchView]]).pure[ConnectionIO]
        else
          OnboardingRepo.listBatches(p.tenantId).map { batches =>
            val allowed = batches.filter(b => a.can(readActionFor(b.targetDomain)))
            Right(allowed.map(bv)): Out[List[ImportBatchView]]
          }
      }
      .transact(xa)

  def getBatch(xa: Transactor[IO], p: Principal, batchId: UUID): IO[Out[ImportBatchDetailView]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        OnboardingRepo.getBatch(batchId, p.tenantId).flatMap {
          case None => (Left(notFound): Out[ImportBatchDetailView]).pure[ConnectionIO]
          case Some(batch) if !a.can(readActionFor(batch.targetDomain)) =>
            (Left(forbidden): Out[ImportBatchDetailView]).pure[ConnectionIO]
          case Some(batch) =>
            OnboardingRepo.listRows(batchId, p.tenantId).map { rows =>
              Right(
                ImportBatchDetailView(
                  bv(batch),
                  rows.map(rv),
                  CsvParser.canonicalFieldsFor(batch.targetDomain)
                )
              ): Out[ImportBatchDetailView]
            }
        }
      }
      .transact(xa)

  def stageImport(xa: Transactor[IO], p: Principal, req: UploadImportReq): IO[Out[ImportBatchDetailView]] = {
    val dom = req.targetDomain.trim.toLowerCase
    val fname = req.filename.trim
    if (!OnboardingRepo.SupportedDomains.contains(dom))
      IO.pure(
        Left(badReq(s"targetDomain must be one of ${OnboardingRepo.SupportedDomains.toList.sorted.mkString(", ")}"))
      )
    else if (fname.isEmpty)
      IO.pure(Left(badReq("filename is required")))
    else
      CsvParser.parse(req.csvContent) match {
        case Left(parseErr) => IO.pure(Left(badReq(parseErr)))
        case Right(parsed) =>
          val detail = Json.obj(
            "targetDomain" -> dom.asJson,
            "filename" -> fname.asJson,
            "rowCount" -> parsed.rows.size.asJson
          )
          val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { a =>
            if (!a.can(writeActionFor(dom)))
              MutationBoundary.deny[ApiError, ImportBatchDetailView](
                p,
                "onboarding.stage_import",
                "bulk_import_batch",
                detail = detail,
                err = forbidden
              )
            else
              MutationBoundary
                .auditedResult(p, "onboarding.stage_import", "bulk_import_batch")(
                  for {
                    batch <- OnboardingRepo.stageBatch(p.tenantId, p.userId, dom, fname, parsed, req.idempotencyKey)
                    rows <- OnboardingRepo.listRows(batch.id, p.tenantId)
                  } yield ImportBatchDetailView(
                    bv(batch),
                    rows.map(rv),
                    CsvParser.canonicalFieldsFor(dom)
                  )
                )(
                  targetIdOf = d => Some(d.batch.id),
                  detailOf = d => detail.deepMerge(Json.obj("batchId" -> d.batch.id.asJson))
                )
                .map(Right(_): Out[ImportBatchDetailView])
          }
          tx.transact(xa)
      }
  }

  def applyMapping(
      xa: Transactor[IO],
      p: Principal,
      batchId: UUID,
      req: ApplyMappingReq
  ): IO[Out[ImportBatchDetailView]] = {
    val tx = for {
      a <- Authz.forUser(p.userId, p.role, p.tenantId)
      batchOpt <- OnboardingRepo.getBatch(batchId, p.tenantId)
      res <- batchOpt match {
        case None => (Left(notFound): Out[ImportBatchDetailView]).pure[ConnectionIO]
        case Some(batch) if !a.can(writeActionFor(batch.targetDomain)) =>
          MutationBoundary.deny[ApiError, ImportBatchDetailView](
            p,
            "onboarding.apply_mapping",
            "bulk_import_batch",
            Some(batchId),
            err = forbidden
          )
        case Some(batch) if batch.status == "committed" || batch.status == "undone" =>
          (Left(conflict(s"Cannot remap a ${batch.status} import batch")): Out[ImportBatchDetailView])
            .pure[ConnectionIO]
        case Some(batch) =>
          OnboardingRepo.applyMappingAndValidate(batchId, req.columnMapping, p.userId, p.tenantId).flatMap {
            case None => (Left(notFound): Out[ImportBatchDetailView]).pure[ConnectionIO]
            case Some((updatedBatch, rows)) =>
              val errCount = rows.count(_.validationErrors.nonEmpty)
              val dupCount = rows.count(_.duplicateReason.isDefined)
              val out = ImportBatchDetailView(
                bv(updatedBatch),
                rows.map(rv),
                CsvParser.canonicalFieldsFor(batch.targetDomain)
              )
              MutationBoundary
                .audited(
                  p,
                  "onboarding.apply_mapping",
                  "bulk_import_batch",
                  Some(batchId),
                  Json.obj(
                    "mappedColumns" -> req.columnMapping.size.asJson,
                    "errorRowCount" -> errCount.asJson,
                    "duplicateRowCount" -> dupCount.asJson
                  )
                )(out.pure[ConnectionIO])
                .map(Right(_): Out[ImportBatchDetailView])
          }
      }
    } yield res
    tx.transact(xa)
  }

  def updateRow(
      xa: Transactor[IO],
      p: Principal,
      batchId: UUID,
      rowId: UUID,
      req: UpdateImportRowReq
  ): IO[Out[ImportRowView]] =
    if (req.resolution.exists(r => !OnboardingRepo.SupportedResolutions.contains(r)))
      IO.pure(
        Left(badReq(s"resolution must be one of ${OnboardingRepo.SupportedResolutions.toList.sorted.mkString(", ")}"))
      )
    else {
      val tx = for {
        a <- Authz.forUser(p.userId, p.role, p.tenantId)
        batchOpt <- OnboardingRepo.getBatch(batchId, p.tenantId)
        res <- batchOpt match {
          case None => (Left(notFound): Out[ImportRowView]).pure[ConnectionIO]
          case Some(batch) if !a.can(writeActionFor(batch.targetDomain)) =>
            MutationBoundary.deny[ApiError, ImportRowView](
              p,
              "onboarding.update_row",
              "bulk_import_row",
              Some(rowId),
              err = forbidden
            )
          case Some(batch) if batch.status == "committed" || batch.status == "undone" =>
            (Left(conflict(s"Cannot edit rows in a ${batch.status} import batch")): Out[ImportRowView])
              .pure[ConnectionIO]
          case Some(_) =>
            OnboardingRepo.updateRow(batchId, rowId, req.rawData, req.resolution, p.userId, p.tenantId).flatMap {
              case None => (Left(notFound): Out[ImportRowView]).pure[ConnectionIO]
              case Some(updated) =>
                val out = rv(updated)
                MutationBoundary
                  .audited(
                    p,
                    "onboarding.update_row",
                    "bulk_import_row",
                    Some(rowId),
                    Json.obj(
                      "batchId" -> batchId.asJson,
                      "rowNumber" -> out.rowNumber.asJson,
                      "resolution" -> out.resolution.asJson
                    )
                  )(out.pure[ConnectionIO])
                  .map(Right(_): Out[ImportRowView])
            }
        }
      } yield res
      tx.transact(xa)
    }

  def commitBatch(
      xa: Transactor[IO],
      p: Principal,
      batchId: UUID,
      req: CommitImportReq
  ): IO[Out[CommitImportResult]] =
    if (!req.confirmed)
      IO.pure(
        Left(badReq("Explicit human confirmation (confirmed=true) is required before committing bulk onboarding."))
      )
    else {
      val tx = for {
        a <- Authz.forUser(p.userId, p.role, p.tenantId)
        batchOpt <- OnboardingRepo.getBatch(batchId, p.tenantId)
        res <- batchOpt match {
          case None => (Left(notFound): Out[CommitImportResult]).pure[ConnectionIO]
          case Some(batch) if !a.can(writeActionFor(batch.targetDomain)) =>
            MutationBoundary.deny[ApiError, CommitImportResult](
              p,
              "onboarding.commit_import",
              "bulk_import_batch",
              Some(batchId),
              err = forbidden
            )
          case Some(_) =>
            OnboardingRepo.commitBatch(batchId, p.userId, p.tenantId).flatMap {
              case Left("not_found") => (Left(notFound): Out[CommitImportResult]).pure[ConnectionIO]
              case Left(msg) if msg.startsWith("conflict:") =>
                (Left(conflict(msg.stripPrefix("conflict:"))): Out[CommitImportResult]).pure[ConnectionIO]
              case Left(msg) =>
                (Left(badReq(msg.stripPrefix("bad_request:"))): Out[CommitImportResult]).pure[ConnectionIO]
              case Right((committedBatch, alreadyCommitted)) =>
                val out = CommitImportResult(bv(committedBatch), alreadyCommitted)
                MutationBoundary
                  .audited(
                    p,
                    "onboarding.commit_import",
                    "bulk_import_batch",
                    Some(batchId),
                    Json.obj(
                      "alreadyCommitted" -> alreadyCommitted.asJson,
                      "summaryReport" -> committedBatch.summaryReport
                    )
                  )(out.pure[ConnectionIO])
                  .map(Right(_): Out[CommitImportResult])
            }
        }
      } yield res
      tx.transact(xa)
    }

  def undoBatch(xa: Transactor[IO], p: Principal, batchId: UUID): IO[Out[UndoImportResult]] = {
    val tx = for {
      a <- Authz.forUser(p.userId, p.role, p.tenantId)
      batchOpt <- OnboardingRepo.getBatch(batchId, p.tenantId)
      res <- batchOpt match {
        case None => (Left(notFound): Out[UndoImportResult]).pure[ConnectionIO]
        case Some(batch) if !a.can(writeActionFor(batch.targetDomain)) =>
          MutationBoundary.deny[ApiError, UndoImportResult](
            p,
            "onboarding.undo_import",
            "bulk_import_batch",
            Some(batchId),
            err = forbidden
          )
        case Some(_) =>
          OnboardingRepo.undoBatch(batchId, p.userId, p.tenantId).flatMap {
            case Left("not_found") => (Left(notFound): Out[UndoImportResult]).pure[ConnectionIO]
            case Left(msg) =>
              (Left(conflict(msg.stripPrefix("conflict:"))): Out[UndoImportResult]).pure[ConnectionIO]
            case Right((undoneBatch, revertedCount)) =>
              val out = UndoImportResult(bv(undoneBatch), revertedCount)
              MutationBoundary
                .audited(
                  p,
                  "onboarding.undo_import",
                  "bulk_import_batch",
                  Some(batchId),
                  Json.obj("revertedCount" -> revertedCount.asJson)
                )(out.pure[ConnectionIO])
                .map(Right(_): Out[UndoImportResult])
          }
      }
    } yield res
    tx.transact(xa)
  }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val listEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "onboarding" / "imports")
    .errorOut(err)
    .out(jsonBody[List[ImportBatchView]])
    .summary("List bulk CSV import batches in the tenant")

  val detailEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "onboarding" / "imports" / path[UUID]("id"))
    .errorOut(err)
    .out(jsonBody[ImportBatchDetailView])
    .summary("Get staged/committed bulk CSV import batch with rows and summary report")

  val uploadEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "onboarding" / "imports")
    .in(jsonBody[UploadImportReq])
    .errorOut(err)
    .out(jsonBody[ImportBatchDetailView])
    .summary("Upload CSV into an isolated staged bulk import batch")

  val mappingEndpoint = sttp.tapir.endpoint.patch
    .securityIn(bearer)
    .in("api" / "onboarding" / "imports" / path[UUID]("id") / "mapping")
    .in(jsonBody[ApplyMappingReq])
    .errorOut(err)
    .out(jsonBody[ImportBatchDetailView])
    .summary("Apply column mapping and run deterministic validation + duplicate detection")

  val updateRowEndpoint = sttp.tapir.endpoint.patch
    .securityIn(bearer)
    .in("api" / "onboarding" / "imports" / path[UUID]("id") / "rows" / path[UUID]("rowId"))
    .in(jsonBody[UpdateImportRowReq])
    .errorOut(err)
    .out(jsonBody[ImportRowView])
    .summary("Inline row correction or import/skip/update_existing resolution toggle")

  val commitEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "onboarding" / "imports" / path[UUID]("id") / "commit")
    .in(jsonBody[CommitImportReq])
    .errorOut(err)
    .out(jsonBody[CommitImportResult])
    .summary("Confirm and commit a validated bulk import batch (idempotent & resumable)")

  val undoEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "onboarding" / "imports" / path[UUID]("id") / "undo")
    .errorOut(err)
    .out(jsonBody[UndoImportResult])
    .summary("Undo a committed bulk import batch within the tenant")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    listEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => listBatches(xa, p)),
    detailEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => getBatch(xa, p, id)),
    uploadEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: UploadImportReq) => stageImport(xa, p, r)),
    mappingEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => applyMapping(xa, p, id, r) }),
    updateRowEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, rid, r) => updateRow(xa, p, id, rid, r) }),
    commitEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => commitBatch(xa, p, id, r) }),
    undoEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => undoBatch(xa, p, id))
  )

  val endpoints: List[AnyEndpoint] = List(
    listEndpoint,
    detailEndpoint,
    uploadEndpoint,
    mappingEndpoint,
    updateRowEndpoint,
    commitEndpoint,
    undoEndpoint
  )
}
