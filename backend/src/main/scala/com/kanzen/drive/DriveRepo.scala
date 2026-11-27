package com.kanzen.drive

import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.Instant
import java.util.UUID

final case class DriveProvenanceRow(
    id: UUID,
    tenantId: UUID,
    documentId: UUID,
    driveFileId: String,
    driveRevision: String,
    driveName: String,
    mimeType: Option[String],
    sourceUrl: String,
    sourceAccount: String,
    retrievedAt: Instant,
    importedBy: Option[UUID]
)

final case class DriveExportRow(
    id: UUID,
    tenantId: UUID,
    documentId: UUID,
    destinationFolder: String,
    exportName: String,
    versionNo: Int,
    documentSha256: Option[String],
    driveFileId: Option[String],
    driveWebUrl: Option[String],
    status: String,
    lastError: Option[String],
    retryAfterSec: Option[Int],
    exportedBy: Option[UUID],
    createdAt: Instant,
    updatedAt: Instant
)

/** Issue #27 — Tenant-scoped repository for Google Drive import provenance (`drive_provenance`) and deterministic,
  * idempotent Kanzen-to-Drive exports (`drive_exports`).
  */
object DriveRepo {
  private val provCols =
    fr"id, tenant_id, document_id, drive_file_id, drive_revision, drive_name, mime_type, source_url, source_account, retrieved_at, imported_by"

  private val expCols =
    fr"""id, tenant_id, document_id, destination_folder, export_name, version_no, document_sha256,
         drive_file_id, drive_web_url, status, last_error, retry_after_sec, exported_by, created_at, updated_at"""

  /** Deterministic export naming: `v1` keeps `originalName`; `v2+` appends ` (vN)` before the extension. */
  def deterministicExportName(originalName: String, versionNo: Int): String = {
    val clean = originalName.trim
    if (versionNo <= 1) clean
    else {
      val dot = clean.lastIndexOf('.')
      if (dot > 0 && dot < clean.length - 1) {
        val stem = clean.substring(0, dot)
        val ext = clean.substring(dot)
        s"$stem (v$versionNo)$ext"
      } else s"$clean (v$versionNo)"
    }
  }

  def findProvenance(
      tenantId: UUID,
      driveFileId: String,
      driveRevision: String
  ): ConnectionIO[Option[DriveProvenanceRow]] =
    (fr"select" ++ provCols ++ fr"""from drive_provenance
       where tenant_id = $tenantId and drive_file_id = $driveFileId and drive_revision = $driveRevision limit 1""")
      .query[DriveProvenanceRow]
      .option

  def listProvenance(tenantId: UUID, documentId: Option[UUID] = None): ConnectionIO[List[DriveProvenanceRow]] = {
    val docPred = documentId.fold(Fragment.empty)(did => fr"and document_id = $did")
    (fr"select" ++ provCols ++ fr"from drive_provenance where tenant_id = $tenantId" ++ docPred ++ fr"order by retrieved_at desc")
      .query[DriveProvenanceRow]
      .to[List]
  }

  def insertProvenance(
      tenantId: UUID,
      documentId: UUID,
      driveFileId: String,
      driveRevision: String,
      driveName: String,
      mimeType: Option[String],
      sourceUrl: String,
      sourceAccount: String,
      importedBy: UUID
  ): ConnectionIO[DriveProvenanceRow] =
    (fr"""insert into drive_provenance
            (tenant_id, document_id, drive_file_id, drive_revision, drive_name, mime_type, source_url, source_account, imported_by)
          values ($tenantId, $documentId, $driveFileId, $driveRevision, $driveName, $mimeType, $sourceUrl, $sourceAccount, $importedBy)
          on conflict (tenant_id, drive_file_id, drive_revision) do update
            set retrieved_at = drive_provenance.retrieved_at
          returning""" ++ provCols).query[DriveProvenanceRow].unique

  def findLatestExport(
      tenantId: UUID,
      documentId: UUID,
      destinationFolder: String
  ): ConnectionIO[Option[DriveExportRow]] =
    (fr"select" ++ expCols ++ fr"""from drive_exports
       where tenant_id = $tenantId and document_id = $documentId and destination_folder = $destinationFolder
       order by version_no desc limit 1""")
      .query[DriveExportRow]
      .option

  def listExports(tenantId: UUID, documentId: Option[UUID] = None): ConnectionIO[List[DriveExportRow]] = {
    val docPred = documentId.fold(Fragment.empty)(did => fr"and document_id = $did")
    (fr"select" ++ expCols ++ fr"from drive_exports where tenant_id = $tenantId" ++ docPred ++ fr"order by updated_at desc")
      .query[DriveExportRow]
      .to[List]
  }

  def recordExportSuccess(
      tenantId: UUID,
      documentId: UUID,
      destinationFolder: String,
      exportName: String,
      versionNo: Int,
      documentSha256: Option[String],
      driveFileId: String,
      driveWebUrl: String,
      exportedBy: UUID
  ): ConnectionIO[DriveExportRow] =
    (fr"""insert into drive_exports
            (tenant_id, document_id, destination_folder, export_name, version_no, document_sha256,
             drive_file_id, drive_web_url, status, last_error, retry_after_sec, exported_by, updated_at)
          values ($tenantId, $documentId, $destinationFolder, $exportName, $versionNo, $documentSha256,
                  $driveFileId, $driveWebUrl, 'exported', null, null, $exportedBy, now())
          on conflict (tenant_id, document_id, destination_folder, version_no) do update set
            export_name = excluded.export_name,
            document_sha256 = excluded.document_sha256,
            drive_file_id = excluded.drive_file_id,
            drive_web_url = excluded.drive_web_url,
            status = 'exported',
            last_error = null,
            retry_after_sec = null,
            exported_by = excluded.exported_by,
            updated_at = now()
          returning""" ++ expCols).query[DriveExportRow].unique

  def recordExportFailure(
      tenantId: UUID,
      documentId: UUID,
      destinationFolder: String,
      exportName: String,
      versionNo: Int,
      documentSha256: Option[String],
      status: String,
      errorMessage: String,
      retryAfterSec: Option[Int],
      exportedBy: UUID
  ): ConnectionIO[DriveExportRow] =
    (fr"""insert into drive_exports
            (tenant_id, document_id, destination_folder, export_name, version_no, document_sha256,
             status, last_error, retry_after_sec, exported_by, updated_at)
          values ($tenantId, $documentId, $destinationFolder, $exportName, $versionNo, $documentSha256,
                  $status, $errorMessage, $retryAfterSec, $exportedBy, now())
          on conflict (tenant_id, document_id, destination_folder, version_no) do update set
            status = excluded.status,
            last_error = excluded.last_error,
            retry_after_sec = excluded.retry_after_sec,
            exported_by = excluded.exported_by,
            updated_at = now()
          returning""" ++ expCols).query[DriveExportRow].unique
}
