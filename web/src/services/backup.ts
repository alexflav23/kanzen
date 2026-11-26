import { z } from "zod";
import { api } from "./http";

/** F30 / #6 — Versioned, self-descriptive, optionally AES-256-GCM encrypted tenant archive (relational tables + S3 blobs). */
export const ManifestSchema = z.object({
  export_version: z.string(),
  schema_version: z.string(),
  object_counts: z.record(z.string(), z.number()),
  section_checksums: z.record(z.string(), z.string()),
  blob_count: z.number().optional(),
  blob_bytes: z.number().optional(),
  blob_checksums: z.record(z.string(), z.string()).optional(),
  excluded_tables: z.record(z.string(), z.string()).optional(),
  encrypted: z.boolean().optional(),
});
export type Manifest = z.infer<typeof ManifestSchema>;

export const EncryptedEnvelopeSchema = z.object({
  algorithm: z.string(),
  kdfIterations: z.number(),
  saltB64: z.string(),
  ivB64: z.string(),
  ciphertextB64: z.string(),
  manifestChecksum: z.string(),
});
export type EncryptedEnvelope = z.infer<typeof EncryptedEnvelopeSchema>;

export const BlobEntrySchema = z.object({
  key: z.string(),
  contentType: z.string(),
  sha256: z.string(),
  sizeBytes: z.number(),
  contentB64: z.string(),
});

export const ArchiveSchema = z.object({
  manifest: ManifestSchema,
  data: z.record(z.string(), z.array(z.unknown())).optional(),
  blobs: z.array(BlobEntrySchema).optional(),
  encrypted: EncryptedEnvelopeSchema.optional(),
});
export type Archive = z.infer<typeof ArchiveSchema>;

export const ExportResultSchema = z.object({
  jobId: z.string(),
  manifest: ManifestSchema,
  archive: ArchiveSchema,
});
export type ExportResult = z.infer<typeof ExportResultSchema>;

export const ValidateResultSchema = z.object({
  valid: z.boolean(),
  errors: z.array(z.string()),
});
export type ValidateResult = z.infer<typeof ValidateResultSchema>;

export const RestoreResultSchema = z.object({
  mode: z.string(),
  applied: z.record(z.string(), z.number()),
  wouldApply: z.record(z.string(), z.number()),
  blobsRestored: z.number().optional(),
  wouldRestoreBlobs: z.number().optional(),
});
export type RestoreResult = z.infer<typeof RestoreResultSchema>;

export type ExportOptions = {
  passphrase?: string;
  includeBlobs?: boolean;
};

export const runExport = (token: string | null, opts?: ExportOptions) =>
  api("/api/backup/export", ExportResultSchema, {
    method: "POST",
    token,
    body: opts && (opts.passphrase || opts.includeBlobs !== undefined) ? opts : undefined,
  });

export const validateArchive = (token: string | null, archive: Archive, passphrase?: string) =>
  api("/api/backup/validate", ValidateResultSchema, {
    method: "POST",
    token,
    body: passphrase ? { archive, passphrase } : { archive },
  });

export const restoreDryRun = (token: string | null, archive: Archive, passphrase?: string) =>
  api("/api/backup/restore", RestoreResultSchema, {
    method: "POST",
    token,
    body: passphrase ? { archive, mode: "dry_run", passphrase } : { archive, mode: "dry_run" },
  });

export const restoreFull = (token: string | null, archive: Archive, passphrase?: string) =>
  api("/api/backup/restore", RestoreResultSchema, {
    method: "POST",
    token,
    body: passphrase ? { archive, mode: "full", passphrase } : { archive, mode: "full" },
  });
