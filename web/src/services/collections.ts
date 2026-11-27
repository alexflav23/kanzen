import { z } from "zod";
import { api } from "./http";

/** Issue #28 — per-currency native subtotal on a collection (never summed across unlike currencies without FX). */
export const CurrencyTotalSchema = z.object({
  currency: z.string(),
  totalMinor: z.number(),
  assetCount: z.number(),
});
export type CurrencyTotal = z.infer<typeof CurrencyTotalSchema>;

/** F04 / Issue #28 — an asset collection + multi-currency FX totals. Registry-private. */
export const CollectionSchema = z.object({
  id: z.string(),
  name: z.string(),
  description: z.string().nullable(),
  memberCount: z.number(),
  displayCurrency: z.string().optional(),
  displayCurrencyOverride: z.string().nullable().optional(),
  convertedTotalMinor: z.number().nullable().optional(),
  fxAsOf: z.string().nullable().optional(),
  unconvertibleCount: z.number().optional(),
  nativeBreakdown: z.array(CurrencyTotalSchema).optional(),
});
export type Collection = z.infer<typeof CollectionSchema>;

export const MemberSchema = z.object({
  assetId: z.string(),
  title: z.string(),
  maker: z.string().nullable().optional(),
  amountMinor: z.number().nullable().optional(),
  currency: z.string().nullable().optional(),
});
export type CollectionMember = z.infer<typeof MemberSchema>;

export const CollectionRefSchema = z.object({ id: z.string(), name: z.string() });
export type CollectionRef = z.infer<typeof CollectionRefSchema>;

/** The collections a given asset belongs to (for the asset-detail "in collections" display). */
export const collectionsForAsset = (token: string | null, assetId: string) =>
  api(`/api/assets/${assetId}/collections`, z.array(CollectionRefSchema), { token });

export const listCollections = (token: string | null) =>
  api("/api/collections", z.array(CollectionSchema), { token });

export const getMembers = (token: string | null, id: string) =>
  api(`/api/collections/${id}/members`, z.array(MemberSchema), { token });

export const createCollection = (
  token: string | null,
  name: string,
  description: string | null,
  displayCurrency?: string | null,
) =>
  api("/api/collections", CollectionSchema, {
    method: "POST",
    token,
    body: displayCurrency ? { name, description, displayCurrency } : { name, description },
  });

export const updateCollection = (
  token: string | null,
  id: string,
  body: { name: string; description: string | null; displayCurrency?: string | null },
) => api(`/api/collections/${id}`, CollectionSchema, { method: "PATCH", token, body });

/** Add an asset to a collection. */
export const addMember = (token: string | null, collectionId: string, assetId: string) =>
  api(`/api/collections/${collectionId}/members`, z.object({ ok: z.boolean() }), {
    method: "POST",
    token,
    body: { assetId },
  });

export const removeMember = (token: string | null, collectionId: string, assetId: string) =>
  api(`/api/collections/${collectionId}/members/${assetId}`, z.object({ ok: z.boolean() }), {
    method: "DELETE",
    token,
  });
