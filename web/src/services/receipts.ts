import { z } from "zod";
import { api } from "./http";

/** F13 / #14 — parsed receipt/invoice with OCR review state and idempotent expense link. */
export const ReceiptSchema = z.object({
  id: z.string(),
  kind: z.string(),
  merchant: z.string().nullable(),
  totalMinor: z.number().nullable(),
  currency: z.string().nullable(),
  status: z.string(),
  receiptDate: z.string().nullable().optional(),
  taxMinor: z.number().nullable().optional(),
  category: z.string().nullable().optional(),
  documentId: z.string().nullable().optional(),
  propertyId: z.string().nullable().optional(),
  postedExpenseId: z.string().nullable().optional(),
});
export type Receipt = z.infer<typeof ReceiptSchema>;

/** F13/F32 — a receipt line item with brand-normalisation + category suggestion. */
export const LineSchema = z.object({
  id: z.string(),
  lineNo: z.number().nullable(),
  description: z.string().nullable(),
  totalMinor: z.number().nullable(),
  currency: z.string().nullable(),
  brandNorm: z.string().nullable(),
  suggestedCategory: z.string().nullable(),
  confirmedCategory: z.string().nullable(),
  status: z.string(),
});
export type ReceiptLine = z.infer<typeof ReceiptSchema>;
export type Line = z.infer<typeof LineSchema>;

export const SourceDocumentSchema = z.object({
  id: z.string(),
  name: z.string(),
  contentType: z.string().nullable(),
  sizeBytes: z.number().nullable(),
  sha256: z.string().nullable(),
  immutable: z.boolean(),
  downloadUrl: z.string().nullable(),
  expiresInSeconds: z.number(),
});
export type SourceDocument = z.infer<typeof SourceDocumentSchema>;

export const ParseRunSchema = z.object({
  id: z.string(),
  runNumber: z.number(),
  modelVersion: z.string(),
  schemaVersion: z.string(),
  overallConfidence: z.number(),
  fieldConfidences: z.record(z.string(), z.number()),
  lowConfidenceFields: z.array(z.string()),
  extractedFields: z.unknown(),
  supersededByRunId: z.string().nullable(),
  createdAt: z.string(),
});
export type ParseRun = z.infer<typeof ParseRunSchema>;

export const ReceiptDetailSchema = z.object({
  receipt: ReceiptSchema,
  lines: z.array(LineSchema),
  document: SourceDocumentSchema.nullable().optional(),
  currentParseRun: ParseRunSchema.nullable().optional(),
  parseRuns: z.array(ParseRunSchema).optional(),
  lowConfidenceFields: z.array(z.string()).optional(),
});
export type ReceiptDetail = z.infer<typeof ReceiptDetailSchema>;

export type UploadReceiptReq = {
  name: string;
  contentType: string;
  contentBase64: string;
  propertyId?: string | null;
  kind?: string | null;
};

export type PatchLineReq = {
  description: string;
  totalMinor: number | null;
  currency?: string | null;
  category?: string | null;
  quantity?: number | null;
};

export type PatchReceiptReq = {
  merchant?: string | null;
  receiptDate?: string | null;
  totalMinor?: number | null;
  taxMinor?: number | null;
  currency?: string | null;
  category?: string | null;
  lineItems?: PatchLineReq[] | null;
};

export const PostExpenseResultSchema = z.object({
  receiptId: z.string(),
  expenseId: z.string(),
  status: z.string(),
  amountMinor: z.number(),
  currency: z.string(),
  alreadyPosted: z.boolean(),
});
export type PostExpenseResult = z.infer<typeof PostExpenseResultSchema>;

export const listReceipts = (token: string | null) => api("/api/receipts", z.array(ReceiptSchema), { token });
export const getReceipt = (token: string | null, id: string) => api(`/api/receipts/${id}`, ReceiptDetailSchema, { token });

export const uploadReceipt = (token: string | null, req: UploadReceiptReq) =>
  api("/api/receipts/upload", ReceiptDetailSchema, { method: "POST", body: req, token });

export const updateReceipt = (token: string | null, id: string, req: PatchReceiptReq) =>
  api(`/api/receipts/${id}`, ReceiptDetailSchema, { method: "PATCH", body: req, token });

export const reparseReceipt = (token: string | null, id: string) =>
  api(`/api/receipts/${id}/reparse`, ReceiptDetailSchema, { method: "POST", token });

export const postReceiptExpense = (
  token: string | null,
  id: string,
  req: { deductible?: boolean; vatReclaimable?: boolean; description?: string | null; propertyId?: string | null } = {},
) =>
  api(`/api/receipts/${id}/post-expense`, PostExpenseResultSchema, {
    method: "POST",
    body: {
      deductible: req.deductible ?? false,
      vatReclaimable: req.vatReclaimable ?? false,
      description: req.description ?? null,
      propertyId: req.propertyId ?? null,
    },
    token,
  });
