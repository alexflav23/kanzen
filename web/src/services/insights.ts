import { z } from "zod";
import { api } from "./http";

/** F23/F29 / #29 — registry-health aggregate, analytics, explainable data-quality/duplicate/anomaly/unknown-key
 *  flags, observable scans, and resolve / dismiss / route_to_merge actions. */
export const RegistryHealthSchema = z.object({
  total: z.number(),
  photographedPct: z.number(),
  categorisedPct: z.number(),
  locatedPct: z.number(),
  proofPct: z.number(),
});
export type RegistryHealth = z.infer<typeof RegistryHealthSchema>;

export const QualityFlagDetailSchema = z
  .object({
    explanation: z.string().optional(),
    unknownKeys: z.array(z.string()).optional(),
    vertical: z.string().nullable().optional(),
    duplicateAssetId: z.string().optional(),
    duplicateAssetTitle: z.string().optional(),
    matchedOn: z.array(z.string()).optional(),
    similarityScore: z.number().optional(),
    reasons: z.array(z.string()).optional(),
    categoryMedianMinor: z.number().nullable().optional(),
  })
  .passthrough();
export type QualityFlagDetail = z.infer<typeof QualityFlagDetailSchema>;

/** F23 — an open data-quality flag with explainable evidence. */
export const QualityFlagSchema = z.object({
  id: z.string(),
  assetId: z.string().nullable(),
  assetTitle: z.string().nullable(),
  kind: z.string(),
  severity: z.string(),
  detail: QualityFlagDetailSchema.optional().default({}),
  status: z.string().optional().default("open"),
  createdAt: z.string().nullable().optional().default(null),
});
export type QualityFlag = z.infer<typeof QualityFlagSchema>;

const ScanResultSchema = z.object({ flagsRaised: z.number() });
export const DetailedScanResultSchema = z.object({
  scanRunId: z.string(),
  flagsRaised: z.number(),
  assetsScanned: z.number(),
  duplicatesFound: z.number(),
  anomaliesFound: z.number(),
  unknownKeysFound: z.number(),
  deduplicated: z.boolean(),
});
export type DetailedScanResult = z.infer<typeof DetailedScanResultSchema>;

export const FlagActionResultSchema = z.object({
  ok: z.boolean(),
  status: z.string(),
  routedOpId: z.string().nullable().optional().default(null),
});
export type FlagActionResult = z.infer<typeof FlagActionResultSchema>;

const OkSchema = z.object({ ok: z.boolean() });

/** F29 — registry analytics: value-by-category, top assets, lifetime spend (real aggregation). */
export const RegistryAnalyticsSchema = z.object({
  assetTotal: z.number(),
  lifetimeSpendMinor: z.number(),
  byCategory: z.array(z.object({ category: z.string(), totalMinor: z.number() })),
  topAssets: z.array(z.object({ title: z.string(), maker: z.string().nullable(), valueMinor: z.number() })),
  spendByMonth: z.array(z.object({ month: z.string(), currency: z.string(), totalMinor: z.number() })),
});
export type RegistryAnalytics = z.infer<typeof RegistryAnalyticsSchema>;

export const getRegistryHealth = (token: string | null) =>
  api("/api/insights/registry-health", RegistryHealthSchema, { token });
export const getRegistryAnalytics = (token: string | null) =>
  api("/api/insights/registry-analytics", RegistryAnalyticsSchema, { token });
export const listQualityFlags = (token: string | null) =>
  api("/api/data-quality", z.array(QualityFlagSchema), { token });
export const runScan = (token: string | null) =>
  api("/api/data-quality/scan", ScanResultSchema, { method: "POST", token });
export const runQualityScan = (token: string | null, idempotencyKey?: string) =>
  api("/api/quality/scan", DetailedScanResultSchema, {
    method: "POST",
    token,
    body: idempotencyKey ? { idempotencyKey } : {},
  });
export const resolveFlag = (id: string, token: string | null) =>
  api(`/api/data-quality/${id}/resolve`, OkSchema, { method: "POST", token });
export const dismissFlag = (id: string, token: string | null) =>
  api(`/api/data-quality/${id}/dismiss`, OkSchema, { method: "POST", token });
export const actOnQualityFlag = (
  id: string,
  body: { action: "resolve" | "dismiss" | "route_to_merge"; survivorAssetId?: string; note?: string },
  token: string | null,
) => api(`/api/quality/flags/${id}`, FlagActionResultSchema, { method: "PATCH", token, body });
