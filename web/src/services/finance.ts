import { z } from "zod";
import { api } from "./http";

/** F15 — recurring bills. */
export const BillSchema = z.object({
  id: z.string(),
  payee: z.string(),
  amountMinor: z.number(),
  currency: z.string(),
  varianceFlag: z.boolean(),
  propertyId: z.string().nullable(),
  category: z.string().nullable(),
});
export type Bill = z.infer<typeof BillSchema>;
export type CreateBillReq = { payee: string; propertyId: string | null; category: string | null; amountMinor: number; currency: string; frequency: string | null };

/** F16 — pay-queue items. */
export const PaymentSchema = z.object({
  id: z.string(),
  amountMinor: z.number(),
  currency: z.string(),
  mode: z.string(),
  state: z.string(),
});
export type Payment = z.infer<typeof PaymentSchema>;
const PaymentViewSchema = z.object({ id: z.string(), mode: z.string(), state: z.string() });

/** F16 — payment methods (display only; never holds card/bank credentials — vault is a reference). */
export const MethodSchema = z.object({ id: z.string(), displayName: z.string(), last4: z.string().nullable() });
export type Method = z.infer<typeof MethodSchema>;
export type CreateMethodReq = { type: string; displayName: string; last4: string | null; currency: string | null; vaultRef: string | null };
export type ScheduleReq = { billId: string | null; methodId: string | null; amountMinor: number; currency: string; mode: string };

export const listMethods = (token: string | null) => api("/api/payment-methods", z.array(MethodSchema), { token });
export const createMethod = (req: CreateMethodReq, token: string | null) => api("/api/payment-methods", MethodSchema, { method: "POST", body: req, token });
/** Schedule a payment into the Pay queue (Manager+) — Kanzen records the intent; it never moves money. */
export const schedulePayment = (req: ScheduleReq, token: string | null) => api("/api/payments", PaymentViewSchema, { method: "POST", body: req, token });

/** F17 — expenses. */
export const ExpenseSchema = z.object({
  id: z.string(),
  payee: z.string().nullable(),
  amountMinor: z.number(),
  currency: z.string(),
  status: z.string(),
  deductible: z.boolean(),
  vatReclaimable: z.boolean(),
});
export type Expense = z.infer<typeof ExpenseSchema>;

export type SubmitExpenseReq = {
  payee: string | null;
  description: string | null;
  amountMinor: number;
  currency: string;
  propertyId: string | null;
  deductible: boolean;
  vatReclaimable: boolean;
};
/** F17 — submit a manual expense (Manager+). Over the per-jurisdiction threshold → status `pending_approval`. */
export const submitExpense = (req: SubmitExpenseReq, token: string | null) =>
  api("/api/expenses", ExpenseSchema, { method: "POST", body: { ...req, categoryId: null, taxCategory: null }, token });

// Per-jurisdiction approval thresholds (minor units; mirrors backend ExpenseService) — for the UI hint only.
export const EXPENSE_THRESHOLDS: Record<string, number> = { GBP: 150000, SGD: 250000 };

/** F17 — a budget with its computed actual (approved expenses in the period). */
export const BudgetSchema = z.object({
  id: z.string(),
  propertyId: z.string().nullable(),
  propertyName: z.string().nullable(),
  categoryId: z.string().nullable(),
  categoryName: z.string().nullable(),
  period: z.string(),
  amountMinor: z.number(),
  actualMinor: z.number(),
  currency: z.string(),
});
export type Budget = z.infer<typeof BudgetSchema>;
export type CreateBudgetReq = { propertyId: string | null; categoryId: string | null; period: string; amountMinor: number; currency: string };

export const listBudgets = (token: string | null) => api("/api/budgets", z.array(BudgetSchema), { token });
export const createBudget = (req: CreateBudgetReq, token: string | null) => api("/api/budgets", BudgetSchema, { method: "POST", body: req, token });
export const deleteBudget = (id: string, token: string | null) => api(`/api/budgets/${id}`, z.object({ deleted: z.string() }), { method: "DELETE", token });

export const listBills = (token: string | null) => api("/api/bills", z.array(BillSchema), { token });
export const createBill = (req: CreateBillReq, token: string | null) => api("/api/bills", BillSchema, { method: "POST", body: req, token });
export const listPayments = (token: string | null) => api("/api/payments", z.array(PaymentSchema), { token });
export const markPaid = (id: string, token: string | null) => api(`/api/payments/${id}/mark-paid`, PaymentViewSchema, { method: "POST", token });

export const listExpenses = (token: string | null, status?: string | null) => {
  const qs = status ? `?status=${encodeURIComponent(status)}` : "";
  return api(`/api/expenses${qs}`, z.array(ExpenseSchema), { token });
};
export const approveExpense = (id: string, token: string | null) => api(`/api/expenses/${id}/approve`, ExpenseSchema, { method: "POST", token });
export const rejectExpense = (id: string, token: string | null) => api(`/api/expenses/${id}/reject`, ExpenseSchema, { method: "POST", token });

/** F38 — UK income-tax estimate (estimate only; Kanzen never files). */
export const IncomeEstimateSchema = z.object({
  grossMinor: z.number(),
  estimatedTaxMinor: z.number(),
  takeHomeMinor: z.number(),
  effectiveRatePct: z.number(),
});
export type IncomeEstimate = z.infer<typeof IncomeEstimateSchema>;

/** F38 — deductible + VAT-reclaimable totals across approved expenses. */
export const DeductibleReportSchema = z.object({
  deductibleTotalMinor: z.number(),
  vatReclaimableTotalMinor: z.number(),
  deductibleCount: z.number(),
});
export type DeductibleReport = z.infer<typeof DeductibleReportSchema>;

export const getIncomeEstimate = (token: string | null, incomeMinor: number) =>
  api(`/api/tax/income-estimate?income=${incomeMinor}`, IncomeEstimateSchema, { token });
export const getDeductibleReport = (token: string | null) =>
  api("/api/tax/deductible-report", DeductibleReportSchema, { token });

/** #13 — GoCardless AIS bank connection status & lifecycle (strictly read-only AIS; never moves money). */
export const BankConnectionSchema = z.object({
  accountId: z.string(),
  connected: z.boolean(),
  provider: z.string().nullable(),
  institutionId: z.string().nullable(),
  institutionName: z.string().nullable(),
  requisitionId: z.string().nullable(),
  consentUrl: z.string().nullable(),
  consentExpiresAt: z.string().nullable(),
  lastSyncedAt: z.string().nullable(),
  cursorDate: z.string().nullable(),
  status: z.string(),
  lastError: z.string().nullable(),
});
export type BankConnection = z.infer<typeof BankConnectionSchema>;

export const getBankConnection = (token: string | null, accountId: string) =>
  api(`/api/bank/accounts/${accountId}/connection`, BankConnectionSchema, { token });

export const connectBankAccount = (
  token: string | null,
  accountId: string,
  req: { institutionId: string; redirectUrl?: string | null },
) =>
  api(`/api/bank/accounts/${accountId}/connect`, BankConnectionSchema, {
    method: "POST",
    body: { institutionId: req.institutionId, redirectUrl: req.redirectUrl ?? null },
    token,
  });

export const disconnectBankAccount = (token: string | null, accountId: string) =>
  api(`/api/bank/accounts/${accountId}/disconnect`, BankConnectionSchema, { method: "POST", token });

/** #13 — CSV column mapping, validation preview, and idempotent commit. */
export type CsvColumnMapping = {
  dateCol: string;
  descriptionCol: string;
  amountCol?: string | null;
  debitCol?: string | null;
  creditCol?: string | null;
  currencyCol?: string | null;
  merchantCol?: string | null;
  providerTxIdCol?: string | null;
  dateFormat?: string | null;
  defaultCurrency?: string | null;
  amountInMinorUnits?: boolean | null;
  hasHeader?: boolean | null;
};

export const CsvPreviewRowSchema = z.object({
  rowNumber: z.number(),
  postedOn: z.string().nullable(),
  description: z.string().nullable(),
  merchant: z.string().nullable(),
  signedAmountMinor: z.number().nullable(),
  amountMinor: z.number().nullable(),
  direction: z.string().nullable(),
  currency: z.string().nullable(),
  providerTxId: z.string().nullable(),
  dedupFingerprint: z.string().nullable(),
  duplicateInFile: z.boolean(),
  duplicateInDb: z.boolean(),
  errors: z.array(z.string()),
  status: z.string(),
});
export type CsvPreviewRow = z.infer<typeof CsvPreviewRowSchema>;

export const CsvPreviewResultSchema = z.object({
  rows: z.array(CsvPreviewRowSchema),
  validCount: z.number(),
  duplicateCount: z.number(),
  errorCount: z.number(),
});
export type CsvPreviewResult = z.infer<typeof CsvPreviewResultSchema>;

export type CsvCommitRow = {
  postedOn: string;
  description: string;
  merchant?: string | null;
  signedAmountMinor?: number | null;
  amountMinor?: number | null;
  direction?: string | null;
  currency: string;
  providerTxId?: string | null;
};

export const previewBankCsv = (
  token: string | null,
  accountId: string,
  csv: string,
  mapping: CsvColumnMapping,
) =>
  api(`/api/bank/accounts/${accountId}/csv/preview`, CsvPreviewResultSchema, {
    method: "POST",
    body: { csv, mapping },
    token,
  });

export const commitBankCsv = (
  token: string | null,
  accountId: string,
  rows: CsvCommitRow[],
) =>
  api(`/api/bank/accounts/${accountId}/csv/commit`, z.object({ parsed: z.number(), inserted: z.number() }), {
    method: "POST",
    body: { rows },
    token,
  });
