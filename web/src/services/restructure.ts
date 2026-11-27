import { z } from "zod";
import { api } from "./http";

/** F24 / #30 — non-destructive asset restructure: merge, split, regroup, convert, reallocate, and reverse/undo. */

export const MergeResultSchema = z.object({
  opId: z.string(),
  survivorId: z.string(),
  mergedId: z.string(),
  combinedCostMinor: z.number(),
});
export type MergeResult = z.infer<typeof MergeResultSchema>;

export const SplitResultSchema = z.object({
  opId: z.string(),
  parentId: z.string(),
  childIds: z.array(z.string()),
  allocatedMinor: z.array(z.number()),
});
export type SplitResult = z.infer<typeof SplitResultSchema>;

export const RegroupResultSchema = z.object({
  opId: z.string(),
  assetIds: z.array(z.string()),
  targetGroupId: z.string().nullable(),
  parentAssetId: z.string().nullable(),
});
export type RegroupResult = z.infer<typeof RegroupResultSchema>;

export const ConvertResultSchema = z.object({
  opId: z.string(),
  assetId: z.string(),
  trackingMode: z.string(),
  quantity: z.number(),
  categoryId: z.string().nullable(),
  vertical: z.string().nullable(),
  preservedCostMinor: z.number().nullable(),
  preservedCurrency: z.string().nullable(),
});
export type ConvertResult = z.infer<typeof ConvertResultSchema>;

export const ReallocateResultSchema = z.object({
  opId: z.string(),
  totalMinor: z.number(),
  currency: z.string().nullable(),
  allocations: z.array(
    z.object({
      assetId: z.string(),
      beforeMinor: z.number(),
      afterMinor: z.number(),
      currency: z.string().nullable(),
    }),
  ),
});
export type ReallocateResult = z.infer<typeof ReallocateResultSchema>;

export const ReverseResultSchema = z.object({
  opId: z.string(),
  reverseOpId: z.string(),
  kind: z.string(),
});

export const RestructureOpSchema = z.object({
  id: z.string(),
  kind: z.string(),
  inputs: z.record(z.string(), z.unknown()).or(z.unknown()),
  outputs: z.record(z.string(), z.unknown()).or(z.unknown()),
  costBasisBefore: z.unknown().nullable(),
  costBasisAfter: z.unknown().nullable(),
  reversible: z.boolean(),
  reversedBy: z.string().nullable(),
  performedAt: z.string(),
});
export type RestructureOp = z.infer<typeof RestructureOpSchema>;

export const listRestructureOps = (token: string | null) =>
  api("/api/restructure/operations", z.array(RestructureOpSchema), { token });

export const mergeAssets = (token: string | null, survivorId: string, mergedId: string) =>
  api("/api/assets/merge", MergeResultSchema, { method: "POST", token, body: { survivorId, mergedId } });

export const splitAsset = (token: string | null, assetId: string, intoCount: number) =>
  api("/api/assets/split", SplitResultSchema, { method: "POST", token, body: { assetId, intoCount } });

export const regroupAssets = (
  token: string | null,
  body: {
    assetIds: string[];
    targetGroupId?: string | null;
    removeFromGroupId?: string | null;
    parentAssetId?: string | null;
    clearParent?: boolean;
    confirmed?: boolean;
    note?: string | null;
  },
) => api("/api/assets/regroup", RegroupResultSchema, { method: "POST", token, body });

export const convertAsset = (
  token: string | null,
  body: {
    assetId: string;
    targetTrackingMode?: string | null;
    targetQuantity?: number | null;
    targetCategoryId?: string | null;
    targetVertical?: string | null;
    confirmed?: boolean;
    note?: string | null;
  },
) => api("/api/assets/convert", ConvertResultSchema, { method: "POST", token, body });

export const reallocateAssets = (
  token: string | null,
  body: {
    allocations: { assetId: string; costMinor?: number | null; weight?: number | null }[];
    mode?: "explicit" | "proportional";
    confirmed?: boolean;
    note?: string | null;
  },
) => api("/api/assets/reallocate", ReallocateResultSchema, { method: "POST", token, body });

export const reverseRestructure = (token: string | null, opId: string) =>
  api(`/api/restructure/${opId}/reverse`, ReverseResultSchema, { method: "POST", token });
