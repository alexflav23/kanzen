import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AuthProvider } from "../state/AuthContext";

const h = vi.hoisted(() => {
  const e = (id: string, payee: string, amt: number) => ({
    id,
    payee,
    amountMinor: amt,
    currency: "GBP",
    status: "pending_approval",
    deductible: false,
    vatReclaimable: false,
  });
  return {
    pending: [e("e1", "Bonhams appraisal", 180000), e("e2", "Restoration deposit", 250000)],
    connStatus: "disconnected" as "disconnected" | "active" | "expired",
  };
});

vi.mock("../services/finance", () => ({
  listBills: async () => [
    { id: "b1", payee: "Thames Water", amountMinor: 14500, currency: "GBP", varianceFlag: false, propertyId: "p1", category: "utilities" },
    { id: "b2", payee: "British Gas", amountMinor: 22000, currency: "GBP", varianceFlag: true, propertyId: "p1", category: "utilities" },
  ],
  createBill: vi.fn(async (req: { payee: string; amountMinor: number; currency: string; propertyId: string | null; category: string | null }) => ({
    id: "bNew",
    payee: req.payee,
    amountMinor: req.amountMinor,
    currency: req.currency,
    varianceFlag: false,
    propertyId: req.propertyId,
    category: req.category,
  })),
  listPayments: async () => [],
  markPaid: vi.fn(),
  listBudgets: async () => [
    { id: "bud1", propertyId: "p1", propertyName: "Wardian — Apt 5206", categoryId: null, categoryName: null, period: "monthly", amountMinor: 200000, actualMinor: 65000, currency: "GBP" },
  ],
  createBudget: vi.fn(async (req: { period: string; amountMinor: number }) => ({
    id: "budNew",
    propertyId: null,
    propertyName: null,
    categoryId: null,
    categoryName: null,
    period: req.period,
    amountMinor: req.amountMinor,
    actualMinor: 0,
    currency: "GBP",
  })),
  deleteBudget: vi.fn(async (id: string) => ({ deleted: id })),
  listMethods: async () => [{ id: "m1", displayName: "Coutts current", last4: "1234" }],
  createMethod: vi.fn(async (req: { displayName: string; last4: string | null }) => ({ id: "mNew", displayName: req.displayName, last4: req.last4 })),
  schedulePayment: vi.fn(async (req: { mode: string }) => ({ id: "pNew", mode: req.mode, state: "scheduled" })),
  EXPENSE_THRESHOLDS: { GBP: 150000, SGD: 250000 },
  submitExpense: vi.fn(async (req: { payee: string | null; amountMinor: number; currency: string; deductible: boolean; vatReclaimable: boolean }) => ({
    id: "exNew",
    payee: req.payee,
    amountMinor: req.amountMinor,
    currency: req.currency,
    status: req.amountMinor >= 150000 ? "pending_approval" : "approved",
    deductible: req.deductible,
    vatReclaimable: req.vatReclaimable,
  })),
  listExpenses: async (_t: string | null, status?: string | null) => (status === "pending_approval" ? h.pending : []),
  approveExpense: async (id: string) => {
    h.pending = h.pending.filter((e) => e.id !== id);
    return { id, payee: "x", amountMinor: 0, currency: "GBP", status: "approved", deductible: false, vatReclaimable: false };
  },
  rejectExpense: async (id: string) => {
    h.pending = h.pending.filter((e) => e.id !== id);
    return { id, payee: "x", amountMinor: 0, currency: "GBP", status: "rejected", deductible: false, vatReclaimable: false };
  },
  getIncomeEstimate: async (_t: string | null, incomeMinor: number) => ({
    grossMinor: incomeMinor,
    estimatedTaxMinor: 5212600,
    takeHomeMinor: incomeMinor - 5212600,
    effectiveRatePct: 35,
  }),
  getDeductibleReport: async () => ({ deductibleTotalMinor: 184000, vatReclaimableTotalMinor: 30667, deductibleCount: 1 }),
  getBankConnection: vi.fn(async (_t: string | null, accountId: string) => ({
    accountId,
    connected: h.connStatus === "active",
    provider: h.connStatus === "active" ? "gocardless" : null,
    institutionId: h.connStatus === "active" ? "COUTTS_COUTGB22" : null,
    institutionName: h.connStatus === "active" ? "Coutts & Co" : null,
    requisitionId: h.connStatus === "active" ? "req-1" : null,
    consentUrl: null,
    consentExpiresAt: "2027-02-20T00:00:00Z",
    lastSyncedAt: "2026-11-26T12:00:00Z",
    cursorDate: "2026-11-26",
    status: h.connStatus,
    lastError: null,
  })),
  connectBankAccount: vi.fn(async (_t: string | null, accountId: string, req: { institutionId: string }) => {
    h.connStatus = "active";
    return {
      accountId,
      connected: true,
      provider: "gocardless",
      institutionId: req.institutionId,
      institutionName: "Coutts & Co",
      requisitionId: "req-1",
      consentUrl: "https://ob.gocardless.test/start/req-1",
      consentExpiresAt: "2027-02-20T00:00:00Z",
      lastSyncedAt: null,
      cursorDate: null,
      status: "active",
      lastError: null,
    };
  }),
  disconnectBankAccount: vi.fn(async (_t: string | null, accountId: string) => {
    h.connStatus = "disconnected";
    return {
      accountId,
      connected: false,
      provider: "gocardless",
      institutionId: "COUTTS_COUTGB22",
      institutionName: "Coutts & Co",
      requisitionId: "req-1",
      consentUrl: null,
      consentExpiresAt: null,
      lastSyncedAt: null,
      cursorDate: null,
      status: "disconnected",
      lastError: null,
    };
  }),
  previewBankCsv: vi.fn(async () => ({
    validCount: 1,
    duplicateCount: 1,
    errorCount: 1,
    rows: [
      {
        rowNumber: 1,
        postedOn: "2026-11-20",
        description: "Waitrose",
        merchant: null,
        signedAmountMinor: -4200,
        amountMinor: 4200,
        direction: "debit",
        currency: "GBP",
        providerTxId: null,
        dedupFingerprint: "fp-dup",
        duplicateInFile: false,
        duplicateInDb: true,
        errors: [],
        status: "duplicate",
      },
      {
        rowNumber: 2,
        postedOn: "2026-11-21",
        description: "Harrods Knightsbridge",
        merchant: null,
        signedAmountMinor: -18500,
        amountMinor: 18500,
        direction: "debit",
        currency: "GBP",
        providerTxId: null,
        dedupFingerprint: "fp-ready",
        duplicateInFile: false,
        duplicateInDb: false,
        errors: [],
        status: "ready",
      },
      {
        rowNumber: 3,
        postedOn: null,
        description: "Broken Date Row",
        merchant: null,
        signedAmountMinor: -1250,
        amountMinor: 1250,
        direction: "debit",
        currency: "GBP",
        providerTxId: null,
        dedupFingerprint: null,
        duplicateInFile: false,
        duplicateInDb: false,
        errors: ["Invalid date 'bad-date'"],
        status: "invalid",
      },
    ],
  })),
  commitBankCsv: vi.fn(async (_t: string | null, _acct: string, rows: unknown[]) => ({
    parsed: rows.length,
    inserted: rows.length,
  })),
}));

vi.mock("../services/bank", () => ({
  listAccounts: async () => [{ id: "acc1", name: "Coutts current", currency: "GBP", kind: "current" }],
  listTransactions: async () => [
    { id: "t1", providerTxId: "p1", bookedOn: "2026-05-10", amountMinor: 4200, currency: "GBP", direction: "debit", description: "Waitrose", merchant: "Waitrose", reconciliationState: "unmatched" },
  ],
  getSuggestions: async () => [
    {
      txn: { id: "t1", bookedOn: "2026-05-10", amountMinor: 184000, currency: "GBP", description: "Hudson Sandler Ltd", merchant: "Hudson Sandler" },
      candidates: [{ receiptId: "r1", merchant: "Hudson Sandler", totalMinor: 184000, currency: "GBP", score: 100, reasons: ["amount matches exactly", "merchant matches", "same currency"] }],
    },
    {
      txn: { id: "t2", bookedOn: "2026-05-12", amountMinor: 9999, currency: "GBP", description: "Unknown", merchant: null },
      candidates: [],
    },
  ],
  matchTxn: vi.fn(async () => ({ matchId: "m1", state: "matched" })),
  syncAccount: vi.fn(async () => ({ parsed: 5, inserted: 5 })),
}));

vi.mock("../services/properties", () => ({
  listProperties: async () => [{ id: "p1", name: "Wardian — Apt 5206", jurisdiction: "GB", currency: "GBP", status: "active", rooms: 0, assets: 0, bills: 0, vendors: 0 }],
}));

vi.mock("../services/receipts", () => ({
  listReceipts: async () => [
    { id: "rc1", kind: "receipt", merchant: "Waitrose", totalMinor: 5470, taxMinor: 912, receiptDate: "2026-11-19", category: "Groceries", currency: "GBP", status: "needs_review", postedExpenseId: null },
  ],
  getReceipt: async () => ({
    receipt: { id: "rc1", kind: "receipt", merchant: "Waitrose", totalMinor: 5470, taxMinor: 912, receiptDate: "2026-11-19", category: "Groceries", currency: "GBP", status: "needs_review", postedExpenseId: null },
    lines: [
      { id: "l1", lineNo: 1, description: "Nespresso pods Arpeggio", totalMinor: 3200, currency: "GBP", brandNorm: "nespresso", suggestedCategory: "Groceries", confirmedCategory: null, status: "parsed" },
      { id: "l2", lineNo: 2, description: "Frantoia olive oil 1L", totalMinor: 1280, currency: "GBP", brandNorm: "frantoia", suggestedCategory: "Groceries", confirmedCategory: null, status: "parsed" },
    ],
    document: { id: "doc1", name: "waitrose.pdf", contentType: "application/pdf", sizeBytes: 1024, sha256: "abc123", immutable: true, downloadUrl: "http://localhost:28080/api/blobs/tok", expiresInSeconds: 300 },
    lowConfidenceFields: ["taxMinor"],
    parseRuns: [
      { id: "pr2", runNumber: 2, modelVersion: "bedrock-claude-v2", schemaVersion: "2026-11-v1", overallConfidence: 0.91, fieldConfidences: { taxMinor: 0.72 }, lowConfidenceFields: ["taxMinor"], extractedFields: {}, supersededByRunId: null, createdAt: "2026-11-26T10:05:00Z" },
      { id: "pr1", runNumber: 1, modelVersion: "bedrock-claude-v1", schemaVersion: "2026-11-v1", overallConfidence: 0.78, fieldConfidences: { taxMinor: 0.65 }, lowConfidenceFields: ["taxMinor"], extractedFields: {}, supersededByRunId: "pr2", createdAt: "2026-11-26T10:00:00Z" },
    ],
  }),
  uploadReceipt: vi.fn(),
  updateReceipt: vi.fn(async (_t: string | null, id: string, req: { merchant?: string | null; totalMinor?: number | null }) => ({
    receipt: { id, kind: "receipt", merchant: req.merchant ?? "Waitrose", totalMinor: req.totalMinor ?? 5470, currency: "GBP", status: "confirmed", postedExpenseId: null },
    lines: [],
    lowConfidenceFields: [],
    parseRuns: [],
  })),
  reparseReceipt: vi.fn(async (_t: string | null, id: string) => ({
    receipt: { id, kind: "receipt", merchant: "Waitrose", totalMinor: 5470, currency: "GBP", status: "parsed", postedExpenseId: null },
    lines: [],
    lowConfidenceFields: [],
    parseRuns: [],
  })),
  postReceiptExpense: vi.fn(async (_t: string | null, id: string) => ({
    receiptId: id,
    expenseId: "exp-posted-1",
    status: "approved",
    amountMinor: 5470,
    currency: "GBP",
    alreadyPosted: false,
  })),
}));

vi.mock("../services/fx", () => ({
  listCurrencies: async () => [{ code: "GBP", symbol: "£", decimals: 2 }, { code: "USD", symbol: "$", decimals: 2 }],
  getFxRates: async () => ({
    asOf: "2026-11-26",
    reportingCurrency: "GBP",
    rates: [
      { baseCurrency: "USD", quoteCurrency: "GBP", rate: 0.8, effectiveDate: "2026-11-26", observedAt: "2026-11-26T16:00:00Z", provider: "ecb", freshness: "fresh", isOverride: false, overrideReason: null },
      { baseCurrency: "CHF", quoteCurrency: "GBP", rate: 0.88, effectiveDate: "2026-11-10", observedAt: "2026-11-10T16:00:00Z", provider: "ecb", freshness: "stale", isOverride: false, overrideReason: null },
    ],
    overrides: [],
  }),
  refreshFxRates: vi.fn(async () => ({ updated: 8, daysBackfilled: 90, provider: "ecb" })),
  setFxOverride: vi.fn(async (req: { baseCurrency: string; quoteCurrency: string; rate: number; reason: string }) => ({
    id: "ov1",
    baseCurrency: req.baseCurrency,
    quoteCurrency: req.quoteCurrency,
    rate: req.rate,
    effectiveDate: "2026-11-26",
    reason: req.reason,
    createdBy: "u1",
    createdAt: "2026-11-26T17:00:00Z",
  })),
}));

import { Finance } from "../pages/Finance";
import {
  createBill,
  submitExpense,
  createMethod,
  schedulePayment,
  createBudget,
  connectBankAccount,
  disconnectBankAccount,
  previewBankCsv,
  commitBankCsv,
} from "../services/finance";
import { updateReceipt, reparseReceipt, postReceiptExpense } from "../services/receipts";
import { refreshFxRates, setFxOverride } from "../services/fx";

const renderFinance = () =>
  render(
    <QueryClientProvider client={new QueryClient()}>
      <AuthProvider><Finance /></AuthProvider>
    </QueryClientProvider>,
  );

beforeEach(() => {
  h.pending = [
    { id: "e1", payee: "Bonhams appraisal", amountMinor: 180000, currency: "GBP", status: "pending_approval", deductible: false, vatReclaimable: false },
    { id: "e2", payee: "Restoration deposit", amountMinor: 250000, currency: "GBP", status: "pending_approval", deductible: false, vatReclaimable: false },
  ];
  h.connStatus = "disconnected";
  localStorage.setItem("kanzen.token", "t");
});

describe("Finance", () => {
  it("adds a recurring bill via the modal (payee · category · amount → minor units)", async () => {
    renderFinance();
    await screen.findAllByTestId("bill-row");
    fireEvent.click(screen.getByRole("button", { name: "Add bill" }));
    const modal = await screen.findByTestId("add-bill");
    fireEvent.change(within(modal).getByLabelText("Payee"), { target: { value: "Hyperoptic" } });
    fireEvent.change(within(modal).getByLabelText("Amount"), { target: { value: "35.00" } });
    fireEvent.click(within(modal).getByRole("button", { name: "Add bill" }));
    await waitFor(() =>
      expect(createBill).toHaveBeenCalledWith(
        expect.objectContaining({ payee: "Hyperoptic", amountMinor: 3500, currency: "GBP", category: "utilities" }),
        "t",
      ),
    );
  });

  it("submits a manual expense; an over-threshold amount is flagged as routing to the Principal", async () => {
    renderFinance();
    fireEvent.click(screen.getByRole("button", { name: "Expenses" }));
    fireEvent.click(await screen.findByRole("button", { name: "Add expense" }));
    const modal = await screen.findByTestId("add-expense");
    fireEvent.change(within(modal).getByLabelText("Payee"), { target: { value: "Bonhams" } });
    fireEvent.change(within(modal).getByLabelText("Amount"), { target: { value: "1800.00" } });
    expect(within(modal).getByTestId("approval-hint")).toHaveTextContent(/Principal/);
    fireEvent.click(within(modal).getByRole("button", { name: "Submit expense" }));
    await waitFor(() =>
      expect(submitExpense).toHaveBeenCalledWith(expect.objectContaining({ payee: "Bonhams", amountMinor: 180000, currency: "GBP" }), "t"),
    );
  });

  it("adds a payment method and schedules a payment (never moves money)", async () => {
    renderFinance();
    fireEvent.click(screen.getByRole("button", { name: "Pay queue" }));
    fireEvent.click(await screen.findByRole("button", { name: "Add method" }));
    const m = await screen.findByTestId("add-method");
    fireEvent.change(within(m).getByLabelText("Method name"), { target: { value: "Amex Platinum" } });
    fireEvent.click(within(m).getByRole("button", { name: "Add method" }));
    await waitFor(() => expect(createMethod).toHaveBeenCalledWith(expect.objectContaining({ displayName: "Amex Platinum" }), "t"));
    fireEvent.click(screen.getByRole("button", { name: "Schedule payment" }));
    const s = await screen.findByTestId("schedule-payment");
    fireEvent.change(within(s).getByLabelText("Amount"), { target: { value: "220.00" } });
    fireEvent.click(within(s).getByRole("button", { name: "Schedule" }));
    await waitFor(() => expect(schedulePayment).toHaveBeenCalledWith(expect.objectContaining({ amountMinor: 22000, mode: "manual" }), "t"));
  });

  it("shows budget-vs-actual and adds a budget", async () => {
    renderFinance();
    fireEvent.click(screen.getByRole("button", { name: "Budgets" }));
    expect(await screen.findByTestId("budget-row")).toBeInTheDocument();
    expect(screen.getByText(/£650 of £2,000/)).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Add budget" }));
    const modal = await screen.findByTestId("add-budget");
    fireEvent.change(within(modal).getByLabelText("Amount"), { target: { value: "9000" } });
    fireEvent.click(within(modal).getByRole("button", { name: "Add budget" }));
    await waitFor(() => expect(createBudget).toHaveBeenCalledWith(expect.objectContaining({ amountMinor: 900000, period: "monthly" }), "t"));
  });

  it("shows the recurring schedule by default", async () => {
    renderFinance();
    expect(await screen.findByText("Recurring schedule · 2")).toBeInTheDocument();
    expect(await screen.findAllByTestId("bill-row")).toHaveLength(2);
  });

  it("shows pending approvals under the Expenses tab", async () => {
    renderFinance();
    await screen.findByText("Recurring schedule · 2");
    fireEvent.click(screen.getByRole("button", { name: "Expenses" }));
    expect(await screen.findAllByTestId("pending-row")).toHaveLength(2);
  });

  it("approving removes an item from the pending queue", async () => {
    renderFinance();
    await screen.findByText("Recurring schedule · 2");
    fireEvent.click(screen.getByRole("button", { name: "Expenses" }));
    await screen.findAllByTestId("pending-row");
    fireEvent.click(screen.getAllByRole("button", { name: /Approve/ })[0]);
    await waitFor(() => expect(screen.getAllByTestId("pending-row")).toHaveLength(1));
  });

  it("the Transactions tab lists transactions, connects/disconnects GoCardless AIS, and syncs feed (#13)", async () => {
    renderFinance();
    await screen.findByText("Recurring schedule · 2");
    fireEvent.click(screen.getByRole("button", { name: "Transactions" }));
    expect(await screen.findByTestId("txn-row")).toBeInTheDocument();
    expect(screen.getByText("Waitrose")).toBeInTheDocument();
    expect(screen.getByText("unmatched")).toBeInTheDocument();

    // Connect GoCardless AIS
    fireEvent.click(await screen.findByTestId("connect-bank-btn"));
    const connModal = await screen.findByTestId("connect-bank-modal");
    fireEvent.click(within(connModal).getByRole("button", { name: "Authorize AIS" }));
    await waitFor(() =>
      expect(connectBankAccount).toHaveBeenCalledWith("t", "acc1", expect.objectContaining({ institutionId: "COUTTS_COUTGB22" })),
    );

    // Disconnect AIS
    fireEvent.click(await screen.findByTestId("disconnect-bank-btn"));
    await waitFor(() => expect(disconnectBankAccount).toHaveBeenCalledWith("t", "acc1"));

    // Sync feed
    const { syncAccount } = await import("../services/bank");
    fireEvent.click(screen.getByTestId("sync-feed"));
    await waitFor(() => expect(syncAccount).toHaveBeenCalledWith("t", "acc1"));
  });

  it("#13 — BankCsvImportModal previews mapped CSV rows, flags duplicates/errors, allows inline fix, and commits", async () => {
    renderFinance();
    await screen.findByText("Recurring schedule · 2");
    fireEvent.click(screen.getByRole("button", { name: "Transactions" }));
    fireEvent.click(await screen.findByTestId("open-csv-import"));

    const modal = await screen.findByTestId("csv-import-modal");
    fireEvent.change(within(modal).getByLabelText("Raw CSV"), {
      target: { value: "Date,Description,Amount\n2026-11-20,Waitrose,-42.00\n2026-11-21,Harrods,-185.00\nbad-date,Broken,-12.50" },
    });
    fireEvent.click(within(modal).getByTestId("csv-preview-btn"));

    await screen.findByTestId("csv-preview-results");
    expect(previewBankCsv).toHaveBeenCalled();
    expect(within(modal).getByText("existing duplicate")).toBeInTheDocument();
    expect(within(modal).getByText(/Invalid date/)).toBeInTheDocument();

    // Correct invalid row #3 inline so both Harrods and row #3 commit
    fireEvent.change(within(modal).getByLabelText("Row 3 date"), { target: { value: "2026-11-22" } });
    fireEvent.click(within(modal).getByTestId("csv-commit-btn"));

    await waitFor(() =>
      expect(commitBankCsv).toHaveBeenCalledWith(
        "t",
        "acc1",
        expect.arrayContaining([
          expect.objectContaining({ postedOn: "2026-11-21", signedAmountMinor: -18500 }),
          expect.objectContaining({ postedOn: "2026-11-22", signedAmountMinor: -1250 }),
        ]),
      ),
    );
  });

  it("the Reconcile tab shows auto-suggested matches with a score (F14)", async () => {
    renderFinance();
    await screen.findByText("Recurring schedule · 2");
    fireEvent.click(screen.getByRole("button", { name: "Reconcile" }));
    expect(await screen.findAllByTestId("recon-row")).toHaveLength(2);
    expect(screen.getByText("100% match")).toBeInTheDocument();
    expect(screen.getByText(/amount matches exactly/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /Confirm match/ })).toBeInTheDocument();
    expect(screen.getByText(/review and link a receipt manually/)).toBeInTheDocument();
  });

  it("#14 — Receipts tab + ReceiptReviewDrawer surfaces low-confidence badges, parse-run history, edits, re-parse, and posts to Expense", async () => {
    renderFinance();
    await screen.findByText("Recurring schedule · 2");
    fireEvent.click(screen.getByRole("button", { name: "Receipts" }));
    expect(await screen.findAllByTestId("line-row")).toHaveLength(2);
    expect(screen.getByText("Nespresso pods Arpeggio")).toBeInTheDocument();
    expect(screen.getByText("nespresso")).toBeInTheDocument();
    expect(screen.getByText("1 low-confidence")).toBeInTheDocument();

    // Open review drawer
    fireEvent.click(screen.getByTestId("review-receipt-btn"));
    const drawer = await screen.findByTestId("receipt-review-drawer");
    expect(within(drawer).getByText("write-once original")).toBeInTheDocument();
    expect(within(drawer).getByText("low confidence")).toBeInTheDocument();
    expect(within(drawer).getAllByTestId("parse-run-row")).toHaveLength(2);
    expect(within(drawer).getByText("superseded")).toBeInTheDocument();

    // Re-parse OCR
    fireEvent.click(within(drawer).getByTestId("reparse-receipt-btn"));
    await waitFor(() => expect(reparseReceipt).toHaveBeenCalledWith("t", "rc1"));

    // Edit merchant & total and accept/post to Expense
    fireEvent.change(within(drawer).getByLabelText("Receipt merchant"), { target: { value: "Waitrose Canary Wharf" } });
    fireEvent.change(within(drawer).getByLabelText("Receipt total"), { target: { value: "58.20" } });
    fireEvent.click(within(drawer).getByTestId("post-expense-btn"));

    await waitFor(() => {
      expect(updateReceipt).toHaveBeenCalledWith(
        "t",
        "rc1",
        expect.objectContaining({ merchant: "Waitrose Canary Wharf", totalMinor: 5820 }),
      );
      expect(postReceiptExpense).toHaveBeenCalledWith("t", "rc1", expect.any(Object));
    });
    expect(await within(drawer).findByTestId("posted-expense-badge")).toBeInTheDocument();
  });

  it("#16 — FX rates tab displays freshness/staleness pills, triggers 90d ECB backfill, and submits Principal override", async () => {
    renderFinance();
    await screen.findByText("Recurring schedule · 2");
    fireEvent.click(screen.getByRole("button", { name: "FX rates" }));

    const table = await screen.findByTestId("fx-rates-table");
    expect(within(table).getByText("fresh")).toBeInTheDocument();
    expect(within(table).getByText("stale")).toBeInTheDocument();

    fireEvent.click(screen.getByTestId("fx-backfill-btn"));
    await waitFor(() => expect(refreshFxRates).toHaveBeenCalledWith("t", 90));

    fireEvent.click(screen.getByTestId("fx-override-open-btn"));
    const modal = await screen.findByTestId("fx-override-modal");
    fireEvent.change(within(modal).getByLabelText("Override rate"), { target: { value: "0.8150" } });
    fireEvent.change(within(modal).getByLabelText("Override reason"), { target: { value: "Forward contract lock" } });
    fireEvent.click(within(modal).getByRole("button", { name: "Save override" }));

    await waitFor(() =>
      expect(setFxOverride).toHaveBeenCalledWith(
        expect.objectContaining({ baseCurrency: "USD", quoteCurrency: "GBP", rate: 0.815, reason: "Forward contract lock" }),
        "t",
      ),
    );
  });

  it("the Tax tab shows the income estimate and deductible report (F38)", async () => {
    renderFinance();
    await screen.findByText("Recurring schedule · 2");
    fireEvent.click(screen.getByRole("button", { name: "Tax" }));
    expect(await screen.findByTestId("estimate")).toBeInTheDocument();
    expect(screen.getByText("35%")).toBeInTheDocument();
    expect(screen.getByTestId("deductible")).toBeInTheDocument();
    expect(screen.getByText("estimate only")).toBeInTheDocument();
  });
});
