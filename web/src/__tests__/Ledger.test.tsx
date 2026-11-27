import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AuthProvider } from "../state/AuthContext";

const { downloadStatementFile, resolvePostingFailure } = vi.hoisted(() => ({
  downloadStatementFile: vi.fn(async () => undefined),
  resolvePostingFailure: vi.fn(async () => ({
    id: "pf1",
    sourceEventId: null,
    idempotencyKey: "k1",
    eventType: "mystery.event",
    reason: "unsupported_domain_event",
    status: "dismissed",
    resolutionNote: null,
    createdAt: "2026-05-01T00:00:00Z",
  })),
}));

vi.mock("../services/system", () => ({
  getTenantPreferences: async () => ({
    approvalThresholdGbpMinor: 150000,
    approvalThresholdSgdMinor: 250000,
    displayCurrency: "GBP",
    varianceFlagPct: 15,
    billReminderDays: 5,
    onepasswordVaults: [],
  }),
  updateTenantPreferences: vi.fn(),
}));

vi.mock("../services/wealth", () => ({
  listAccounts: vi.fn(async () => [
    { id: "a1", code: "toby-cash", name: "Coutts current", accountType: "asset", currency: "GBP", balanceMinor: 500000, subkind: null },
    { id: "a2", code: "toby-equity", name: "Opening equity", accountType: "equity", currency: "GBP", balanceMinor: -500000, subkind: null },
  ]),
  getStatementPack: vi.fn(async () => ({
    entityId: null,
    entityLabel: "Consolidated Household",
    consolidated: true,
    asOf: "2026-05-10",
    from: "2026-01-01",
    to: "2026-05-10",
    displayCurrency: "GBP",
    preferenceCurrency: "GBP",
    fallbackApplied: false,
    convertedTotalMinor: 500000,
    balanceSheet: {
      asOf: "2026-05-10",
      displayCurrency: "GBP",
      assetsMinor: 500000,
      liabilitiesMinor: 0,
      historicalEquityMinor: 498500,
      ctaTranslationReserveMinor: 1500,
      equityMinor: 500000,
      eliminatedAssetsMinor: 0,
      eliminatedLiabilitiesMinor: 0,
      balances: true,
      lines: [],
      nativeBreakdown: [],
    },
    incomeStatement: {
      from: "2026-01-01",
      to: "2026-05-10",
      displayCurrency: "GBP",
      incomeMinor: 120000,
      expenseMinor: 20000,
      netMinor: 100000,
      eliminatedIncomeMinor: 0,
      eliminatedExpenseMinor: 0,
      lines: [],
      tradingPositions: [],
      nativeBreakdown: [],
    },
    netWorth: {
      entityId: null,
      cashAndOtherMinor: 500000,
      investmentsMinor: 0,
      assetsMinor: 500000,
      liabilitiesMinor: 0,
      netMinor: 500000,
    },
    nativeBreakdown: [{ currency: "GBP", nativeAmountMinor: 500000, convertedAmountMinor: 500000 }],
    fxRatesUsed: [],
    unconvertibleComponents: [],
  })),
  listPostingFailures: vi.fn(async () => [
    {
      id: "pf1",
      sourceEventId: null,
      idempotencyKey: "k1",
      eventType: "mystery.event",
      reason: "unsupported_domain_event",
      status: "needs_review",
      resolutionNote: null,
      createdAt: "2026-05-01T00:00:00Z",
    },
  ]),
  resolvePostingFailure,
  downloadStatementFile,
}));

const accountRegister = vi.hoisted(() =>
  vi.fn(async () => [
    {
      transactionId: "t1",
      kind: "opening_balance",
      description: "Opening balance",
      occurredOn: "2026-01-01",
      amountMinor: 500000,
      memo: "opening cash",
    },
  ]),
);
vi.mock("../services/ledger", () => ({ accountRegister }));

import { Ledger } from "../pages/Ledger";

const renderLedger = () =>
  render(
    <MemoryRouter>
      <QueryClientProvider client={new QueryClient()}>
        <AuthProvider><Ledger /></AuthProvider>
      </QueryClientProvider>
    </MemoryRouter>,
  );

beforeEach(() => {
  localStorage.setItem("kanzen.token", "t");
  accountRegister.mockClear();
  downloadStatementFile.mockClear();
});

describe("Ledger (Statements)", () => {
  it("lists the chart of accounts, shows translated CTA statement summary, and loads the first account register", async () => {
    renderLedger();
    expect(await screen.findAllByTestId("account-row")).toHaveLength(2);
    expect(screen.getByText("Coutts current")).toBeInTheDocument();
    expect(await screen.findByTestId("translated-statement-summary")).toBeInTheDocument();
    expect(await screen.findByTestId("register-row")).toBeInTheDocument();
    expect(screen.getByText("Opening balance")).toBeInTheDocument();
    expect(accountRegister).toHaveBeenCalledWith("a1", "t");
  });

  it("selecting another account loads its register", async () => {
    renderLedger();
    await screen.findAllByTestId("account-row");
    fireEvent.click(screen.getByText("Opening equity"));
    await waitFor(() => expect(accountRegister).toHaveBeenCalledWith("a2", "t"));
  });

  it("#37 & #32 — downloads formal Kanzen Statement PDF/CSV and dismisses reviewable domain-event exceptions", async () => {
    renderLedger();
    await screen.findAllByTestId("account-row");
    fireEvent.click(screen.getByTestId("download-statement-pdf"));
    await waitFor(() =>
      expect(downloadStatementFile).toHaveBeenCalledWith("pdf", "t", expect.objectContaining({ consolidated: true })),
    );

    fireEvent.click(screen.getByTestId("download-statement-csv"));
    await waitFor(() =>
      expect(downloadStatementFile).toHaveBeenCalledWith("csv", "t", expect.objectContaining({ consolidated: true })),
    );

    expect(await screen.findByTestId("posting-failure-row")).toHaveTextContent("mystery.event");
    fireEvent.click(screen.getByRole("button", { name: "Dismiss" }));
    await waitFor(() => expect(resolvePostingFailure).toHaveBeenCalledWith("pf1", { status: "dismissed" }, "t"));
  });
});
