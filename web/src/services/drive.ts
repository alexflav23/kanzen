import { z } from "zod";
import { api } from "./http";
import { DocumentSchema } from "./documents";

/** Issue #27 — Google Drive browse/import (`drive.readonly`) and idempotent export (`drive.file`). */
export const DriveFileSchema = z.object({
  id: z.string(),
  name: z.string(),
  mimeType: z.string(),
  sizeBytes: z.number().nullable(),
  headRevisionId: z.string(),
  webViewLink: z.string(),
  modifiedTime: z.string().nullable(),
});
export type DriveFile = z.infer<typeof DriveFileSchema>;

export const DriveFilesResponseSchema = z.object({
  requiredScopes: z.array(z.string()),
  files: z.array(DriveFileSchema),
});
export type DriveFilesResponse = z.infer<typeof DriveFilesResponseSchema>;

export const DriveProvenanceSchema = z.object({
  id: z.string(),
  documentId: z.string(),
  driveFileId: z.string(),
  driveRevision: z.string(),
  driveName: z.string(),
  mimeType: z.string().nullable(),
  sourceUrl: z.string(),
  sourceAccount: z.string(),
  retrievedAt: z.string(),
});
export type DriveProvenance = z.infer<typeof DriveProvenanceSchema>;

export const DriveImportResultSchema = z.object({
  document: DocumentSchema,
  provenance: DriveProvenanceSchema,
  deduped: z.boolean(),
});
export type DriveImportResult = z.infer<typeof DriveImportResultSchema>;

export const DriveExportRecordSchema = z.object({
  id: z.string(),
  documentId: z.string(),
  destinationFolder: z.string(),
  exportName: z.string(),
  versionNo: z.number(),
  driveFileId: z.string().nullable(),
  driveWebUrl: z.string().nullable(),
  status: z.string(),
  lastError: z.string().nullable(),
  retryAfterSec: z.number().nullable(),
  updatedAt: z.string(),
});
export type DriveExportRecord = z.infer<typeof DriveExportRecordSchema>;

export const DriveExportResultSchema = z.object({
  exportRecord: DriveExportRecordSchema,
  deduped: z.boolean(),
});
export type DriveExportResult = z.infer<typeof DriveExportResultSchema>;

export const listDriveFiles = (token: string | null, q?: string | null) => {
  const qs = q?.trim() ? `?q=${encodeURIComponent(q.trim())}` : "";
  return api(`/api/drive/files${qs}`, DriveFilesResponseSchema, { token });
};

export const importDriveFile = (
  req: { fileId: string; category?: string; visibility?: string; propertyId?: string | null },
  token: string | null,
) => api("/api/drive/import", DriveImportResultSchema, { method: "POST", body: req, token });

export const exportDocumentToDrive = (
  req: { documentId: string; destinationFolder: string; forceNewVersion?: boolean },
  token: string | null,
) => api("/api/drive/export", DriveExportResultSchema, { method: "POST", body: req, token });

export const listDriveProvenance = (token: string | null, documentId?: string | null) => {
  const qs = documentId ? `?documentId=${encodeURIComponent(documentId)}` : "";
  return api(`/api/drive/provenance${qs}`, z.array(DriveProvenanceSchema), { token });
};

export const listDriveExports = (token: string | null, documentId?: string | null) => {
  const qs = documentId ? `?documentId=${encodeURIComponent(documentId)}` : "";
  return api(`/api/drive/exports${qs}`, z.array(DriveExportRecordSchema), { token });
};
