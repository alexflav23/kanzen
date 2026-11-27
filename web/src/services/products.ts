import { z } from "zod";
import { api } from "./http";

export const StockStatusSchema = z.enum(["in_stock", "low", "out", "out_of_stock"]);
export type StockStatus = z.infer<typeof StockStatusSchema>;

// F35 / Issue #22 — consumables/supplies enriched with property, location, taxonomy, supplier & stock policy.
export const ProductSchema = z.object({
  id: z.string(),
  name: z.string(),
  stockStatus: StockStatusSchema,
  preferredSpec: z.string().nullable(),
  unit: z.string().nullable(),
  vendor: z.string().nullable(),
  buyUrl: z.string().nullable(),
  needsReorder: z.boolean(),
  propertyId: z.string().nullable().optional(),
  propertyName: z.string().nullable().optional(),
  locationId: z.string().nullable().optional(),
  locationName: z.string().nullable().optional(),
  taxonomyNodeId: z.string().nullable().optional(),
  taxonomyNodeName: z.string().nullable().optional(),
  preferredVendorId: z.string().nullable().optional(),
  brandId: z.string().nullable().optional(),
  brandName: z.string().nullable().optional(),
  currentQty: z.number().optional(),
  minStockQty: z.number().nullable().optional(),
  reorderQty: z.number().nullable().optional(),
  manualCadenceDays: z.number().nullable().optional(),
});
export type Product = z.infer<typeof ProductSchema>;

export const ProductVendorSchema = z.object({
  id: z.string(),
  productId: z.string(),
  vendorId: z.string().nullable(),
  vendorName: z.string().nullable(),
  buyUrl: z.string().nullable(),
  sku: z.string().nullable(),
  unitPriceMinor: z.number().nullable(),
  currency: z.string().nullable(),
  leadTimeDays: z.number().nullable(),
  isPreferred: z.boolean(),
  createdAt: z.string(),
});
export type ProductVendor = z.infer<typeof ProductVendorSchema>;

export const StockMovementSchema = z.object({
  id: z.string(),
  productId: z.string(),
  deltaQty: z.number(),
  resultingQty: z.number(),
  previousStatus: z.string().nullable(),
  resultingStatus: z.string(),
  reason: z.enum(["restock", "consumption", "adjustment", "audit_count", "mark_low", "mark_out"]),
  notes: z.string().nullable(),
  actorId: z.string().nullable(),
  actorName: z.string().nullable(),
  createdAt: z.string(),
});
export type StockMovement = z.infer<typeof StockMovementSchema>;

export const ForecastEvidenceSchema = z.object({
  regime: z.string().optional(),
  sampleSize: z.number().optional(),
  excludedCount: z.number().optional(),
  observedIntervalsDays: z.array(z.number()).optional(),
  outlierIntervalsDays: z.array(z.number()).optional(),
  medianIntervalDays: z.number().nullable().optional(),
  weightedIntervalDays: z.number().nullable().optional(),
  lastPurchasedOn: z.string().nullable().optional(),
  seasonalMonths: z.array(z.number()).optional(),
  seasonalNote: z.string().nullable().optional(),
  outlierNote: z.string().nullable().optional(),
  dismissalCount: z.number().optional(),
  dismissalFactor: z.number().optional(),
  explanation: z.string().optional(),
});
export type ForecastEvidence = z.infer<typeof ForecastEvidenceSchema>;

export const PersistedForecastSchema = z.object({
  productId: z.string(),
  cadenceDays: z.number().nullable(),
  predictedDueOn: z.string().nullable(),
  dueSoon: z.boolean(),
  confidence: z.number(),
  evidence: ForecastEvidenceSchema,
});
export type PersistedForecast = z.infer<typeof PersistedForecastSchema>;

export const ReplenishmentSuggestionSchema = z.object({
  id: z.string(),
  productId: z.string(),
  productName: z.string(),
  propertyId: z.string().nullable(),
  propertyName: z.string().nullable(),
  locationName: z.string().nullable(),
  preferredVendorName: z.string().nullable(),
  preferredBuyUrl: z.string().nullable(),
  triggerKind: z.string(),
  predictedDueOn: z.string().nullable(),
  cadenceDays: z.number().nullable(),
  confidence: z.number(),
  evidence: ForecastEvidenceSchema,
  status: z.enum(["pending", "accepted", "deferred", "dismissed"]),
  deferredUntil: z.string().nullable(),
  overrideCadenceDays: z.number().nullable(),
  targetListId: z.string().nullable(),
  targetListName: z.string().nullable(),
  createdListItemId: z.string().nullable(),
  reviewedBy: z.string().nullable(),
  reviewedAt: z.string().nullable(),
  createdAt: z.string(),
});
export type ReplenishmentSuggestion = z.infer<typeof ReplenishmentSuggestionSchema>;

export const ProductDocRefSchema = z.object({
  id: z.string(),
  name: z.string(),
  category: z.string(),
  contentType: z.string().nullable(),
  sizeBytes: z.number().nullable(),
  visibility: z.string(),
  propertyId: z.string().nullable(),
  role: z.string().nullable(),
  createdAt: z.string(),
});
export type ProductDocRef = z.infer<typeof ProductDocRefSchema>;

export const ProductTaskRefSchema = z.object({
  id: z.string(),
  title: z.string(),
  status: z.string(),
  priority: z.string(),
});
export type ProductTaskRef = z.infer<typeof ProductTaskRefSchema>;

export const ProductListItemRefSchema = z.object({
  id: z.string(),
  listId: z.string(),
  listName: z.string(),
  name: z.string(),
  qty: z.number(),
  status: z.string(),
});
export type ProductListItemRef = z.infer<typeof ProductListItemRefSchema>;

export const ProductDetailSchema = z.object({
  product: ProductSchema,
  attributes: z.record(z.string(), z.unknown()),
  vendors: z.array(ProductVendorSchema),
  movements: z.array(StockMovementSchema),
  documents: z.array(ProductDocRefSchema),
  tasks: z.array(ProductTaskRefSchema),
  listItems: z.array(ProductListItemRefSchema),
  suggestions: z.array(ReplenishmentSuggestionSchema),
  forecast: PersistedForecastSchema,
});
export type ProductDetail = z.infer<typeof ProductDetailSchema>;

export const PurchaseEventSchema = z.object({
  id: z.string(),
  productId: z.string(),
  purchasedOn: z.string(),
  quantity: z.number(),
  amountMinor: z.number().nullable(),
  currency: z.string().nullable(),
  vendorId: z.string().nullable(),
  sourceType: z.string(),
  sourceId: z.string().nullable(),
  excluded: z.boolean(),
  notes: z.string().nullable(),
  createdAt: z.string(),
});
export type PurchaseEvent = z.infer<typeof PurchaseEventSchema>;

export const ScanResultSchema = z.object({
  scannedProducts: z.number(),
  createdSuggestions: z.number(),
  skippedActive: z.number(),
  suggestions: z.array(ReplenishmentSuggestionSchema),
});
export type ScanResult = z.infer<typeof ScanResultSchema>;

export type ProductFilters = {
  propertyId?: string | null;
  locationId?: string | null;
  stockStatus?: string | null;
  q?: string | null;
};

export const listProducts = (token: string | null, filters?: ProductFilters): Promise<Product[]> => {
  const params = new URLSearchParams();
  if (filters?.propertyId) params.set("propertyId", filters.propertyId);
  if (filters?.locationId) params.set("locationId", filters.locationId);
  if (filters?.stockStatus) params.set("stockStatus", filters.stockStatus);
  if (filters?.q?.trim()) params.set("q", filters.q.trim());
  const qs = params.toString();
  return api(`/api/products${qs ? `?${qs}` : ""}`, z.array(ProductSchema), { token });
};

export type CreateProductFullReq = {
  name: string;
  preferredSpec?: string | null;
  unit?: string | null;
  propertyId?: string | null;
  locationId?: string | null;
  taxonomyNodeId?: string | null;
  preferredVendorId?: string | null;
  brandId?: string | null;
  currentQty?: number | null;
  minStockQty?: number | null;
  reorderQty?: number | null;
  manualCadenceDays?: number | null;
};

export const createProduct = (
  name: string,
  preferredSpec: string | null,
  unit: string | null,
  token: string | null,
  extra?: Omit<CreateProductFullReq, "name" | "preferredSpec" | "unit">,
): Promise<Product> =>
  api("/api/products", ProductSchema, {
    method: "POST",
    body: { name, preferredSpec, unit, ...(extra ?? {}) },
    token,
  });

export const getProductDetail = (id: string, token: string | null): Promise<ProductDetail> =>
  api(`/api/products/${id}`, ProductDetailSchema, { token });

export type UpdateProductReq = Omit<CreateProductFullReq, "currentQty">;

export const updateProduct = (id: string, body: UpdateProductReq, token: string | null): Promise<Product> =>
  api(`/api/products/${id}`, ProductSchema, { method: "PATCH", body, token });

/** Legacy Manager+ stock status setter. */
export const setStock = (id: string, status: StockStatus, token: string | null): Promise<Product> =>
  api(`/api/products/${id}/stock`, ProductSchema, { method: "POST", body: { status }, token });

/** Scoped Staff+ stock transition (`low` / `out_of_stock` / `in_stock` for Manager+) with audit + reviewable suggestion. */
export const markStockStatus = (
  id: string,
  status: "in_stock" | "low" | "out_of_stock",
  notes: string | null,
  token: string | null,
): Promise<Product> =>
  api(`/api/products/${id}/stock-status`, ProductSchema, { method: "POST", body: { status, notes }, token });

export type RecordMovementInput = {
  deltaQty: number;
  reason: "restock" | "consumption" | "adjustment" | "audit_count" | "mark_low" | "mark_out";
  notes?: string | null;
  countedQty?: number | null;
  unitPriceMinor?: number | null;
  currency?: string | null;
  vendorId?: string | null;
  purchasedOn?: string | null;
};

export const listStockMovements = (id: string, token: string | null): Promise<StockMovement[]> =>
  api(`/api/products/${id}/movements`, z.array(StockMovementSchema), { token });

export const recordStockMovement = (
  id: string,
  body: RecordMovementInput,
  token: string | null,
): Promise<StockMovement> =>
  api(`/api/products/${id}/movements`, StockMovementSchema, { method: "POST", body, token });

export type ProductVendorInput = {
  vendorId?: string | null;
  vendorName?: string | null;
  buyUrl?: string | null;
  sku?: string | null;
  unitPriceMinor?: number | null;
  currency?: string | null;
  leadTimeDays?: number | null;
  isPreferred?: boolean;
};

export const addProductVendor = (
  productId: string,
  body: ProductVendorInput,
  token: string | null,
): Promise<ProductVendor> =>
  api(`/api/products/${productId}/vendors`, ProductVendorSchema, { method: "POST", body, token });

export const updateProductVendor = (
  productId: string,
  pvId: string,
  body: ProductVendorInput,
  token: string | null,
): Promise<ProductVendor> =>
  api(`/api/products/${productId}/vendors/${pvId}`, ProductVendorSchema, { method: "PATCH", body, token });

export const deleteProductVendor = (productId: string, pvId: string, token: string | null): Promise<{ ok: boolean }> =>
  api(`/api/products/${productId}/vendors/${pvId}`, z.object({ ok: z.boolean() }), { method: "DELETE", token });

export const linkProductDocument = (
  productId: string,
  documentId: string,
  role: string | null,
  token: string | null,
): Promise<{ ok: boolean }> =>
  api(`/api/products/${productId}/documents`, z.object({ ok: z.boolean() }), {
    method: "POST",
    body: { documentId, role },
    token,
  });

export const unlinkProductDocument = (
  productId: string,
  documentId: string,
  token: string | null,
): Promise<{ ok: boolean }> =>
  api(`/api/products/${productId}/documents/${documentId}`, z.object({ ok: z.boolean() }), {
    method: "DELETE",
    token,
  });

export const linkProductTask = (productId: string, taskId: string, token: string | null): Promise<{ ok: boolean }> =>
  api(`/api/products/${productId}/tasks`, z.object({ ok: z.boolean() }), {
    method: "POST",
    body: { taskId },
    token,
  });

export const unlinkProductTask = (productId: string, taskId: string, token: string | null): Promise<{ ok: boolean }> =>
  api(`/api/products/${productId}/tasks/${taskId}`, z.object({ ok: z.boolean() }), { method: "DELETE", token });

export const proposeProductListItem = (
  productId: string,
  body: { listId?: string | null; qty?: number | null; note?: string | null },
  token: string | null,
): Promise<ProductListItemRef> =>
  api(`/api/products/${productId}/propose-list-item`, ProductListItemRefSchema, {
    method: "POST",
    body,
    token,
  });

export const getProductForecast = (id: string, token: string | null): Promise<PersistedForecast> =>
  api(`/api/products/${id}/forecast`, PersistedForecastSchema, { token });

export const listPurchaseEvents = (id: string, token: string | null): Promise<PurchaseEvent[]> =>
  api(`/api/products/${id}/purchase-events`, z.array(PurchaseEventSchema), { token });

export const recordPurchaseEvent = (
  id: string,
  body: {
    purchasedOn: string;
    quantity?: number | null;
    amountMinor?: number | null;
    currency?: string | null;
    vendorId?: string | null;
    sourceType?: string | null;
    notes?: string | null;
  },
  token: string | null,
): Promise<PurchaseEvent> =>
  api(`/api/products/${id}/purchase-events`, PurchaseEventSchema, { method: "POST", body, token });

export const listReplenishmentSuggestions = (
  token: string | null,
  status?: string | null,
): Promise<ReplenishmentSuggestion[]> => {
  const qs = status ? `?status=${encodeURIComponent(status)}` : "";
  return api(`/api/products/replenishment/suggestions${qs}`, z.array(ReplenishmentSuggestionSchema), { token });
};

export const runReplenishmentScan = (token: string | null, leadDays = 7): Promise<ScanResult> =>
  api("/api/products/replenishment/scan", ScanResultSchema, { method: "POST", body: { leadDays }, token });

export type ReviewSuggestionInput = {
  action: "accept" | "defer" | "dismiss" | "correct";
  targetListId?: string | null;
  deferredUntil?: string | null;
  overrideCadenceDays?: number | null;
  excludePurchaseEventId?: string | null;
};

export const reviewReplenishmentSuggestion = (
  id: string,
  body: ReviewSuggestionInput,
  token: string | null,
): Promise<ReplenishmentSuggestion> =>
  api(`/api/products/replenishment/suggestions/${id}/review`, ReplenishmentSuggestionSchema, {
    method: "POST",
    body,
    token,
  });
