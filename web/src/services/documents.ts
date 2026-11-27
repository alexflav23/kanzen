import { z } from "zod";
import { api } from "./http";

/** Issue #28 — resolved attachment backlink on a document (`accessible` | `restricted` | `deleted`). */
export const DocumentAttachmentSchema = z.object({
  targetType: z.string(),
  targetId: z.string(),
  role: z.string().nullable().optional(),
  status: z.enum(["accessible", "restricted", "deleted"]).or(z.string()),
  label: z.string().nullable().optional(),
  href: z.string().nullable().optional(),
});
export type DocumentAttachment = z.infer<typeof DocumentAttachmentSchema>;

/** F05 / Issue #28 — a document (mirrors api.Documents.DocumentView). */
export const DocumentSchema = z.object({
  id: z.string(),
  name: z.string(),
  category: z.string(),
  contentType: z.string().nullable(),
  sizeBytes: z.number().nullable(),
  sha256: z.string().nullable(),
  visibility: z.string(),
  source: z.string(),
  propertyId: z.string().nullable(),
  immutable: z.boolean(),
  createdAt: z.string(),
  thumbStatus: z.string().optional(),
  thumbError: z.string().nullable().optional(),
  thumbAttempts: z.number().optional(),
  thumbnailUrl: z.string().nullable().optional(),
  attachments: z.array(DocumentAttachmentSchema).optional(),
});
export type Document = z.infer<typeof DocumentSchema>;

const PresignSchema = z.object({ url: z.string(), expiresInSeconds: z.number() });
/** A short-lived presigned URL to open/preview/download a document or sized image variant. */
export const documentDownloadUrl = (
  id: string,
  token: string | null,
  opts?: { size?: "small" | "medium" | "large" | "original"; download?: boolean },
) => {
  const qs = new URLSearchParams();
  if (opts?.size) qs.set("size", opts.size);
  if (opts?.download) qs.set("download", "true");
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return api(`/api/documents/${id}/download${suffix}`, PresignSchema, { token });
};

export const regenerateThumbs = (id: string, token: string | null): Promise<Document> =>
  api(`/api/documents/${id}/regenerate-thumbs`, DocumentSchema, { method: "POST", token });

const UploadResultSchema = z.object({ document: DocumentSchema, deduped: z.boolean() });
export type UploadResult = z.infer<typeof UploadResultSchema>;

export type UploadReq = {
  name: string;
  category: string;
  contentType: string;
  contentBase64: string;
  visibility?: string;
  source?: string;
  propertyId?: string | null;
};

export function listDocuments(
  token: string | null,
  category?: string | null,
  q?: string | null,
  from?: string | null,
  to?: string | null,
): Promise<Document[]> {
  const params = new URLSearchParams();
  if (category) params.set("category", category);
  if (q) params.set("q", q);
  if (from) params.set("from", from);
  if (to) params.set("to", to);
  const qs = params.toString();
  return api(`/api/documents${qs ? `?${qs}` : ""}`, z.array(DocumentSchema), { token });
}

export function uploadDocument(req: UploadReq, token: string | null): Promise<UploadResult> {
  return api("/api/documents", UploadResultSchema, { method: "POST", body: req, token });
}

/** Read a browser File as raw base64 (strips the data: URL prefix). */
export function fileToBase64(file: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result).split(",")[1] ?? "");
    reader.onerror = () => reject(reader.error);
    reader.readAsDataURL(file);
  });
}

/** A document attached to a target, with sized capability URLs ready to render (galleries/lightbox/original). */
export const LinkedDocSchema = z.object({
  id: z.string(),
  name: z.string(),
  contentType: z.string().nullable(),
  sizeBytes: z.number().nullable(),
  url: z.string(),
  expiresInSeconds: z.number(),
  role: z.string().nullable().optional(),
  visibility: z.string().optional(),
  category: z.string().optional(),
  thumbnailUrl: z.string().nullable().optional(),
  largeUrl: z.string().nullable().optional(),
  originalUrl: z.string().nullable().optional(),
  thumbStatus: z.string().optional(),
});
export type LinkedDoc = z.infer<typeof LinkedDocSchema>;

/** Documents attached to a target (privacy-filtered server-side), each with sized capability URLs. */
export function documentsFor(targetType: string, targetId: string, token: string | null): Promise<LinkedDoc[]> {
  return api(`/api/documents/for/${targetType}/${targetId}`, z.array(LinkedDocSchema), { token });
}

/** Attach an existing document to a target (polymorphic link, including `asset_event`). */
export function linkDocument(
  id: string,
  targetType: string,
  targetId: string,
  token: string | null,
  role?: string | null,
): Promise<unknown> {
  return api(`/api/documents/${id}/links`, z.unknown(), {
    method: "POST",
    body: { targetType, targetId, role: role ?? null },
    token,
  });
}

/** Detach a document from a target (the original is retained). */
export function unlinkDocument(id: string, targetType: string, targetId: string, token: string | null): Promise<unknown> {
  return api(`/api/documents/${id}/links/${targetType}/${targetId}`, z.unknown(), { method: "DELETE", token });
}

/** Delete a document from a target: unlinks, and soft-deletes the document if no links remain. */
export function removePhoto(id: string, targetType: string, targetId: string, token: string | null): Promise<unknown> {
  return api(`/api/documents/${id}/from/${targetType}/${targetId}`, z.unknown(), { method: "DELETE", token });
}

/** Upload a file and link it to a target in one shot — returns the new document id. */
export async function uploadAndLink(
  file: File,
  targetType: string,
  targetId: string,
  token: string | null,
  opts?: { category?: string; propertyId?: string | null; role?: string | null },
): Promise<string> {
  const contentBase64 = await fileToBase64(file);
  const { document } = await uploadDocument(
    {
      name: file.name,
      category: opts?.category ?? "photo",
      contentType: file.type || "application/octet-stream",
      contentBase64,
      propertyId: opts?.propertyId ?? null,
    },
    token,
  );
  await linkDocument(document.id, targetType, targetId, token, opts?.role ?? null);
  return document.id;
}
