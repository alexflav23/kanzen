import { z } from "zod";
import { api } from "./http";

/** F09 — a vendor (mirrors api.Vendors.VendorView). */
export const VendorSchema = z.object({
  id: z.string(),
  name: z.string(),
  type: z.string(),
  trade: z.string().nullable(),
  ndaUntil: z.string().nullable(),
  insuranceUntil: z.string().nullable(),
  rating: z.number().nullable(),
});
export type Vendor = z.infer<typeof VendorSchema>;

const VendorViewSchema = VendorSchema;

export const VendorDetailSchema = z.object({
  vendor: VendorSchema,
  approvedProperties: z.array(z.string()),
});
export type VendorDetail = z.infer<typeof VendorDetailSchema>;

export type CreateVendorReq = {
  name: string;
  type: string;
  trade: string | null;
  ndaUntil: string | null;
  insuranceUntil: string | null;
  rating: number | null;
};

export function listVendors(token: string | null): Promise<Vendor[]> {
  return api("/api/vendors", z.array(VendorSchema), { token });
}

export function getVendor(id: string, token: string | null): Promise<VendorDetail> {
  return api(`/api/vendors/${id}`, VendorDetailSchema, { token });
}

export function approveVendorForProperty(
  vendorId: string,
  propertyId: string,
  token: string | null,
): Promise<unknown> {
  return api(`/api/vendors/${vendorId}/properties`, z.unknown(), {
    method: "POST",
    body: { propertyId },
    token,
  });
}

/** Vendors assignable to a property — approved for it + insurance current (F09). */
export function selectableVendors(propertyId: string, token: string | null): Promise<Vendor[]> {
  return api(`/api/vendors/selectable?property=${propertyId}`, z.array(VendorSchema), { token });
}

export function createVendor(req: CreateVendorReq, token: string | null): Promise<Vendor> {
  return api("/api/vendors", VendorViewSchema, { method: "POST", body: req, token });
}

// ---- Issue #35: Connected Vendor History ----

function historySectionSchema<T extends z.ZodTypeAny>(itemSchema: T) {
  return z.object({
    items: z.array(itemSchema),
    total: z.number(),
    limit: z.number(),
    offset: z.number(),
    restricted: z.boolean().default(false),
  });
}

export const VendorMaintenanceItemSchema = z.object({
  id: z.string(),
  recordType: z.string(),
  title: z.string(),
  frequency: z.string().nullable(),
  date: z.string().nullable(),
  propertyId: z.string().nullable(),
  propertyName: z.string().nullable(),
  costMinor: z.number().nullable(),
  currency: z.string().nullable(),
  notes: z.string().nullable(),
  route: z.string(),
});
export type VendorMaintenanceItem = z.infer<typeof VendorMaintenanceItemSchema>;

export const VendorFinanceItemSchema = z.object({
  id: z.string(),
  recordType: z.string(),
  payee: z.string(),
  description: z.string().nullable(),
  amountMinor: z.number(),
  currency: z.string(),
  status: z.string(),
  date: z.string().nullable(),
  varianceFlag: z.boolean(),
  propertyId: z.string().nullable(),
  propertyName: z.string().nullable(),
  route: z.string(),
});
export type VendorFinanceItem = z.infer<typeof VendorFinanceItemSchema>;

export const VendorDocumentItemSchema = z.object({
  id: z.string(),
  name: z.string(),
  category: z.string(),
  contentType: z.string().nullable(),
  sizeBytes: z.number().nullable(),
  visibility: z.string(),
  role: z.string().nullable(),
  url: z.string().nullable(),
  createdAt: z.string(),
  route: z.string(),
});
export type VendorDocumentItem = z.infer<typeof VendorDocumentItemSchema>;

export const VendorAssetRoleItemSchema = z.object({
  id: z.string(),
  kind: z.string(),
  role: z.string(),
  targetId: z.string(),
  title: z.string(),
  propertyId: z.string().nullable(),
  propertyName: z.string().nullable(),
  detail: z.string().nullable(),
  date: z.string().nullable(),
  route: z.string(),
});
export type VendorAssetRoleItem = z.infer<typeof VendorAssetRoleItemSchema>;

export const VendorHistoryResponseSchema = z.object({
  vendor: VendorSchema,
  approvedProperties: z.array(z.string()),
  maintenance: historySectionSchema(VendorMaintenanceItemSchema),
  finance: historySectionSchema(VendorFinanceItemSchema),
  documents: historySectionSchema(VendorDocumentItemSchema),
  assetRoles: historySectionSchema(VendorAssetRoleItemSchema),
});
export type VendorHistoryResponse = z.infer<typeof VendorHistoryResponseSchema>;

export type VendorHistoryQuery = {
  kind?: "all" | "maintenance" | "finance" | "documents" | "assets";
  q?: string;
  limit?: number;
  offset?: number;
};

export function getVendorHistory(
  id: string,
  params: VendorHistoryQuery,
  token: string | null,
): Promise<VendorHistoryResponse> {
  const qs = new URLSearchParams();
  if (params.kind) qs.set("kind", params.kind);
  if (params.q && params.q.trim()) qs.set("q", params.q.trim());
  if (params.limit != null) qs.set("limit", String(params.limit));
  if (params.offset != null) qs.set("offset", String(params.offset));
  const query = qs.toString();
  return api(`/api/vendors/${id}/history${query ? `?${query}` : ""}`, VendorHistoryResponseSchema, { token });
}
