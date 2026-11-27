import { render, screen, fireEvent, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AuthProvider } from "../state/AuthContext";

const { recordSell, overrideSecurityPrice, recordDistribution, applyCorporateAction, updateTenantPreferences } =
  vi.hoisted(() => ({
    recordSell: vi.fn(async () => ({
      quantitySold: 5,
      proceedsMinor: 50000,
      costBasisMinor: 45000,
      realizedGainMinor: 5000,
    })),
    overrideSecurityPrice: vi.fn(async (secId: string, req: { priceMinor: number; reason: string }) => ({
      id: "pov1",
      securityId: secId,
      priceMinor: req.priceMinor,
      currency: "GBP",
      effectiveDate: "2026-11-26",
      reason: req.reason,
      createdBy: "u1",
      createdAt: "2026-11-26T18:00:00Z",
    })),
    recordDistribution: vi.fn(async () => ({
      id: "dist1",
      entityId: "e1",
      securityId: "s1",
      symbol: "VWRL",
      kind: "cash_dividend",
      grossAmountMinor: 125000,
      withholdingTaxMinor: 0,
      netAmountMinor: 125000,
      currency: "GBP",
      reinvestedQuantity: null,
      reinvestedLotId: null,
      exDate: null,
      paidOn: "2026-05-15",
      notes: null,
    })),
    applyCorporateAction: vi.fn(async () => ({
      id: "ca1",
      entityId: "e1",
      securityId: "s1",
      symbol: "VWRL",
      targetSecurityId: null,
      actionType: "stock_split",
      effectiveDate: "2026-06-01",
      ratioNumerator: 2,
      ratioDenominator: 1,
      cashAmountMinor: 0,
      basisAllocationPct: null,
      lotAdjustments: [],
      notes: null,
    })),
    updateTenantPreferences: vi.fn(async (_t: string | null, patch: unknown) => patch),
  }));

vi.mock("../services/system", () => ({
  getTenantPreferences: async () => ({
    approvalThresholdGbpMinor: 150000,
    approvalThresholdSgdMinor: 250000,
    displayCurrency: "native",
    varianceFlagPct: 15,
    billReminderDays: 5,
    onepasswordVaults: [],
  }),
  updateTenantPreferences,
}));

vi.mock("../services/tax", () => ({
  getComprehensiveTaxEstimate: async () => ({
    status: "complete",
    jurisdiction: "uk",
    taxYear: "2025-26",
    periodStart: "2025-04-06",
    periodEnd: "2026-04-05",
    rulesetVersion: "uk-hmrc-2025-26.v1",
    roundingPolicy: "HMRC whole-pound favorable/half-down",
    disclaimer: "Indicative UK HMRC ruleset estimate only — not professional tax advice and never submitted to HMRC.",
    assumptions: [],
    missingOrUnsupportedReasons: [],
    incomeTax: {
      grossNonSavingsMinor: 6000000,
      effectivePersonalAllowanceMinor: 1257000,
      personalAllowanceTaperedMinor: 0,
      taxableNonSavingsMinor: 4743000,
      totalIncomeTaxMinor: 1143200,
      bands: [],
    },
    dividendTax: {
      grossDividendsMinor: 125000,
      shelteredByPersonalAllowanceMinor: 0,
      dividendAllowanceUsedMinor: 50000,
      taxableDividendsMinor: 75000,
      totalDividendTaxMinor: 25312,
      fromPortfolioDistributionsMinor: 125000,
      bands: [],
    },
    nationalInsurance: {
      employmentEarningsMinor: 6000000,
      selfEmploymentProfitsMinor: 0,
      class1Minor: 321060,
      class4Minor: 0,
      totalNiMinor: 321060,
      bands: [],
    },
    capitalGainsTax: {
      realizedGainsMinor: 500000,
      realizedLossesMinor: 0,
      netGainsBeforeExemptionMinor: 500000,
      annualExemptUsedMinor: 300000,
      taxableGainsMinor: 200000,
      totalCgtMinor: 48000,
      disposalCount: 1,
      bands: [],
    },
    corporationTax: {
      taxableProfitsMinor: 0,
      associatedCompanies: 0,
      effectiveLowerLimitMinor: 5000000,
      effectiveUpperLimitMinor: 25000000,
      marginalReliefMinor: 0,
      totalCorporationTaxMinor: 0,
      effectiveRatePct: 0,
      rateRegime: "none",
    },
    totalPersonalTaxAndNiMinor: 1537572,
    totalEstimatedLiabilityMinor: 1537572,
  }),
}));

vi.mock("../services/wealth", () => ({
  listEntities: async () => [
    { id: "e1", name: "Flavian (Individual)", kind: "individual", jurisdiction: "UK", baseCurrency: "GBP", parentEntityId: null },
  ],
  getNetWorth: async (_token: string | null, _ent?: string | null, disp?: string | null) => ({
    entityId: null,
    cashAndOtherMinor: 500000,
    investmentsMinor: 98000,
    illiquidAssetsMinor: 2500000,
    assetsMinor: 598000,
    liabilitiesMinor: 0,
    netMinor: 598000,
    illiquidStaleCount: 1,
    illiquidItems: [
      {
        assetId: "art1",
        title: "Hockney Print",
        vertical: "art",
        amountMinor: 2500000,
        currency: "GBP",
        valuedAt: "2024-05-01",
        valuationKind: "appraisal",
        ageDays: 420,
        freshness: "illiquid_stale",
      },
    ],
    displayCurrency: disp ?? "GBP",
    nativeBreakdown: [
      { currency: "GBP", nativeAmountMinor: 518000, convertedAmountMinor: 518000 },
      { currency: "USD", nativeAmountMinor: 100000, convertedAmountMinor: 80000 },
    ],
    fxRatesUsed: [
      {
        pair: "USD/GBP",
        baseCurrency: "USD",
        quoteCurrency: "GBP",
        rate: 0.8,
        effectiveDate: "2026-05-01",
        provider: "ecb",
        freshness: "fresh",
        isOverride: false,
      },
    ],
    unconvertibleComponents: [],
  }),
  getPerformance: async () => ({
    entityId: null,
    from: "2026-01-01",
    to: "2026-05-28",
    currency: "GBP",
    startValueMinor: 500000,
    endValueMinor: 605000,
    netContributionsMinor: 0,
    distributionsMinor: 12500,
    twrPct: 21.0,
    annualizedTwrPct: 52.4,
    subPeriods: [],
    benchmark: { symbol: "VWRL", startPriceMinor: 10000, endPriceMinor: 11500, benchmarkReturnPct: 15.0, alphaPct: 6.0 },
    methodology: "GIPS exact sub-period geometric chain-linked Time-Weighted Return (TWR)",
  }),
  listLiabilities: async () => [
    {
      id: "lb1",
      entityId: "e1",
      glAccountId: null,
      name: "Lombard Margin Facility",
      kind: "margin_loan",
      currency: "GBP",
      principalOutstandingMinor: 750000,
      creditLimitMinor: 1000000,
      creditUtilizationPct: 75.0,
      effectiveCollateralMinor: 1331000,
      currentLtvPct: 56.35,
      ltvLimitPct: 60.0,
      ltvWarningPct: 50.0,
      ltvWarning: true,
      ltvBreached: false,
      marginStatus: "approaching_limit",
      interestRateBps: 475,
      counterpartyEntityId: null,
    },
  ],
  recordLiabilityRepayment: vi.fn(),
  getBalanceSheet: async () => ({ entityId: null, assetsMinor: 598000, liabilitiesMinor: 0, equityMinor: 598000, balances: true }),
  listHoldings: async () => [
    {
      securityId: "s1",
      symbol: "VWRL",
      quantity: 10,
      costBasisMinor: 90000,
      marketValueMinor: 98000,
      unrealizedGainMinor: 8000,
      freshness: "weekend_carry",
      isOverride: false,
      currency: "GBP",
    },
  ],
  getIncomeStatement: async () => ({ entityId: null, from: "2026-01-01", to: "2026-05-28", incomeMinor: 1200000, expenseMinor: 450000, netMinor: 750000 }),
  listSecurities: async () => [{ id: "s1", symbol: "VWRL", name: "Vanguard FTSE All-World", currency: "GBP", assetClass: "equity" }],
  recordBuy: vi.fn(async () => ({ id: "lot1" })),
  recordSell,
  recordDistribution,
  applyCorporateAction,
  createSecurity: vi.fn(),
  refreshQuotes: vi.fn(async () => ({ updated: 3 })),
  overrideSecurityPrice,
}));

vi.mock("../services/fx", () => ({
  listCurrencies: async () => [{ code: "GBP", symbol: "£", decimals: 2 }, { code: "USD", symbol: "$", decimals: 2 }],
  getFxRates: async () => ({
    asOf: "2026-11-28",
    reportingCurrency: "GBP",
    rates: [
      { baseCurrency: "USD", quoteCurrency: "GBP", rate: 0.8, effectiveDate: "2026-11-27", observedAt: "2026-11-27T16:00:00Z", provider: "ecb", freshness: "weekend_carry", isOverride: false, overrideReason: null },
    ],
    overrides: [],
  }),
  refreshFxRates: vi.fn(async () => ({ updated: 4, daysBackfilled: 1, provider: "ecb" })),
  setFxOverride: vi.fn(),
}));

import { Wealth } from "../pages/Wealth";

const renderWealth = () =>
  render(
    <MemoryRouter>
      <QueryClientProvider client={new QueryClient()}>
        <AuthProvider><Wealth /></AuthProvider>
      </QueryClientProvider>
    </MemoryRouter>,
  );

beforeEach(() => localStorage.setItem("kanzen.token", "t"));

describe("Wealth", () => {
  it("shows consolidated net worth, native currency breakdown, TWR performance, illiquid staleness & margin LTV alerts", async () => {
    renderWealth();
    expect(screen.getByRole("heading", { name: "Net worth" })).toBeInTheDocument();
    expect(await screen.findByTestId("networth-net")).toHaveTextContent("£5,980");
    expect(await screen.findByTestId("twr-pct")).toHaveTextContent("+21.00%");
    expect(await screen.findByTestId("illiquid-valuation-row")).toHaveTextContent("Hockney Print");
    expect(screen.getByText("illiquid stale (>365d)")).toBeInTheDocument();
    expect(screen.getByText("LTV 56.4% / 60%")).toBeInTheDocument();
    expect(screen.getAllByTestId("native-bucket-chip")).toHaveLength(2);
    expect(await screen.findByText("VWRL")).toBeInTheDocument();
    expect(screen.getAllByText("weekend carry").length).toBeGreaterThanOrEqual(1);
    expect(screen.getByText("+£80")).toBeInTheDocument();
    expect(screen.getByText("balanced")).toBeInTheDocument();
  });

  it("#37 — switches display currency and offers saving it as the household preference", async () => {
    renderWealth();
    await screen.findByTestId("networth-net");
    fireEvent.click(screen.getByTestId("display-ccy-USD"));
    const saveBtn = await screen.findByTestId("save-display-currency-pref");
    fireEvent.click(saveBtn);
    await waitFor(() =>
      expect(updateTenantPreferences).toHaveBeenCalledWith(
        "t",
        expect.objectContaining({ displayCurrency: "USD" }),
      ),
    );
  });

  it("#21 — records a dividend or corporate action from the Investments modal", async () => {
    renderWealth();
    await screen.findByText("VWRL");
    fireEvent.click(screen.getByTestId("dividend-corp-btn"));
    const modal = await screen.findByTestId("dividend-corp-action-modal");
    fireEvent.change(within(modal).getByLabelText("Gross amount"), { target: { value: "1250.00" } });
    fireEvent.click(within(modal).getByRole("button", { name: "Record distribution" }));
    await waitFor(() =>
      expect(recordDistribution).toHaveBeenCalledWith(
        expect.objectContaining({ entityId: "e1", securityId: "s1", grossAmountMinor: 125000 }),
        "t",
      ),
    );
  });

  it("#16 — Principal overrides a security price with integer minor units and an audit reason", async () => {
    renderWealth();
    await screen.findByText("VWRL");
    fireEvent.click(screen.getByTestId("override-quote-btn"));
    const modal = await screen.findByTestId("quote-override-modal");
    fireEvent.change(within(modal).getByLabelText("Override unit price"), { target: { value: "104.50" } });
    fireEvent.change(within(modal).getByLabelText("Quote override reason"), { target: { value: "Quarterly NAV statement" } });
    fireEvent.click(within(modal).getByRole("button", { name: "Save price override" }));

    await waitFor(() =>
      expect(overrideSecurityPrice).toHaveBeenCalledWith(
        "s1",
        expect.objectContaining({ priceMinor: 10450, reason: "Quarterly NAV statement" }),
        "t",
      ),
    );
  });

  it("records a sell trade and surfaces the realised gain", async () => {
    renderWealth();
    fireEvent.click(await screen.findByRole("button", { name: "Record trade" }));
    const modal = await screen.findByTestId("trade-modal");
    fireEvent.click(within(modal).getByRole("tab", { name: "Sell" }));
    fireEvent.change(within(modal).getByLabelText("Quantity"), { target: { value: "5" } });
    fireEvent.change(within(modal).getByLabelText("Proceeds"), { target: { value: "500.00" } });
    fireEvent.click(within(modal).getByRole("button", { name: "Record sell" }));
    await waitFor(() =>
      expect(recordSell).toHaveBeenCalledWith(
        expect.objectContaining({ entityId: "e1", securityId: "s1", quantity: 5, proceedsMinor: 50000 }),
        "t",
      ),
    );
    expect(await screen.findByTestId("trade-result")).toHaveTextContent("+£50");
  });
});
