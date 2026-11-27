import { z } from "zod";
import { api } from "./http";

/** Issue #30 — Bulk CSV onboarding staging, mapping, row-level validation/duplicate preview,
 *  explicit human-confirmed commit, and tenant-scoped undo. */

export const IMPORT_DOMAINS = ["assets", "vendors", "products", "people"] as const;
export type ImportDomain = (typeof IMPORT_DOMAINS)[number];

export const ImportSummaryReportSchema = z
  .object({
    batchId: z.string().optional(),
    filename: z.string().optional(),
    targetDomain: z.string().optional(),
    totalRows: z.number().optional(),
    importedCount: z.number().optional(),
    updatedCount: z.number().optional(),
    skippedCount: z.number().optional(),
    alreadyCommittedCount: z.number().optional(),
    totalCostMinorByCurrency: z.record(z.string(), z.number()).optional(),
    committedEntityIds: z.array(z.string()).optional(),
    revertedEntityCount: z.number().optional(),
  })
  .passthrough();
export type ImportSummaryReport = z.infer<typeof ImportSummaryReportSchema>;

export const ImportBatchSchema = z.object({
  id: z.string(),
  targetDomain: z.string(),
  filename: z.string(),
  headers: z.array(z.string()),
  columnMapping: z.record(z.string(), z.string()),
  status: z.string(),
  summaryReport: ImportSummaryReportSchema.optional().default({}),
  idempotencyKey: z.string().nullable(),
  createdBy: z.string(),
  committedAt: z.string().nullable(),
  undoneAt: z.string().nullable(),
  createdAt: z.string(),
});
export type ImportBatch = z.infer<typeof ImportBatchSchema>;

export const ImportRowSchema = z.object({
  id: z.string(),
  batchId: z.string(),
  rowNumber: z.number(),
  rawData: z.record(z.string(), z.string()),
  normalizedData: z.record(z.string(), z.unknown()).optional().default({}),
  validationErrors: z.array(z.string()),
  duplicateOfId: z.string().nullable(),
  duplicateReason: z.string().nullable(),
  resolution: z.enum(["import", "skip", "update_existing"]),
  committedEntityId: z.string().nullable(),
});
export type ImportRow = z.infer<typeof ImportRowSchema>;

export const ImportBatchDetailSchema = z.object({
  batch: ImportBatchSchema,
  rows: z.array(ImportRowSchema),
  canonicalFields: z.array(z.string()),
});
export type ImportBatchDetail = z.infer<typeof ImportBatchDetailSchema>;

export const CommitImportResultSchema = z.object({
  batch: ImportBatchSchema,
  alreadyCommitted: z.boolean(),
});

export const UndoImportResultSchema = z.object({
  batch: ImportBatchSchema,
  revertedCount: z.number(),
});

export const listImportBatches = (token: string | null) =>
  api("/api/onboarding/imports", z.array(ImportBatchSchema), { token });

export const getImportBatch = (token: string | null, batchId: string) =>
  api(`/api/onboarding/imports/${batchId}`, ImportBatchDetailSchema, { token });

export const uploadImportCsv = (
  token: string | null,
  body: { targetDomain: string; filename: string; csvContent: string; idempotencyKey?: string },
) => api("/api/onboarding/imports", ImportBatchDetailSchema, { method: "POST", token, body });

export const applyImportMapping = (
  token: string | null,
  batchId: string,
  columnMapping: Record<string, string>,
) =>
  api(`/api/onboarding/imports/${batchId}/mapping`, ImportBatchDetailSchema, {
    method: "PATCH",
    token,
    body: { columnMapping },
  });

export const updateImportRow = (
  token: string | null,
  batchId: string,
  rowId: string,
  body: { rawData?: Record<string, string>; resolution?: "import" | "skip" | "update_existing" },
) =>
  api(`/api/onboarding/imports/${batchId}/rows/${rowId}`, ImportRowSchema, {
    method: "PATCH",
    token,
    body,
  });

export const commitImportBatch = (
  token: string | null,
  batchId: string,
  body: { confirmed: boolean; idempotencyKey?: string },
) =>
  api(`/api/onboarding/imports/${batchId}/commit`, CommitImportResultSchema, {
    method: "POST",
    token,
    body,
  });

export const undoImportBatch = (token: string | null, batchId: string) =>
  api(`/api/onboarding/imports/${batchId}/undo`, UndoImportResultSchema, {
    method: "POST",
    token,
  });
