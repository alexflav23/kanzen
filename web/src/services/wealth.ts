import { z } from "zod";
import { API_URL, ApiError, api } from "./http";

/** Wave G (F42) + M4 (#21, #37) — legal/family entities (books) + ownership %. */
export const EntitySchema = z.object({
  id: z.string(),
  name: z.string(),
  kind: z.string(),
  jurisdiction: z.string().nullable(),
  baseCurrency: z.string(),
  parentEntityId: z.string().nullable(),
  ownershipPct: z.number().optional(),
});
export type Entity = z.infer<typeof EntitySchema>;

export const NativeCurrencyTotalSchema = z.object({
  currency: z.string(),
  nativeAmountMinor: z.number(),
  convertedAmountMinor: z.number().nullable(),
});
export type NativeCurrencyTotal = z.infer<typeof NativeCurrencyTotalSchema>;

export const FxRateUsedSchema = z.object({
  pair: z.string(),
  baseCurrency: z.string(),
  quoteCurrency: z.string(),
  rate: z.number(),
  effectiveDate: z.string(),
  provider: z.string(),
  freshness: z.string(),
  isOverride: z.boolean(),
});
export type FxRateUsed = z.infer<typeof FxRateUsedSchema>;

export const UnconvertibleComponentSchema = z.object({
  component: z.string(),
  currency: z.string(),
  nativeAmountMinor: z.number(),
  status: z.string(),
  reason: z.string(),
});
export type UnconvertibleComponent = z.infer<typeof UnconvertibleComponentSchema>;

export const IlliquidValuationSchema = z.object({
  assetId: z.string(),
  title: z.string(),
  vertical: z.string().nullable(),
  amountMinor: z.number(),
  currency: z.string(),
  valuedAt: z.string().nullable(),
  valuationKind: z.string(),
  ageDays: z.number().nullable(),
  freshness: z.string(),
});
export type IlliquidValuation = z.infer<typeof IlliquidValuationSchema>;

/** F41 / #21 / #37 — consolidated net worth with multi-currency breakdown & illiquid valuations. */
export const NetWorthSchema = z.object({
  entityId: z.string().nullable(),
  cashAndOtherMinor: z.number(),
  investmentsMinor: z.number(),
  assetsMinor: z.number(),
  liabilitiesMinor: z.number(),
  netMinor: z.number(),
  illiquidAssetsMinor: z.number().optional(),
  illiquidAssetCount: z.number().optional(),
  illiquidStaleCount: z.number().optional(),
  staleQuoteCount: z.number().optional(),
  illiquidItems: z.array(IlliquidValuationSchema).optional(),
  displayCurrency: z.string().optional(),
  preferenceCurrency: z.string().optional(),
  fallbackApplied: z.boolean().optional(),
  convertedTotalMinor: z.number().optional(),
  nativeBreakdown: z.array(NativeCurrencyTotalSchema).optional(),
  fxRatesUsed: z.array(FxRateUsedSchema).optional(),
  unconvertibleComponents: z.array(UnconvertibleComponentSchema).optional(),
});
export type NetWorth = z.infer<typeof NetWorthSchema>;

/** F43 — balance sheet (assets = liabilities + equity, with optional CTA & eliminations). */
export const BalanceSheetSchema = z.object({
  entityId: z.string().nullable(),
  assetsMinor: z.number(),
  liabilitiesMinor: z.number(),
  equityMinor: z.number(),
  balances: z.boolean(),
  displayCurrency: z.string().optional(),
  ctaTranslationReserveMinor: z.number().optional(),
  eliminatedAssetsMinor: z.number().optional(),
  eliminatedLiabilitiesMinor: z.number().optional(),
});
export type BalanceSheet = z.infer<typeof BalanceSheetSchema>;

/** F43 — income statement (P&L) over a period. */
export const IncomeStatementSchema = z.object({
  entityId: z.string().nullable(),
  from: z.string(),
  to: z.string(),
  incomeMinor: z.number(),
  expenseMinor: z.number(),
  netMinor: z.number(),
  displayCurrency: z.string().optional(),
  eliminatedIncomeMinor: z.number().optional(),
  eliminatedExpenseMinor: z.number().optional(),
});
export type IncomeStatement = z.infer<typeof IncomeStatementSchema>;

/** F40 / #16 — investment holdings at market with unrealised gain + quote provenance & freshness. */
export const HoldingSchema = z.object({
  securityId: z.string(),
  symbol: z.string(),
  quantity: z.number(),
  costBasisMinor: z.number(),
  marketValueMinor: z.number(),
  unrealizedGainMinor: z.number(),
  priceMinor: z.number().nullable().optional(),
  priceEffectiveDate: z.string().nullable().optional(),
  priceObservedAt: z.string().nullable().optional(),
  priceProvider: z.string().nullable().optional(),
  freshness: z.string().optional(),
  isOverride: z.boolean().optional(),
  currency: z.string().optional(),
});
export type Holding = z.infer<typeof HoldingSchema>;

export const SecurityQuoteSchema = z.object({
  securityId: z.string(),
  symbol: z.string(),
  name: z.string(),
  currency: z.string(),
  priceMinor: z.number().nullable(),
  effectiveDate: z.string().nullable(),
  observedAt: z.string().nullable(),
  provider: z.string().nullable(),
  freshness: z.string(),
  isOverride: z.boolean(),
  overrideReason: z.string().nullable(),
});
export type SecurityQuote = z.infer<typeof SecurityQuoteSchema>;

export const PriceOverrideSchema = z.object({
  id: z.string(),
  securityId: z.string(),
  priceMinor: z.number(),
  currency: z.string(),
  effectiveDate: z.string(),
  reason: z.string(),
  createdBy: z.string(),
  createdAt: z.string(),
});
export type PriceOverride = z.infer<typeof PriceOverrideSchema>;

export const PerformanceReportSchema = z.object({
  entityId: z.string().nullable(),
  from: z.string(),
  to: z.string(),
  currency: z.string(),
  startValueMinor: z.number(),
  endValueMinor: z.number(),
  netContributionsMinor: z.number(),
  distributionsMinor: z.number(),
  twrPct: z.number(),
  annualizedTwrPct: z.number().nullable(),
  subPeriods: z.array(
    z.object({
      from: z.string(),
      to: z.string(),
      startValueMinor: z.number(),
      endPreFlowValueMinor: z.number(),
      distributionsMinor: z.number(),
      returnPct: z.number(),
    }),
  ),
  benchmark: z
    .object({
      symbol: z.string(),
      startPriceMinor: z.number(),
      endPriceMinor: z.number(),
      benchmarkReturnPct: z.number(),
      alphaPct: z.number(),
    })
    .nullable(),
  methodology: z.string(),
});
export type PerformanceReport = z.infer<typeof PerformanceReportSchema>;

export const DistributionSchema = z.object({
  id: z.string(),
  entityId: z.string(),
  securityId: z.string(),
  symbol: z.string(),
  kind: z.string(),
  grossAmountMinor: z.number(),
  withholdingTaxMinor: z.number(),
  netAmountMinor: z.number(),
  currency: z.string(),
  reinvestedQuantity: z.number().nullable(),
  reinvestedLotId: z.string().nullable(),
  exDate: z.string().nullable(),
  paidOn: z.string(),
  notes: z.string().nullable(),
});
export type Distribution = z.infer<typeof DistributionSchema>;

export const CorporateActionSchema = z.object({
  id: z.string(),
  entityId: z.string(),
  securityId: z.string(),
  symbol: z.string(),
  targetSecurityId: z.string().nullable(),
  actionType: z.string(),
  effectiveDate: z.string(),
  ratioNumerator: z.number(),
  ratioDenominator: z.number(),
  cashAmountMinor: z.number(),
  basisAllocationPct: z.number().nullable(),
  lotAdjustments: z.unknown(),
  notes: z.string().nullable(),
});
export type CorporateAction = z.infer<typeof CorporateActionSchema>;

export const LiabilitySchema = z.object({
  id: z.string(),
  entityId: z.string(),
  glAccountId: z.string().nullable(),
  name: z.string(),
  kind: z.string(),
  currency: z.string(),
  principalOutstandingMinor: z.number(),
  creditLimitMinor: z.number().nullable(),
  creditUtilizationPct: z.number().nullable(),
  effectiveCollateralMinor: z.number().nullable(),
  currentLtvPct: z.number().nullable(),
  ltvLimitPct: z.number().nullable(),
  ltvWarningPct: z.number().nullable(),
  ltvWarning: z.boolean(),
  ltvBreached: z.boolean(),
  marginStatus: z.string(),
  interestRateBps: z.number(),
  counterpartyEntityId: z.string().nullable(),
});
export type Liability = z.infer<typeof LiabilitySchema>;

export const OwnershipEdgeSchema = z.object({
  id: z.string(),
  parentEntityId: z.string(),
  parentName: z.string(),
  childEntityId: z.string(),
  childName: z.string(),
  ownershipPct: z.number(),
  effectiveFrom: z.string(),
  notes: z.string().nullable(),
});
export type OwnershipEdge = z.infer<typeof OwnershipEdgeSchema>;

export const BeneficialOwnershipEntrySchema = z.object({
  ultimateOwnerId: z.string(),
  ultimateOwnerName: z.string(),
  ultimateOwnerKind: z.string(),
  targetEntityId: z.string(),
  targetEntityName: z.string(),
  targetEntityKind: z.string(),
  targetJurisdiction: z.string().nullable(),
  effectiveOwnershipPct: z.number(),
  pathDescription: z.string(),
});
export type BeneficialOwnershipEntry = z.infer<typeof BeneficialOwnershipEntrySchema>;

export const PeriodLockSchema = z.object({
  id: z.string(),
  entityId: z.string().nullable(),
  periodEndDate: z.string(),
  status: z.string(),
  lockedBy: z.string(),
  lockedAt: z.string(),
  unlockedBy: z.string().nullable(),
  unlockedAt: z.string().nullable(),
  unlockReason: z.string().nullable(),
  notes: z.string().nullable(),
});
export type PeriodLock = z.infer<typeof PeriodLockSchema>;

export const StatementLineSchema = z.object({
  accountId: z.string(),
  code: z.string(),
  name: z.string(),
  accountType: z.string(),
  subkind: z.string().nullable(),
  entityId: z.string().nullable(),
  nativeCurrency: z.string(),
  nativeAmountMinor: z.number(),
  ownershipWeight: z.number(),
  translatedAmountMinor: z.number().nullable(),
});

export const StatementPackSchema = z.object({
  entityId: z.string().nullable(),
  entityLabel: z.string(),
  consolidated: z.boolean(),
  asOf: z.string(),
  from: z.string(),
  to: z.string(),
  displayCurrency: z.string(),
  preferenceCurrency: z.string(),
  fallbackApplied: z.boolean(),
  convertedTotalMinor: z.number(),
  balanceSheet: z.object({
    asOf: z.string(),
    displayCurrency: z.string(),
    assetsMinor: z.number(),
    liabilitiesMinor: z.number(),
    historicalEquityMinor: z.number(),
    ctaTranslationReserveMinor: z.number(),
    equityMinor: z.number(),
    eliminatedAssetsMinor: z.number(),
    eliminatedLiabilitiesMinor: z.number(),
    balances: z.boolean(),
    lines: z.array(StatementLineSchema),
    nativeBreakdown: z.array(NativeCurrencyTotalSchema),
  }),
  incomeStatement: z.object({
    from: z.string(),
    to: z.string(),
    displayCurrency: z.string(),
    incomeMinor: z.number(),
    expenseMinor: z.number(),
    netMinor: z.number(),
    eliminatedIncomeMinor: z.number(),
    eliminatedExpenseMinor: z.number(),
    lines: z.array(StatementLineSchema),
    tradingPositions: z.array(
      z.object({
        accountCode: z.string(),
        currency: z.string(),
        nativeBalanceMinor: z.number(),
        closingSpotTranslatedMinor: z.number().nullable(),
      }),
    ),
    nativeBreakdown: z.array(NativeCurrencyTotalSchema),
  }),
  netWorth: NetWorthSchema,
  nativeBreakdown: z.array(NativeCurrencyTotalSchema),
  fxRatesUsed: z.array(FxRateUsedSchema),
  unconvertibleComponents: z.array(UnconvertibleComponentSchema),
});
export type StatementPack = z.infer<typeof StatementPackSchema>;

export const PostingFailureSchema = z.object({
  id: z.string(),
  sourceEventId: z.string().nullable(),
  idempotencyKey: z.string().nullable(),
  eventType: z.string(),
  reason: z.string(),
  status: z.string(),
  resolutionNote: z.string().nullable(),
  createdAt: z.string(),
});
export type PostingFailure = z.infer<typeof PostingFailureSchema>;

const entityQs = (entity?: string | null) => (entity ? `?entity=${encodeURIComponent(entity)}` : "");

export const listEntities = (token: string | null) => api("/api/wealth/entities", z.array(EntitySchema), { token });

/** F18/F39 — a chart-of-accounts entry with its derived balance (Principal-private). */
export const AccountSchema = z.object({
  id: z.string(),
  code: z.string(),
  name: z.string(),
  accountType: z.string(),
  currency: z.string(),
  balanceMinor: z.number(),
  subkind: z.string().nullable(),
});
export type Account = z.infer<typeof AccountSchema>;
export const listAccounts = (token: string | null, entity?: string | null) =>
  api(`/api/wealth/accounts${entityQs(entity)}`, z.array(AccountSchema), { token });

export type CreateEntityReq = {
  name: string;
  kind: string;
  jurisdiction: string | null;
  baseCurrency: string | null;
  parentEntityId: string | null;
  ownershipPct?: number | null;
};
export type UpdateEntityReq = {
  name: string;
  kind: string;
  jurisdiction: string | null;
  parentEntityId: string | null;
  ownershipPct?: number | null;
};

export const createEntity = (req: CreateEntityReq, token: string | null) =>
  api("/api/wealth/entities", EntitySchema, { method: "POST", body: req, token });
export const updateEntity = (id: string, req: UpdateEntityReq, token: string | null) =>
  api(`/api/wealth/entities/${id}`, EntitySchema, { method: "PATCH", body: req, token });

export const getNetWorth = (
  token: string | null,
  entity?: string | null,
  displayCurrency?: string | null,
) => {
  const qs = new URLSearchParams();
  if (entity) qs.set("entity", entity);
  if (displayCurrency) qs.set("displayCurrency", displayCurrency);
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return api(`/api/wealth/net-worth${suffix}`, NetWorthSchema, { token });
};

export const getBalanceSheet = (
  token: string | null,
  entity?: string | null,
  displayCurrency?: string | null,
  consolidated?: boolean,
) => {
  const qs = new URLSearchParams();
  if (entity) qs.set("entity", entity);
  if (displayCurrency) qs.set("displayCurrency", displayCurrency);
  if (consolidated !== undefined) qs.set("consolidated", String(consolidated));
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return api(`/api/wealth/balance-sheet${suffix}`, BalanceSheetSchema, { token });
};

export const listHoldings = (token: string | null, entity?: string | null, asOf?: string | null) => {
  const qs = new URLSearchParams();
  if (entity) qs.set("entity", entity);
  if (asOf) qs.set("asOf", asOf);
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return api(`/api/investments/holdings${suffix}`, z.array(HoldingSchema), { token });
};

export const SecuritySchema = z.object({
  id: z.string(),
  symbol: z.string(),
  name: z.string(),
  currency: z.string(),
  assetClass: z.string(),
});
export type Security = z.infer<typeof SecuritySchema>;
export const SellResultSchema = z.object({
  quantitySold: z.number(),
  proceedsMinor: z.number(),
  costBasisMinor: z.number(),
  realizedGainMinor: z.number(),
});
export type SellResult = z.infer<typeof SellResultSchema>;

export const listSecurities = (token: string | null) =>
  api("/api/investments/securities", z.array(SecuritySchema), { token });

export const listSecurityQuotes = (token: string | null, asOf?: string | null) => {
  const suffix = asOf ? `?asOf=${encodeURIComponent(asOf)}` : "";
  return api(`/api/investments/quotes${suffix}`, z.array(SecurityQuoteSchema), { token });
};

export const overrideSecurityPrice = (
  securityId: string,
  req: { priceMinor: number; effectiveDate?: string | null; reason: string },
  token: string | null,
) =>
  api(`/api/investments/securities/${securityId}/price-override`, PriceOverrideSchema, {
    method: "POST",
    body: {
      priceMinor: req.priceMinor,
      effectiveDate: req.effectiveDate ?? null,
      reason: req.reason,
    },
    token,
  });

export const refreshQuotes = (token: string | null) =>
  api("/api/investments/refresh-quotes", z.object({ updated: z.number() }), { method: "POST", token });
export const createSecurity = (
  req: { symbol: string; name: string; currency: string | null; assetClass: string | null },
  token: string | null,
) => api("/api/investments/securities", SecuritySchema, { method: "POST", body: req, token });
export const recordBuy = (
  req: { entityId: string; securityId: string; quantity: number; costBasisMinor: number; acquiredOn: string | null },
  token: string | null,
) => api("/api/investments/lots", z.object({ id: z.string() }), { method: "POST", body: req, token });
export const recordSell = (
  req: { entityId: string; securityId: string; quantity: number; proceedsMinor: number; on: string | null },
  token: string | null,
) => api("/api/investments/sell", SellResultSchema, { method: "POST", body: req, token });

export const getIncomeStatement = (
  token: string | null,
  from: string,
  to: string,
  entity?: string | null,
  displayCurrency?: string | null,
) => {
  const qs = new URLSearchParams({ from, to });
  if (entity) qs.set("entity", entity);
  if (displayCurrency) qs.set("displayCurrency", displayCurrency);
  return api(`/api/wealth/income-statement?${qs.toString()}`, IncomeStatementSchema, { token });
};

export const getPerformance = (
  token: string | null,
  params: { entity?: string | null; from?: string; to?: string; displayCurrency?: string | null; benchmarkSymbol?: string | null },
) => {
  const qs = new URLSearchParams();
  if (params.entity) qs.set("entity", params.entity);
  if (params.from) qs.set("from", params.from);
  if (params.to) qs.set("to", params.to);
  if (params.displayCurrency) qs.set("displayCurrency", params.displayCurrency);
  if (params.benchmarkSymbol) qs.set("benchmarkSymbol", params.benchmarkSymbol);
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return api(`/api/wealth/performance${suffix}`, PerformanceReportSchema, { token });
};

export const listDistributions = (token: string | null, entity?: string | null) =>
  api(`/api/investments/distributions${entityQs(entity)}`, z.array(DistributionSchema), { token });

export const recordDistribution = (
  req: {
    entityId: string;
    securityId: string;
    kind: string;
    grossAmountMinor: number;
    withholdingTaxMinor?: number;
    currency?: string | null;
    reinvestedQuantity?: number | null;
    paidOn?: string | null;
    notes?: string | null;
  },
  token: string | null,
) => api("/api/investments/distributions", DistributionSchema, { method: "POST", body: req, token });

export const applyCorporateAction = (
  req: {
    entityId: string;
    securityId: string;
    targetSecurityId?: string | null;
    actionType: string;
    effectiveDate?: string | null;
    ratioNumerator?: number;
    ratioDenominator?: number;
    cashAmountMinor?: number;
    basisAllocationPct?: number | null;
    notes?: string | null;
  },
  token: string | null,
) => api("/api/investments/corporate-actions", CorporateActionSchema, { method: "POST", body: req, token });

export const listLiabilities = (token: string | null, entity?: string | null) =>
  api(`/api/wealth/liabilities${entityQs(entity)}`, z.array(LiabilitySchema), { token });

export const createLiability = (
  req: {
    entityId: string;
    name: string;
    kind: string;
    currency?: string;
    principalOutstandingMinor: number;
    creditLimitMinor?: number | null;
    collateralValueMinor?: number | null;
    ltvLimitPct?: number | null;
    ltvWarningPct?: number | null;
    interestRateBps?: number;
  },
  token: string | null,
) => api("/api/wealth/liabilities", LiabilitySchema, { method: "POST", body: req, token });

export const recordLiabilityRepayment = (
  liabilityId: string,
  req: {
    eventKind?: string;
    principalMinor: number;
    interestMinor?: number;
    occurredOn?: string | null;
    postToLedger?: boolean;
    memo?: string | null;
  },
  token: string | null,
) =>
  api(
    `/api/wealth/liabilities/${liabilityId}/repayments`,
    z.object({ liability: LiabilitySchema }),
    { method: "POST", body: req, token },
  );

export const listOwnershipEdges = (token: string | null) =>
  api("/api/wealth/ownership-edges", z.array(OwnershipEdgeSchema), { token });

export const upsertOwnershipEdge = (
  req: { parentEntityId: string; childEntityId: string; ownershipPct: number; notes?: string | null },
  token: string | null,
) => api("/api/wealth/ownership-edges", OwnershipEdgeSchema, { method: "POST", body: req, token });

export const deleteOwnershipEdge = (id: string, token: string | null) =>
  api(`/api/wealth/ownership-edges/${id}`, z.object({ deleted: z.string() }), { method: "DELETE", token });

export const getBeneficialOwnership = (token: string | null) =>
  api("/api/wealth/entities/beneficial-ownership", z.array(BeneficialOwnershipEntrySchema), { token });

export const listPeriodLocks = (token: string | null, entity?: string | null) =>
  api(`/api/wealth/period-locks${entityQs(entity)}`, z.array(PeriodLockSchema), { token });

export const lockPeriod = (
  req: { entityId: string | null; periodEndDate: string; notes?: string | null },
  token: string | null,
) => api("/api/wealth/period-locks", PeriodLockSchema, { method: "POST", body: req, token });

export const unlockPeriod = (id: string, reason: string, token: string | null) =>
  api(`/api/wealth/period-locks/${id}/unlock`, PeriodLockSchema, { method: "POST", body: { reason }, token });

export type StatementQueryParams = {
  entity?: string | null;
  asOf?: string | null;
  from?: string | null;
  to?: string | null;
  displayCurrency?: string | null;
  consolidated?: boolean;
};

function statementQs(p: StatementQueryParams): string {
  const qs = new URLSearchParams();
  if (p.entity) qs.set("entity", p.entity);
  if (p.asOf) qs.set("asOf", p.asOf);
  if (p.from) qs.set("from", p.from);
  if (p.to) qs.set("to", p.to);
  if (p.displayCurrency) qs.set("displayCurrency", p.displayCurrency);
  if (p.consolidated !== undefined) qs.set("consolidated", String(p.consolidated));
  return qs.toString() ? `?${qs.toString()}` : "";
}

export const getStatementPack = (token: string | null, params: StatementQueryParams = {}) =>
  api(`/api/ledger/statements${statementQs(params)}`, StatementPackSchema, { token });

export async function downloadStatementFile(
  format: "pdf" | "csv",
  token: string | null,
  params: StatementQueryParams = {},
): Promise<void> {
  const headers: Record<string, string> = {};
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(`${API_URL}/api/ledger/statements/export.${format}${statementQs(params)}`, {
    method: "GET",
    headers,
  });
  if (!res.ok) {
    throw new ApiError(res.status, "export_failed", `Failed to export ${format.toUpperCase()} statement`);
  }
  const blob = await res.blob();
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = `kanzen-statement-${(params.displayCurrency ?? "gbp").toLowerCase()}.${format}`;
  document.body.appendChild(a);
  a.click();
  a.remove();
  URL.revokeObjectURL(url);
}

export const listPostingFailures = (token: string | null, status?: string) => {
  const qs = status ? `?status=${encodeURIComponent(status)}` : "";
  return api(`/api/ledger/posting-failures${qs}`, z.array(PostingFailureSchema), { token });
};

export const resolvePostingFailure = (
  id: string,
  req: { status: "resolved" | "dismissed"; note?: string | null },
  token: string | null,
) => api(`/api/ledger/posting-failures/${id}/resolve`, PostingFailureSchema, { method: "POST", body: req, token });
