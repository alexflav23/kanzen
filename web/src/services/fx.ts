import { z } from "zod";
import { api } from "./http";

// F37 / #16 — active currencies, live ECB rates with calendar-aware freshness, 90-day backfill, and Principal overrides.
export const CurrencySchema = z.object({ code: z.string(), symbol: z.string().nullable(), decimals: z.number() });
export type Currency = z.infer<typeof CurrencySchema>;

export const FreshnessSchema = z.enum(["fresh", "weekend_carry", "stale", "unavailable"]);
export type FreshnessState = z.infer<typeof FreshnessSchema>;

export const FxRateRowSchema = z.object({
  baseCurrency: z.string(),
  quoteCurrency: z.string(),
  rate: z.number().nullable(),
  effectiveDate: z.string().nullable(),
  observedAt: z.string().nullable(),
  provider: z.string().nullable(),
  freshness: z.string(),
  isOverride: z.boolean(),
  overrideReason: z.string().nullable(),
});
export type FxRateRow = z.infer<typeof FxRateRowSchema>;

export const FxOverrideSchema = z.object({
  id: z.string(),
  baseCurrency: z.string(),
  quoteCurrency: z.string(),
  rate: z.number(),
  effectiveDate: z.string(),
  reason: z.string(),
  createdBy: z.string(),
  createdAt: z.string(),
});
export type FxOverride = z.infer<typeof FxOverrideSchema>;

export const FxStatusSchema = z.object({
  asOf: z.string(),
  reportingCurrency: z.string(),
  rates: z.array(FxRateRowSchema),
  overrides: z.array(FxOverrideSchema),
});
export type FxStatus = z.infer<typeof FxStatusSchema>;

export const FxRefreshResultSchema = z.object({
  updated: z.number(),
  daysBackfilled: z.number().optional(),
  provider: z.string().optional(),
});
export type FxRefreshResult = z.infer<typeof FxRefreshResultSchema>;

export const listCurrencies = (token: string | null) => api("/api/currencies", z.array(CurrencySchema), { token });

export const getFxRates = (token: string | null, asOf?: string | null, target?: string | null) => {
  const qs = new URLSearchParams();
  if (asOf) qs.set("asOf", asOf);
  if (target) qs.set("target", target);
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return api(`/api/fx/rates${suffix}`, FxStatusSchema, { token });
};

export const refreshFxRates = (token: string | null, backfillDays = 1) =>
  api(`/api/fx/refresh?backfillDays=${backfillDays}`, FxRefreshResultSchema, { method: "POST", token });

export const setFxOverride = (
  req: {
    baseCurrency: string;
    quoteCurrency: string;
    rate: number;
    effectiveDate?: string | null;
    reason: string;
  },
  token: string | null,
) =>
  api("/api/fx/overrides", FxOverrideSchema, {
    method: "POST",
    body: {
      baseCurrency: req.baseCurrency,
      quoteCurrency: req.quoteCurrency,
      rate: req.rate,
      effectiveDate: req.effectiveDate ?? null,
      reason: req.reason,
    },
    token,
  });
