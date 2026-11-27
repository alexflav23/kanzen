import { z } from "zod";
import { api } from "./http";

/** F15 / #31 — recurring bills with schedule, lead days, auto-pay & lifecycle status. */
export const BillSchema = z.object({
  id: z.string(),
  payee: z.string(),
  amountMinor: z.number(),
  currency: z.string(),
  varianceFlag: z.boolean(),
  propertyId: z.string().nullable(),
  category: z.string().nullable(),
  frequency: z.string().nullable().optional(),
  nextDueOn: z.string().nullable().optional(),
  reminderLeadDays: z.number().optional(),
  autoPay: z.boolean().optional(),
  status: z.string().optional(),
});
export type Bill = z.infer<typeof BillSchema>;

export type CreateBillReq = {
  payee: string;
  propertyId: string | null;
  category: string | null;
  amountMinor: number;
  currency: string;
  frequency: string | null;
  nextDueOn?: string | null;
  reminderLeadDays?: number | null;
  autoPay?: boolean | null;
};

export type BillApplyScope = "future_only" | "include_pending";

export type UpdateBillReq = {
  payee?: string;
  expectedAmountMinor?: number;
  currency?: string;
  cadence?: string | null;
  nextDueOn?: string | null;
  clearNextDueOn?: boolean;
  reminderLeadDays?: number;
  propertyId?: string | null;
  clearPropertyId?: boolean;
  category?: string | null;
  autoPay?: boolean;
  status?: "active" | "paused" | "cancelled";
  applyScope: BillApplyScope;
};

export const UpdateBillRespSchema = z.object({
  bill: BillSchema,
  applyScope: z.string(),
  affectedPendingPayments: z.number(),
  baselineRecalibrated: z.boolean(),
});
export type UpdateBillResp = z.infer<typeof UpdateBillRespSchema>;

/** #31 — Active synced Calendar reminders for bills & vehicle/asset typed due fields. */
export const ReminderEventSchema = z.object({
  id: z.string(),
  reminderKey: z.string(),
  title: z.string(),
  startOn: z.string(),
  timezone: z.string(),
  category: z.string(),
  source: z.string(),
  linkedEntityType: z.string(),
  linkedEntityId: z.string(),
  propertyId: z.string().nullable(),
  isOverdueInPropertyTz: z.boolean(),
});
export type ReminderEvent = z.infer<typeof ReminderEventSchema>;

export const ReminderSyncSummarySchema = z.object({
  billRemindersActive: z.number(),
  billRemindersRemoved: z.number(),
  assetRemindersActive: z.number(),
  assetRemindersRemoved: z.number(),
  deduplicatedMaintenanceCount: z.number(),
  deduplicatedManualEventCount: z.number(),
});
export type ReminderSyncSummary = z.infer<typeof ReminderSyncSummarySchema>;

/** F16 — pay-queue items. */
export const PaymentSchema = z.object({
  id: z.string(),
  amountMinor: z.number(),
  currency: z.string(),
  mode: z.string(),
  state: z.string(),
  billId: z.string().nullable().optional(),
  dueDate: z.string().nullable().optional(),
});
export type Payment = z.infer<typeof PaymentSchema>;
const PaymentViewSchema = z.object({ id: z.string(), mode: z.string(), state: z.string() });

/** F16 — payment methods (display only; never holds card/bank credentials — vault is a reference). */
export const MethodSchema = z.object({ id: z.string(), displayName: z.string(), last4: z.string().nullable() });
export type Method = z.infer<typeof MethodSchema>;
export type CreateMethodReq = { type: string; displayName: string; last4: string | null; currency: string | null; vaultRef: string | null };
export type ScheduleReq = { billId: string | null; methodId: string | null; amountMinor: number; currency: string; mode: string; dueDate?: string | null };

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

export const listBills = (token: string | null, includeCancelled = false) => {
  const qs = includeCancelled ? "?includeCancelled=true" : "";
  return api(`/api/bills${qs}`, z.array(BillSchema), { token });
};
export const createBill = (req: CreateBillReq, token: string | null) => api("/api/bills", BillSchema, { method: "POST", body: req, token });
export const updateBill = (id: string, req: UpdateBillReq, token: string | null) =>
  api(`/api/bills/${id}`, UpdateBillRespSchema, { method: "PATCH", body: req, token });
export const skipBillCycle = (id: string, applyScope: BillApplyScope, token: string | null) =>
  api(`/api/bills/${id}/skip-cycle`, UpdateBillRespSchema, { method: "POST", body: { applyScope }, token });

export const listFinanceReminders = (token: string | null) =>
  api("/api/finance/reminders", z.array(ReminderEventSchema), { token });
export const syncFinanceReminders = (token: string | null, dueWindowDays = 7) =>
  api("/api/finance/reminders/sync", ReminderSyncSummarySchema, { method: "POST", body: { dueWindowDays }, token });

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

/** #19 — Reconciliation splits, refunds/reversals, cross-account internal transfers, partial/many-to-one matches & learning. */
export const CategorySuggestionSchema = z.object({
  categoryId: z.string().nullable(),
  categoryLabel: z.string(),
  confidence: z.number(),
  ruleKind: z.string(),
  matchedPattern: z.string(),
  confirmationCount: z.number(),
  explanation: z.string(),
});
export type CategorySuggestion = z.infer<typeof CategorySuggestionSchema>;

export const BillCandidateSchema = z.object({
  billId: z.string(),
  payee: z.string(),
  amountMinor: z.number(),
  currency: z.string(),
  nextDue: z.string().nullable(),
  score: z.number(),
  explanation: z.string(),
});
export type BillCandidate = z.infer<typeof BillCandidateSchema>;

export const TransferCandidateSchema = z.object({
  counterpartyTxId: z.string(),
  counterpartyAccountId: z.string(),
  counterpartyAccountName: z.string(),
  bookedOn: z.string().nullable(),
  amountMinor: z.number(),
  currency: z.string(),
  direction: z.string(),
  impliedFxRate: z.number().nullable(),
  score: z.number(),
  explanation: z.string(),
});
export type TransferCandidate = z.infer<typeof TransferCandidateSchema>;

export const RefundCandidateSchema = z.object({
  targetType: z.string(),
  targetId: z.string(),
  label: z.string(),
  originalAmountMinor: z.number(),
  currency: z.string(),
  incurredOn: z.string().nullable(),
  score: z.number(),
  explanation: z.string(),
});
export type RefundCandidate = z.infer<typeof RefundCandidateSchema>;

export const RichMatchableTxSchema = z.object({
  id: z.string(),
  bookedOn: z.string().nullable(),
  amountMinor: z.number(),
  currency: z.string(),
  description: z.string().nullable(),
  merchant: z.string().nullable(),
  direction: z.string().optional(),
  reconciliationState: z.string().optional(),
  classification: z.string().optional(),
  allocatedMinor: z.number().optional(),
  remainingMinor: z.number().optional(),
  categoryLabel: z.string().nullable().optional(),
});
export type RichMatchableTx = z.infer<typeof RichMatchableTxSchema>;

export const ReceiptCandidateSchema = z.object({
  receiptId: z.string(),
  merchant: z.string().nullable(),
  totalMinor: z.number(),
  currency: z.string(),
  score: z.number(),
  reasons: z.array(z.string()),
});

export const RichSuggestionSchema = z.object({
  txn: RichMatchableTxSchema,
  candidates: z.array(ReceiptCandidateSchema),
  categorySuggestion: CategorySuggestionSchema.nullable().optional(),
  billCandidates: z.array(BillCandidateSchema).optional(),
  transferCandidates: z.array(TransferCandidateSchema).optional(),
  refundCandidates: z.array(RefundCandidateSchema).optional(),
});
export type RichSuggestion = z.infer<typeof RichSuggestionSchema>;

export const TransactionSplitSchema = z.object({
  id: z.string(),
  tenantId: z.string(),
  bankTransactionId: z.string(),
  lineNumber: z.number(),
  amountMinor: z.number(),
  currency: z.string(),
  categoryId: z.string().nullable(),
  categoryLabel: z.string().nullable(),
  propertyId: z.string().nullable(),
  description: z.string().nullable(),
  expenseId: z.string().nullable(),
  billPaymentId: z.string().nullable(),
  createdAt: z.string(),
});
export type TransactionSplit = z.infer<typeof TransactionSplitSchema>;

export const TransactionLinkSchema = z.object({
  id: z.string(),
  tenantId: z.string(),
  linkKind: z.string(),
  primaryTxId: z.string(),
  counterpartyTxId: z.string().nullable(),
  expenseId: z.string().nullable(),
  amountMinor: z.number(),
  currency: z.string(),
  counterpartyMinor: z.number().nullable(),
  counterpartyCurrency: z.string().nullable(),
  impliedFxRate: z.number().nullable(),
  observedFxRate: z.number().nullable(),
  fxProvider: z.string().nullable(),
  notes: z.string().nullable(),
  createdBy: z.string().nullable(),
  createdAt: z.string(),
});
export type TransactionLink = z.infer<typeof TransactionLinkSchema>;

export const CategoryRuleSchema = z.object({
  id: z.string(),
  tenantId: z.string(),
  patternKind: z.string(),
  normalizedPattern: z.string(),
  displayPattern: z.string(),
  categoryId: z.string().nullable(),
  categoryLabel: z.string(),
  confirmationCount: z.number(),
  correctionCount: z.number(),
  lastTxId: z.string().nullable(),
  updatedBy: z.string().nullable(),
  updatedAt: z.string(),
});
export type CategoryRule = z.infer<typeof CategoryRuleSchema>;

export const CashflowRollupSchema = z.object({
  currency: z.string(),
  grossInflowMinor: z.number(),
  grossOutflowMinor: z.number(),
  internalTransferInMinor: z.number(),
  internalTransferOutMinor: z.number(),
  refundOffsetMinor: z.number(),
  netIncomeMinor: z.number(),
  netSpendMinor: z.number(),
});
export type CashflowRollup = z.infer<typeof CashflowRollupSchema>;

export const RichTxViewSchema = z.object({
  id: z.string(),
  accountId: z.string(),
  providerTxId: z.string().nullable(),
  bookedOn: z.string().nullable(),
  amountMinor: z.number(),
  currency: z.string(),
  direction: z.string(),
  description: z.string().nullable(),
  merchant: z.string().nullable(),
  reconciliationState: z.string(),
  classification: z.string(),
  categoryId: z.string().nullable(),
  categoryLabel: z.string().nullable(),
  allocatedMinor: z.number(),
  remainingMinor: z.number(),
});
export type RichTxView = z.infer<typeof RichTxViewSchema>;

export const AccountReconciliationOverviewSchema = z.object({
  accountId: z.string(),
  transactions: z.array(RichTxViewSchema),
  splits: z.array(TransactionSplitSchema),
  links: z.array(TransactionLinkSchema),
  rules: z.array(CategoryRuleSchema),
  rollup: z.array(CashflowRollupSchema),
});
export type AccountReconciliationOverview = z.infer<typeof AccountReconciliationOverviewSchema>;

export type SplitLineInput = {
  amountMinor: number;
  categoryId?: string | null;
  categoryLabel?: string | null;
  propertyId?: string | null;
  description?: string | null;
  expenseId?: string | null;
  billPaymentId?: string | null;
};

export const SplitRespSchema = z.object({
  txId: z.string(),
  reconciliationState: z.string(),
  classification: z.string(),
  splits: z.array(TransactionSplitSchema),
});

export const RecombineRespSchema = z.object({
  txId: z.string(),
  reconciliationState: z.string(),
  classification: z.string(),
  allocatedMinor: z.number(),
  remainingMinor: z.number(),
});

export const MultiMatchResultSchema = z.object({
  matchId: z.string(),
  matchKind: z.string(),
  txnState: z.string(),
  txnAllocatedMinor: z.number(),
  txnRemainingMinor: z.number(),
  targets: z.array(
    z.object({
      targetType: z.string(),
      targetId: z.string(),
      totalMinor: z.number(),
      reconciledMinor: z.number(),
      remainingMinor: z.number(),
      reconciliationState: z.string(),
    }),
  ),
});

export const CategorizeRespSchema = z.object({
  txnId: z.string(),
  rule: CategoryRuleSchema,
  wasCorrection: z.boolean(),
  previousCategory: z.string().nullable(),
  explanation: z.string(),
});

export const getRichSuggestions = (token: string | null, accountId: string) =>
  api(`/api/reconciliation/suggestions?account=${accountId}`, z.array(RichSuggestionSchema), { token });

export const getReconciliationOverview = (token: string | null, accountId: string) =>
  api(`/api/reconciliation/accounts/${accountId}/overview`, AccountReconciliationOverviewSchema, { token });

export const splitTransaction = (token: string | null, txId: string, lines: SplitLineInput[]) =>
  api(`/api/reconciliation/transactions/${txId}/splits`, SplitRespSchema, {
    method: "POST",
    body: { lines },
    token,
  });

export const recombineTransaction = (token: string | null, txId: string) =>
  api(`/api/reconciliation/transactions/${txId}/splits`, RecombineRespSchema, {
    method: "DELETE",
    token,
  });

export const createRefundLink = (
  token: string | null,
  req: {
    refundTxId: string;
    counterpartyTxId?: string | null;
    expenseId?: string | null;
    amountMinor?: number | null;
    notes?: string | null;
  },
) =>
  api("/api/reconciliation/refund-link", TransactionLinkSchema, {
    method: "POST",
    body: req,
    token,
  });

export const createTransferLink = (
  token: string | null,
  req: { outflowTxId: string; inflowTxId: string; notes?: string | null },
) =>
  api("/api/reconciliation/transfer-link", TransactionLinkSchema, {
    method: "POST",
    body: req,
    token,
  });

export const allocateReconciliationMatch = (
  token: string | null,
  req: {
    txnId: string;
    targets: { targetType: string; targetId: string; allocatedMinor: number }[];
    notes?: string | null;
  },
) =>
  api("/api/reconciliation/allocate", MultiMatchResultSchema, {
    method: "POST",
    body: req,
    token,
  });

export const categorizeTransaction = (
  token: string | null,
  req: {
    txnId: string;
    categoryLabel: string;
    categoryId?: string | null;
    patternKind?: string | null;
  },
) =>
  api("/api/reconciliation/categorize", CategorizeRespSchema, {
    method: "POST",
    body: req,
    token,
  });
