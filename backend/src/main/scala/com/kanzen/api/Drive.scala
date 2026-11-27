package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.docs.{Document, DocumentRepo}
import com.kanzen.drive.{DriveClient, DriveExportRow, DriveFileSummary, DriveProvenanceRow, DriveRepo, DriveScopes}
import com.kanzen.property.PropertyRepo
import com.kanzen.s3.ObjectStore
import com.kanzen.workspace.{PermanentIntegrationError, RetryableIntegrationError, WorkspaceNotConnected}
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

/** Issue #27 — Google Drive read/import (`drive.readonly`) & idempotent export (`drive.file`) API.
  *
  * Strictly tenant-scoped, RBAC-gated (`document:view` for browse, `document:upload`/`document:edit` for
  * import/export), visibility-enforced (`principal_private` restricted to `principal`), and audited via
  * `MutationBoundary`.
  */
object Drive {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  private val viewA = Actions.byKey("document:view")
  private val uploadA = Actions.byKey("document:upload")
  private val editA = Actions.byKey("document:edit")

  final case class DriveFileView(
      id: String,
      name: String,
      mimeType: String,
      sizeBytes: Option[Long],
      headRevisionId: String,
      webViewLink: String,
      modifiedTime: Option[String]
  )

  final case class DriveFilesResponse(
      requiredScopes: List[String],
      files: List[DriveFileView]
  )

  final case class DriveProvenanceView(
      id: UUID,
      documentId: UUID,
      driveFileId: String,
      driveRevision: String,
      driveName: String,
      mimeType: Option[String],
      sourceUrl: String,
      sourceAccount: String,
      retrievedAt: String
  )

  final case class ImportDriveReq(
      fileId: String,
      category: Option[String] = None,
      visibility: Option[String] = None,
      propertyId: Option[UUID] = None
  )

  final case class DriveImportResult(
      document: Documents.DocumentView,
      provenance: DriveProvenanceView,
      deduped: Boolean
  )

  final case class ExportDriveReq(
      documentId: UUID,
      destinationFolder: String,
      forceNewVersion: Option[Boolean] = None
  )

  final case class DriveExportView(
      id: UUID,
      documentId: UUID,
      destinationFolder: String,
      exportName: String,
      versionNo: Int,
      driveFileId: Option[String],
      driveWebUrl: Option[String],
      status: String,
      lastError: Option[String],
      retryAfterSec: Option[Int],
      updatedAt: String
  )

  final case class DriveExportResult(
      exportRecord: DriveExportView,
      deduped: Boolean
  )

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "not permitted on Google Drive / documents"))
  private val notFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "Document or Drive resource not found."))
  private def badReq(m: String): (StatusCode, ApiError) =
    (StatusCode.BadRequest, ApiError(400, "bad_request", m))

  private def mapUpstreamError(e: Throwable): (StatusCode, ApiError) = e match {
    case _: WorkspaceNotConnected =>
      (
        StatusCode.BadRequest,
        ApiError(400, "workspace_not_connected", "Connect Google Workspace before using Google Drive.")
      )
    case PermanentIntegrationError(_, 401, msg) =>
      (
        StatusCode.Unauthorized,
        ApiError(401, "drive_auth_expired", s"Google Drive authorization invalid or expired: $msg")
      )
    case PermanentIntegrationError(_, 403, msg) =>
      (
        StatusCode.Forbidden,
        ApiError(403, "drive_access_revoked", s"Google Drive access revoked or insufficient scope: $msg")
      )
    case PermanentIntegrationError(_, 404, msg) =>
      (StatusCode.NotFound, ApiError(404, "drive_not_found", msg))
    case PermanentIntegrationError(_, code, msg) =>
      (StatusCode.unsafeApply(code), ApiError(code, "drive_error", msg))
    case RetryableIntegrationError(_, Some(429), msg, retryAfter) =>
      val hint = retryAfter.fold("")(s => s" (retry after ${s}s)")
      (
        StatusCode.TooManyRequests,
        ApiError(429, "drive_rate_limited", s"Google Drive rate limit or quota reached: $msg$hint")
      )
    case RetryableIntegrationError(_, _, msg, retryAfter) =>
      val hint = retryAfter.fold("")(s => s" (retry after ${s}s)")
      (
        StatusCode.ServiceUnavailable,
        ApiError(503, "drive_unavailable", s"Google Drive temporarily unavailable: $msg$hint")
      )
    case other =>
      (StatusCode.BadGateway, ApiError(502, "drive_error", Option(other.getMessage).getOrElse("Drive request failed")))
  }

  private def visibleTo(p: Principal, d: Document, scoped: Set[UUID]): Boolean =
    (d.visibility != "principal_private" || p.role == "principal") &&
      d.propertyId.forall(scoped.contains)

  private def toDocView(d: Document): Documents.DocumentView =
    Documents.DocumentView(
      d.id,
      d.name,
      d.category,
      d.contentType,
      d.sizeBytes,
      d.sha256,
      d.visibility,
      d.source,
      d.propertyId,
      d.immutable,
      d.createdAt
    )

  private def toProvView(r: DriveProvenanceRow): DriveProvenanceView =
    DriveProvenanceView(
      id = r.id,
      documentId = r.documentId,
      driveFileId = r.driveFileId,
      driveRevision = r.driveRevision,
      driveName = r.driveName,
      mimeType = r.mimeType,
      sourceUrl = r.sourceUrl,
      sourceAccount = r.sourceAccount,
      retrievedAt = r.retrievedAt.toString
    )

  private def toExpView(r: DriveExportRow): DriveExportView =
    DriveExportView(
      id = r.id,
      documentId = r.documentId,
      destinationFolder = r.destinationFolder,
      exportName = r.exportName,
      versionNo = r.versionNo,
      driveFileId = r.driveFileId,
      driveWebUrl = r.driveWebUrl,
      status = r.status,
      lastError = r.lastError,
      retryAfterSec = r.retryAfterSec,
      updatedAt = r.updatedAt.toString
    )

  private def toFileView(f: DriveFileSummary): DriveFileView =
    DriveFileView(f.id, f.name, f.mimeType, f.sizeBytes, f.headRevisionId, f.webViewLink, f.modifiedTime)

  private def extOf(name: String): String = {
    val i = name.lastIndexOf('.')
    if (i > 0 && i < name.length - 1) name.substring(i + 1).toLowerCase.replaceAll("[^a-z0-9]", "").take(8) else "bin"
  }

  def listFiles(
      xa: Transactor[IO],
      drive: DriveClient,
      p: Principal,
      q: Option[String]
  ): IO[Out[DriveFilesResponse]] =
    Authz.forUser(p.userId, p.role, p.tenantId).transact(xa).flatMap { authz =>
      if (!authz.can(viewA)) IO.pure(Left(forbidden))
      else
        drive
          .listFiles(p.tenantId, p.email, q)
          .map(fs =>
            Right(
              DriveFilesResponse(
                requiredScopes = List(DriveScopes.Readonly, DriveScopes.PerFileExport),
                files = fs.map(toFileView)
              )
            ): Out[DriveFilesResponse]
          )
          .recover { case e => Left(mapUpstreamError(e)) }
    }

  def listProvenance(
      xa: Transactor[IO],
      p: Principal,
      documentId: Option[UUID]
  ): IO[Out[List[DriveProvenanceView]]] =
    (for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
      rows <-
        if (authz.can(viewA)) DriveRepo.listProvenance(p.tenantId, documentId)
        else List.empty[DriveProvenanceRow].pure[ConnectionIO]
      visibleDocs <- rows.traverse(r => DocumentRepo.find(r.documentId, p.tenantId).map(d => (r, d)))
    } yield
      if (!authz.can(viewA)) Left(forbidden): Out[List[DriveProvenanceView]]
      else
        Right(
          visibleDocs.collect { case (r, Some(doc)) if visibleTo(p, doc, scoped) => toProvView(r) }
        ): Out[List[DriveProvenanceView]]).transact(xa)

  def listExports(
      xa: Transactor[IO],
      p: Principal,
      documentId: Option[UUID]
  ): IO[Out[List[DriveExportView]]] =
    (for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
      rows <-
        if (authz.can(viewA)) DriveRepo.listExports(p.tenantId, documentId)
        else List.empty[DriveExportRow].pure[ConnectionIO]
      visibleDocs <- rows.traverse(r => DocumentRepo.find(r.documentId, p.tenantId).map(d => (r, d)))
    } yield
      if (!authz.can(viewA)) Left(forbidden): Out[List[DriveExportView]]
      else
        Right(
          visibleDocs.collect { case (r, Some(doc)) if visibleTo(p, doc, scoped) => toExpView(r) }
        ): Out[List[DriveExportView]]).transact(xa)

  def importFile(
      xa: Transactor[IO],
      store: ObjectStore,
      drive: DriveClient,
      p: Principal,
      req: ImportDriveReq
  ): IO[Out[DriveImportResult]] = {
    val fileId = req.fileId.trim
    val category = req.category.map(_.trim).filter(_.nonEmpty).getOrElse("other")
    val visibility = req.visibility.map(_.trim).filter(_.nonEmpty).getOrElse("household")
    if (fileId.isEmpty) IO.pure(Left(badReq("fileId is required")))
    else {
      val precheck: ConnectionIO[Out[Set[UUID]]] = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
        res <-
          if (!authz.can(uploadA) || (visibility == "principal_private" && p.role != "principal"))
            MutationBoundary.deny[ApiError, Set[UUID]](
              p,
              "drive.import",
              "document",
              detail = Json.obj("driveFileId" -> fileId.asJson, "visibility" -> visibility.asJson),
              err = forbidden
            )
          else if (req.propertyId.exists(pid => !scoped.contains(pid)))
            (Left(notFound): Out[Set[UUID]]).pure[ConnectionIO]
          else
            (Right(scoped): Out[Set[UUID]]).pure[ConnectionIO]
      } yield res

      precheck.transact(xa).flatMap {
        case Left(err) => IO.pure(Left(err))
        case Right(scoped) =>
          drive.downloadFile(p.tenantId, p.email, fileId).attempt.flatMap {
            case Left(e) => IO.pure(Left(mapUpstreamError(e)))
            case Right(downloaded) =>
              val meta = downloaded.meta
              val checkExisting: ConnectionIO[Option[(Document, DriveProvenanceRow)]] =
                DriveRepo.findProvenance(p.tenantId, meta.id, meta.headRevisionId).flatMap {
                  case None => Option.empty[(Document, DriveProvenanceRow)].pure[ConnectionIO]
                  case Some(prov) =>
                    DocumentRepo
                      .find(prov.documentId, p.tenantId)
                      .map(_.filter(d => visibleTo(p, d, scoped)).map((_, prov)))
                }

              checkExisting.transact(xa).flatMap {
                case Some((existingDoc, existingProv)) =>
                  MutationBoundary
                    .audited(
                      p,
                      "drive.import",
                      "document",
                      Some(existingDoc.id),
                      Json.obj(
                        "driveFileId" -> meta.id.asJson,
                        "driveRevision" -> meta.headRevisionId.asJson,
                        "deduped" -> true.asJson
                      )
                    )(
                      DriveImportResult(toDocView(existingDoc), toProvView(existingProv), deduped = true)
                        .pure[ConnectionIO]
                    )
                    .transact(xa)
                    .map(Right(_))
                case None =>
                  val sha = ObjectStore.sha256Hex(downloaded.bytes)
                  val docId = UUID.randomUUID()
                  val s3Key = s"tenants/${p.tenantId}/drive/$docId/original.${extOf(downloaded.resolvedFilename)}"
                  store.put(s3Key, downloaded.resolvedContentType, downloaded.bytes) *>
                    MutationBoundary
                      .auditedResult(p, "drive.import", "document")(
                        for {
                          doc <- DocumentRepo.insert(
                            docId,
                            p.userId,
                            p.tenantId,
                            downloaded.resolvedFilename,
                            category,
                            Some(downloaded.resolvedContentType),
                            Some(downloaded.bytes.length.toLong),
                            s3Key,
                            sha,
                            visibility,
                            "import",
                            req.propertyId
                          )
                          prov <- DriveRepo.insertProvenance(
                            tenantId = p.tenantId,
                            documentId = doc.id,
                            driveFileId = meta.id,
                            driveRevision = meta.headRevisionId,
                            driveName = meta.name,
                            mimeType = Some(meta.mimeType),
                            sourceUrl = meta.webViewLink,
                            sourceAccount = p.email,
                            importedBy = p.userId
                          )
                        } yield DriveImportResult(toDocView(doc), toProvView(prov), deduped = false)
                      )(
                        targetIdOf = r => Some(r.document.id),
                        detailOf = r =>
                          Json.obj(
                            "driveFileId" -> meta.id.asJson,
                            "driveRevision" -> meta.headRevisionId.asJson,
                            "sourceUrl" -> meta.webViewLink.asJson,
                            "sha256" -> r.document.sha256.asJson
                          )
                      )
                      .transact(xa)
                      .map(Right(_))
              }
          }
      }
    }
  }

  def exportDocument(
      xa: Transactor[IO],
      store: ObjectStore,
      drive: DriveClient,
      p: Principal,
      req: ExportDriveReq
  ): IO[Out[DriveExportResult]] = {
    val folder = req.destinationFolder.trim
    val forceNew = req.forceNewVersion.contains(true)
    if (folder.isEmpty) IO.pure(Left(badReq("destinationFolder is required")))
    else {
      val loadTx: ConnectionIO[Out[(Document, Option[DriveExportRow])]] = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
        docOpt <- DocumentRepo.find(req.documentId, p.tenantId)
        latestExp <- DriveRepo.findLatestExport(p.tenantId, req.documentId, folder)
        res <- docOpt.filter(d => visibleTo(p, d, scoped)) match {
          case None =>
            if (!authz.can(editA) && !authz.can(uploadA))
              MutationBoundary.deny[ApiError, (Document, Option[DriveExportRow])](
                p,
                "drive.export",
                "document",
                Some(req.documentId),
                Json.obj("destinationFolder" -> folder.asJson),
                forbidden
              )
            else (Left(notFound): Out[(Document, Option[DriveExportRow])]).pure[ConnectionIO]
          case Some(doc) =>
            if (!authz.can(editA) && !authz.can(uploadA))
              MutationBoundary.deny[ApiError, (Document, Option[DriveExportRow])](
                p,
                "drive.export",
                "document",
                Some(doc.id),
                Json.obj("destinationFolder" -> folder.asJson),
                forbidden
              )
            else (Right((doc, latestExp)): Out[(Document, Option[DriveExportRow])]).pure[ConnectionIO]
        }
      } yield res

      loadTx.transact(xa).flatMap {
        case Left(err) => IO.pure(Left(err))
        case Right((doc, Some(existing)))
            if !forceNew && existing.status == "exported" && existing.documentSha256 == doc.sha256 =>
          // Idempotent repeat export for identical document + destination folder
          MutationBoundary
            .audited(
              p,
              "drive.export",
              "document",
              Some(doc.id),
              Json.obj(
                "destinationFolder" -> folder.asJson,
                "exportName" -> existing.exportName.asJson,
                "versionNo" -> existing.versionNo.asJson,
                "deduped" -> true.asJson
              )
            )(DriveExportResult(toExpView(existing), deduped = true).pure[ConnectionIO])
            .transact(xa)
            .map(Right(_))
        case Right((doc, latestOpt)) =>
          val versionNo = latestOpt match {
            case None => 1
            case Some(prev) if prev.status != "exported" && !forceNew => prev.versionNo
            case Some(prev) => prev.versionNo + 1
          }
          val exportName = DriveRepo.deterministicExportName(doc.name, versionNo)
          val bytesIO: IO[Array[Byte]] = doc.s3Key match {
            case Some(k) =>
              store.get(k).map(_.getOrElse(s"Kanzen Document ${doc.name}".getBytes("UTF-8")))
            case None =>
              IO.pure(s"Kanzen Document ${doc.name}".getBytes("UTF-8"))
          }

          bytesIO.flatMap { bytes =>
            val ct = doc.contentType.getOrElse("application/octet-stream")
            drive.exportDocument(p.tenantId, p.email, folder, exportName, ct, bytes).attempt.flatMap {
              case Right(out) =>
                MutationBoundary
                  .auditedResult(p, "drive.export", "document")(
                    DriveRepo.recordExportSuccess(
                      tenantId = p.tenantId,
                      documentId = doc.id,
                      destinationFolder = folder,
                      exportName = out.exportName,
                      versionNo = versionNo,
                      documentSha256 = doc.sha256,
                      driveFileId = out.driveFileId,
                      driveWebUrl = out.webViewLink,
                      exportedBy = p.userId
                    )
                  )(
                    targetIdOf = _ => Some(doc.id),
                    detailOf = row =>
                      Json.obj(
                        "destinationFolder" -> folder.asJson,
                        "exportName" -> row.exportName.asJson,
                        "versionNo" -> row.versionNo.asJson,
                        "driveFileId" -> row.driveFileId.asJson
                      )
                  )
                  .transact(xa)
                  .map(row => Right(DriveExportResult(toExpView(row), deduped = false)))

              case Left(e) =>
                val mapped = mapUpstreamError(e)
                val (failStatus, retrySec) = e match {
                  case RetryableIntegrationError(_, Some(429), _, ra) => ("rate_limited", ra.map(_.toInt))
                  case RetryableIntegrationError(_, _, _, ra) => ("rate_limited", ra.map(_.toInt))
                  case _ => ("failed", None)
                }
                MutationBoundary
                  .audited(
                    p,
                    "drive.export.failed",
                    "document",
                    Some(doc.id),
                    Json.obj(
                      "destinationFolder" -> folder.asJson,
                      "exportName" -> exportName.asJson,
                      "status" -> failStatus.asJson,
                      "error" -> mapped._2.detail.asJson
                    )
                  )(
                    DriveRepo.recordExportFailure(
                      tenantId = p.tenantId,
                      documentId = doc.id,
                      destinationFolder = folder,
                      exportName = exportName,
                      versionNo = versionNo,
                      documentSha256 = doc.sha256,
                      status = failStatus,
                      errorMessage = mapped._2.detail,
                      retryAfterSec = retrySec,
                      exportedBy = p.userId
                    )
                  )
                  .transact(xa)
                  .as(Left(mapped): Out[DriveExportResult])
            }
          }
      }
    }
  }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val listFilesEndpoint: Endpoint[String, Option[String], (StatusCode, ApiError), DriveFilesResponse, Any] =
    sttp.tapir.endpoint.get
      .securityIn(bearer)
      .in("api" / "drive" / "files")
      .in(query[Option[String]]("q"))
      .errorOut(err)
      .out(jsonBody[DriveFilesResponse])
      .summary("Browse authorized Google Drive files for this Workspace (drive.readonly; #27)")

  val listProvenanceEndpoint: Endpoint[String, Option[UUID], (StatusCode, ApiError), List[DriveProvenanceView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(bearer)
      .in("api" / "drive" / "provenance")
      .in(query[Option[UUID]]("documentId"))
      .errorOut(err)
      .out(jsonBody[List[DriveProvenanceView]])
      .summary("List Google Drive import provenance records (#27)")

  val listExportsEndpoint: Endpoint[String, Option[UUID], (StatusCode, ApiError), List[DriveExportView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(bearer)
      .in("api" / "drive" / "exports")
      .in(query[Option[UUID]]("documentId"))
      .errorOut(err)
      .out(jsonBody[List[DriveExportView]])
      .summary("List Google Drive export records (#27)")

  val importEndpoint: Endpoint[String, ImportDriveReq, (StatusCode, ApiError), DriveImportResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(bearer)
      .in("api" / "drive" / "import")
      .in(jsonBody[ImportDriveReq])
      .errorOut(err)
      .out(jsonBody[DriveImportResult])
      .summary("Import an authorized Google Drive file into immutable S3 evidence with provenance (#27)")

  val exportEndpoint: Endpoint[String, ExportDriveReq, (StatusCode, ApiError), DriveExportResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(bearer)
      .in("api" / "drive" / "export")
      .in(jsonBody[ExportDriveReq])
      .errorOut(err)
      .out(jsonBody[DriveExportResult])
      .summary("Export a Kanzen document to Google Drive with deterministic idempotent version naming (#27)")

  def serverEndpoints(
      a: Auth,
      xa: Transactor[IO],
      store: ObjectStore,
      drive: DriveClient
  ): List[ServerEndpoint[Any, IO]] = List(
    listFilesEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (q: Option[String]) => listFiles(xa, drive, p, q)),
    listProvenanceEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (docId: Option[UUID]) => listProvenance(xa, p, docId)),
    listExportsEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (docId: Option[UUID]) => listExports(xa, p, docId)),
    importEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: ImportDriveReq) => importFile(xa, store, drive, p, r)),
    exportEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: ExportDriveReq) => exportDocument(xa, store, drive, p, r))
  )

  val endpoints: List[AnyEndpoint] = List(
    listFilesEndpoint,
    listProvenanceEndpoint,
    listExportsEndpoint,
    importEndpoint,
    exportEndpoint
  )
}
