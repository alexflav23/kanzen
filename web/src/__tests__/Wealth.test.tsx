import { render, screen, fireEvent, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AuthProvider } from "../state/AuthContext";

const { recordSell, overrideSecurityPrice } = vi.hoisted(() => ({
  recordSell: vi.fn(async () => ({ quantitySold: 5, proceedsMinor: 50000, costBasisMinor: 45000, realizedGainMinor: 5000 })),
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
}));

vi.mock("../services/wealth", () => ({
  listEntities: async () => [
    { id: "e1", name: "Flavian (Individual)", kind: "individual", jurisdiction: "UK", baseCurrency: "GBP", parentEntityId: null },
  ],
  getNetWorth: async () => ({ entityId: null, cashAndOtherMinor: 500000, investmentsMinor: 98000, assetsMinor: 598000, liabilitiesMinor: 0, netMinor: 598000 }),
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
    },
  ],
  getIncomeStatement: async () => ({ entityId: null, from: "2026-01-01", to: "2026-05-28", incomeMinor: 1200000, expenseMinor: 450000, netMinor: 750000 }),
  listSecurities: async () => [{ id: "s1", symbol: "VWRL", name: "Vanguard FTSE All-World", currency: "GBP", assetClass: "equity" }],
  recordBuy: vi.fn(async () => ({ id: "lot1" })),
  recordSell,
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
  it("shows the consolidated net worth, a holding with its unrealised gain and quote freshness pill, and a balanced sheet", async () => {
    renderWealth();
    expect(screen.getByRole("heading", { name: "Net worth" })).toBeInTheDocument();
    expect(await screen.findByTestId("networth-net")).toHaveTextContent("£5,980");
    expect(await screen.findByText("VWRL")).toBeInTheDocument();
    expect(screen.getAllByText("weekend carry").length).toBeGreaterThanOrEqual(1);
    expect(screen.getByText("+£80")).toBeInTheDocument();
    expect(screen.getByText("balanced")).toBeInTheDocument();
  });

  it("F40 — Refresh quotes re-quotes securities from market data", async () => {
    const { refreshQuotes } = await import("../services/wealth");
    renderWealth();
    await screen.findByText("VWRL");
    fireEvent.click(screen.getByTestId("refresh-quotes"));
    await waitFor(() => expect(refreshQuotes).toHaveBeenCalledWith("t"));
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

  it("shows the income statement for the period and offers a CSV export", async () => {
    renderWealth();
    expect(await screen.findByTestId("income-statement")).toBeInTheDocument();
    expect(screen.getByTestId("is-income")).toHaveTextContent("£12,000");
    expect(screen.getByTestId("is-net")).toHaveTextContent("£7,500");
    expect(screen.getByRole("button", { name: "Export statement CSV" })).toBeInTheDocument();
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
