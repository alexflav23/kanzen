import { z } from "zod";
import { api } from "./http";

/** A brand in the global catalogue (mirrors api.Brands.BrandView; never exposes cross-tenant usage counts). */
export const BrandSchema = z.object({
  id: z.string(),
  name: z.string(),
  category: z.string(),
  status: z.string(), // verified | community
  aliases: z.array(z.string()).optional(),
});
export type Brand = z.infer<typeof BrandSchema>;

/** A model entry under a brand in the global catalogue (Issue #22). */
export const BrandModelSchema = z.object({
  id: z.string(),
  brandId: z.string(),
  brandName: z.string(),
  category: z.string(),
  name: z.string(),
  referenceCode: z.string().nullable(),
  status: z.string(),
});
export type BrandModel = z.infer<typeof BrandModelSchema>;

/** Ranked autocomplete suggestions for a category (alias + prefix + fuzzy matching; tenant hot cache → verified). */
export function searchBrands(category: string, q: string, token: string | null, limit = 8): Promise<Brand[]> {
  const params = new URLSearchParams({ category, limit: String(limit) });
  if (q.trim()) params.set("q", q.trim());
  return api(`/api/brands?${params.toString()}`, z.array(BrandSchema), { token });
}

/** Add/resolve a brand in the global catalogue + record a tenant-scoped use. */
export function recordBrand(name: string, category: string, token: string | null): Promise<Brand> {
  return api("/api/brands", BrandSchema, { method: "POST", body: { name, category }, token });
}

/** Autocomplete models for a specific brand ID. */
export function listBrandModels(brandId: string, q: string, token: string | null, limit = 10): Promise<BrandModel[]> {
  const params = new URLSearchParams({ limit: String(limit) });
  if (q.trim()) params.set("q", q.trim());
  return api(`/api/brands/${brandId}/models?${params.toString()}`, z.array(BrandModelSchema), { token });
}

/** Autocomplete models by brand name/alias and optional category. */
export function searchBrandModels(
  opts: { brand?: string; category?: string; q?: string; limit?: number },
  token: string | null,
): Promise<BrandModel[]> {
  const params = new URLSearchParams({ limit: String(opts.limit ?? 10) });
  if (opts.brand?.trim()) params.set("brand", opts.brand.trim());
  if (opts.category?.trim()) params.set("category", opts.category.trim());
  if (opts.q?.trim()) params.set("q", opts.q.trim());
  return api(`/api/brands/models?${params.toString()}`, z.array(BrandModelSchema), { token });
}

/** Contribute/record a model under an active brand. */
export function addBrandModel(
  brandId: string,
  name: string,
  referenceCode: string | null,
  token: string | null,
): Promise<BrandModel> {
  return api(`/api/brands/${brandId}/models`, BrandModelSchema, {
    method: "POST",
    body: { name, referenceCode },
    token,
  });
}

/** Register an alias/shorthand for a brand (Principal-only). */
export function addBrandAlias(brandId: string, alias: string, token: string | null): Promise<Brand> {
  return api(`/api/brands/${brandId}/aliases`, BrandSchema, { method: "POST", body: { alias }, token });
}

/** Promote a community brand to verified (Principal-only). */
export function verifyBrand(brandId: string, token: string | null): Promise<Brand> {
  return api(`/api/brands/${brandId}/verify`, BrandSchema, { method: "POST", token });
}

/** Merge a duplicate brand into a canonical target brand without leaking cross-tenant usage (Principal-only). */
export function mergeBrand(sourceBrandId: string, targetBrandId: string, token: string | null): Promise<Brand> {
  return api(`/api/brands/${sourceBrandId}/merge`, BrandSchema, {
    method: "POST",
    body: { targetBrandId },
    token,
  });
}
