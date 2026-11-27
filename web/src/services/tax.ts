import { z } from "zod";
import { api } from "./http";

/** Issue #33 — UK HMRC versioned tax estimation service (estimation only — Kanzen never files or moves money). */

export const TaxYearMetadataSchema = z.object({
  taxYear: z.string(),
  rulesetVersion: z.string(),
  periodStart: z.string(),
  periodEnd: z.string(),
  roundingPolicy: z.string(),
});
export type TaxYearMetadata = z.infer<typeof TaxYearMetadataSchema>;

export const TaxBandLineSchema = z.object({
  band: z.string(),
  ratePct: z.number(),
  taxableAmountMinor: z.number(),
  taxMinor: z.number(),
});
export type TaxBandLine = z.infer<typeof TaxBandLineSchema>;

export const IncomeTaxBreakdownSchema = z.object({
  grossNonSavingsMinor: z.number(),
  effectivePersonalAllowanceMinor: z.number(),
  personalAllowanceTaperedMinor: z.number(),
  taxableNonSavingsMinor: z.number(),
  totalIncomeTaxMinor: z.number(),
  bands: z.array(TaxBandLineSchema),
});

export const DividendTaxBreakdownSchema = z.object({
  grossDividendsMinor: z.number(),
  shelteredByPersonalAllowanceMinor: z.number(),
  dividendAllowanceUsedMinor: z.number(),
  taxableDividendsMinor: z.number(),
  totalDividendTaxMinor: z.number(),
  fromPortfolioDistributionsMinor: z.number(),
  bands: z.array(TaxBandLineSchema),
});

export const NationalInsuranceBreakdownSchema = z.object({
  employmentEarningsMinor: z.number(),
  selfEmploymentProfitsMinor: z.number(),
  class1Minor: z.number(),
  class4Minor: z.number(),
  totalNiMinor: z.number(),
  bands: z.array(TaxBandLineSchema),
});

export const CapitalGainsBreakdownSchema = z.object({
  realizedGainsMinor: z.number(),
  realizedLossesMinor: z.number(),
  netGainsBeforeExemptionMinor: z.number(),
  annualExemptUsedMinor: z.number(),
  taxableGainsMinor: z.number(),
  totalCgtMinor: z.number(),
  disposalCount: z.number(),
  bands: z.array(TaxBandLineSchema),
});

export const CorporationTaxBreakdownSchema = z.object({
  taxableProfitsMinor: z.number(),
  associatedCompanies: z.number(),
  effectiveLowerLimitMinor: z.number(),
  effectiveUpperLimitMinor: z.number(),
  marginalReliefMinor: z.number(),
  totalCorporationTaxMinor: z.number(),
  effectiveRatePct: z.number(),
  rateRegime: z.string(),
});

export const ComprehensiveTaxEstimateSchema = z.object({
  status: z.string(),
  jurisdiction: z.string(),
  taxYear: z.string(),
  periodStart: z.string().nullable(),
  periodEnd: z.string().nullable(),
  rulesetVersion: z.string().nullable(),
  roundingPolicy: z.string(),
  disclaimer: z.string(),
  assumptions: z.array(z.string()),
  missingOrUnsupportedReasons: z.array(z.string()),
  incomeTax: IncomeTaxBreakdownSchema.nullable(),
  dividendTax: DividendTaxBreakdownSchema.nullable(),
  nationalInsurance: NationalInsuranceBreakdownSchema.nullable(),
  capitalGainsTax: CapitalGainsBreakdownSchema.nullable(),
  corporationTax: CorporationTaxBreakdownSchema.nullable(),
  totalPersonalTaxAndNiMinor: z.number(),
  totalEstimatedLiabilityMinor: z.number(),
});
export type ComprehensiveTaxEstimate = z.infer<typeof ComprehensiveTaxEstimateSchema>;

export type ComprehensiveTaxParams = {
  taxYear?: string;
  jurisdiction?: string;
  entityId?: string | null;
  employmentIncomeMinor?: number;
  selfEmploymentIncomeMinor?: number;
  additionalDividendMinor?: number;
  corporationProfitsMinor?: number;
  associatedCompanies?: number;
  niClass?: string;
};

export const listTaxYears = (token: string | null) =>
  api("/api/tax/tax-years", z.array(TaxYearMetadataSchema), { token });

export const getComprehensiveTaxEstimate = (token: string | null, params: ComprehensiveTaxParams = {}) => {
  const qs = new URLSearchParams();
  if (params.taxYear) qs.set("taxYear", params.taxYear);
  if (params.jurisdiction) qs.set("jurisdiction", params.jurisdiction);
  if (params.entityId) qs.set("entityId", params.entityId);
  if (params.employmentIncomeMinor !== undefined) qs.set("employmentIncomeMinor", String(params.employmentIncomeMinor));
  if (params.selfEmploymentIncomeMinor !== undefined)
    qs.set("selfEmploymentIncomeMinor", String(params.selfEmploymentIncomeMinor));
  if (params.additionalDividendMinor !== undefined)
    qs.set("additionalDividendMinor", String(params.additionalDividendMinor));
  if (params.corporationProfitsMinor !== undefined)
    qs.set("corporationProfitsMinor", String(params.corporationProfitsMinor));
  if (params.associatedCompanies !== undefined) qs.set("associatedCompanies", String(params.associatedCompanies));
  if (params.niClass) qs.set("niClass", params.niClass);
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return api(`/api/tax/comprehensive-estimate${suffix}`, ComprehensiveTaxEstimateSchema, { token });
};
