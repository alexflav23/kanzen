import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Card, CardHeader, CardTitle } from "../../components/Card";
import { Pill } from "../../components/Pill";
import { Check, Plus, Refresh, Trash } from "../../components/icons";
import { EmptyState, ErrorState, Loading } from "../../components/states";
import { fmtMoney } from "../../data/money";
import {
  allocateReconciliationMatch,
  categorizeTransaction,
  createRefundLink,
  createTransferLink,
  recombineTransaction,
  splitTransaction,
  type AccountReconciliationOverview,
  type Bill,
  type Expense,
  type RichMatchableTx,
  type RichSuggestion,
} from "../../services/finance";

const CATEGORIES = [
  "Groceries",
  "Utilities",
  "Dining",
  "Travel",
  "Maintenance",
  "Insurance",
  "Shopping",
  "Professional Services",
  "Other",
];

const styles = stylex.create({
  rollupBar: {
    display: "flex",
    alignItems: "center",
    gap: "16px",
    padding: "12px 18px",
    borderBottom: `1px solid ${colors.line}`,
    backgroundColor: colors.bgSunken,
    flexWrap: "wrap",
    fontSize: "12.5px",
    color: colors.ink2,
  },
  reconItem: {
    padding: "14px 18px",
    borderBottom: `1px solid ${colors.line}`,
  },
  reconTop: {
    display: "flex",
    alignItems: "center",
    gap: "10px",
    flexWrap: "wrap",
  },
  grow: { flex: 1 },
  bold: { fontWeight: 500, color: colors.ink },
  amount: { fontWeight: 600, fontVariantNumeric: "tabular-nums", color: colors.ink },
  note: { padding: "10px 0 2px", fontSize: "13px", color: colors.ink3 },
  metaText: { fontSize: "12px", color: colors.ink3 },
  suggest: {
    display: "flex",
    alignItems: "center",
    gap: "10px",
    marginTop: "10px",
    padding: "8px 12px",
    borderRadius: radius.sm,
    backgroundColor: colors.accentSoft,
    flexWrap: "wrap",
  },
  catChipBox: {
    display: "flex",
    alignItems: "center",
    gap: "10px",
    marginTop: "8px",
    padding: "8px 12px",
    borderRadius: radius.sm,
    backgroundColor: colors.bgSunken,
    border: `1px solid ${colors.line}`,
    flexWrap: "wrap",
  },
  reasons: { fontSize: "11.5px", color: colors.ink3 },
  actionBar: {
    display: "flex",
    alignItems: "center",
    gap: "8px",
    marginTop: "10px",
    flexWrap: "wrap",
  },
  btn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "5px",
    padding: "5px 10px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    cursor: "pointer",
    fontSize: "12.5px",
    color: colors.ink,
  },
  approve: {
    backgroundColor: colors.accent,
    color: colors.accentInk,
    borderColor: colors.accent,
  },
  inlineSelect: {
    padding: "5px 8px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink,
    fontSize: "12.5px",
  },
  overlay: {
    position: "fixed",
    inset: 0,
    backgroundColor: colors.scrim,
    display: "grid",
    placeItems: "center",
    zIndex: 55,
    padding: "16px",
  },
  modal: {
    width: "520px",
    maxWidth: "100%",
    maxHeight: "90vh",
    overflowY: "auto",
    backgroundColor: colors.bgElev,
    borderRadius: radius.lg,
    border: `1px solid ${colors.line}`,
    boxShadow: colors.shadowPop,
    padding: "24px",
  },
  modalTitle: {
    fontSize: "18px",
    fontWeight: 600,
    marginBottom: "14px",
    color: colors.ink,
  },
  field: { display: "block", marginBottom: "12px" },
  flabel: { display: "block", fontSize: "12px", color: colors.ink3, marginBottom: "5px" },
  control: {
    width: "100%",
    padding: "8px 10px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "13px",
    boxSizing: "border-box",
  },
  splitRow: {
    display: "grid",
    gridTemplateColumns: "110px 140px 1fr auto",
    gap: "8px",
    alignItems: "center",
    marginBottom: "8px",
  },
  allocRow: {
    display: "grid",
    gridTemplateColumns: "120px 1fr 110px auto",
    gap: "8px",
    alignItems: "center",
    marginBottom: "8px",
  },
  conservationBox: {
    padding: "10px 12px",
    borderRadius: radius.sm,
    backgroundColor: colors.bgSunken,
    fontSize: "12.5px",
    color: colors.ink2,
    marginBottom: "12px",
    fontVariantNumeric: "tabular-nums",
  },
  modalActions: {
    display: "flex",
    justifyContent: "flex-end",
    gap: "10px",
    marginTop: "16px",
  },
  ghost: {
    padding: "8px 14px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink2,
    cursor: "pointer",
    fontSize: "13px",
  },
  primary: {
    padding: "8px 14px",
    borderRadius: radius.sm,
    border: 0,
    backgroundColor: colors.accent,
    color: colors.accentInk,
    cursor: "pointer",
    fontSize: "13px",
    fontWeight: 500,
  },
});

function SplitTransactionModal({
  token,
  txn,
  onClose,
}: {
  token: string | null;
  txn: RichMatchableTx;
  onClose: () => void;
}) {
  const qc = useQueryClient();
  const absTotal = Math.abs(txn.amountMinor);
  const halfA = Math.floor(absTotal / 2);
  const halfB = absTotal - halfA;

  const [lines, setLines] = useState([
    { amount: (halfA / 100).toFixed(2), categoryLabel: "Groceries", description: "Line 1" },
    { amount: (halfB / 100).toFixed(2), categoryLabel: "Utilities", description: "Line 2" },
  ]);

  const parsedLines = lines.map((l) => ({
    amountMinor: Math.round((parseFloat(l.amount) || 0) * 100),
    categoryLabel: l.categoryLabel || null,
    description: l.description.trim() || null,
  }));
  const currentSum = parsedLines.reduce((acc, l) => acc + l.amountMinor, 0);
  const delta = absTotal - currentSum;
  const conserved = lines.length >= 2 && parsedLines.every((l) => l.amountMinor > 0) && delta === 0;

  const mut = useMutation({
    mutationFn: () => splitTransaction(token, txn.id, parsedLines),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["bank"] });
      qc.invalidateQueries({ queryKey: ["reconciliation"] });
      onClose();
    },
  });

  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" onClick={onClose}>
      <form
        {...stylex.props(styles.modal)}
        data-testid="split-tx-modal"
        onClick={(e) => e.stopPropagation()}
        onSubmit={(e) => {
          e.preventDefault();
          if (conserved) mut.mutate();
        }}
      >
        <div {...stylex.props(styles.modalTitle)}>
          Split allocation · {fmtMoney(absTotal, txn.currency)}
        </div>
        {lines.map((line, idx) => (
          <div key={idx} {...stylex.props(styles.splitRow)}>
            <input
              {...stylex.props(styles.control)}
              aria-label={`Split ${idx + 1} amount`}
              inputMode="decimal"
              value={line.amount}
              onChange={(e) =>
                setLines((prev) => prev.map((p, i) => (i === idx ? { ...p, amount: e.target.value } : p)))
              }
            />
            <select
              {...stylex.props(styles.control)}
              aria-label={`Split ${idx + 1} category`}
              value={line.categoryLabel}
              onChange={(e) =>
                setLines((prev) => prev.map((p, i) => (i === idx ? { ...p, categoryLabel: e.target.value } : p)))
              }
            >
              {CATEGORIES.map((c) => (
                <option key={c} value={c}>
                  {c}
                </option>
              ))}
            </select>
            <input
              {...stylex.props(styles.control)}
              aria-label={`Split ${idx + 1} note`}
              placeholder="Memo"
              value={line.description}
              onChange={(e) =>
                setLines((prev) => prev.map((p, i) => (i === idx ? { ...p, description: e.target.value } : p)))
              }
            />
            {lines.length > 2 && (
              <button
                type="button"
                {...stylex.props(styles.btn)}
                aria-label={`Remove split ${idx + 1}`}
                onClick={() => setLines((prev) => prev.filter((_, i) => i !== idx))}
              >
                <Trash size={12} />
              </button>
            )}
          </div>
        ))}
        <button
          type="button"
          {...stylex.props(styles.btn)}
          onClick={() => setLines((prev) => [...prev, { amount: "0.00", categoryLabel: "Other", description: "" }])}
        >
          <Plus size={12} /> Add split line
        </button>

        <div {...stylex.props(styles.conservationBox)} data-testid="split-conservation-status">
          Allocated: {fmtMoney(currentSum, txn.currency)} / {fmtMoney(absTotal, txn.currency)} ·{" "}
          {delta === 0
            ? "Conserved (ready)"
            : `Remaining to allocate: ${fmtMoney(delta, txn.currency)}`}
        </div>

        <div {...stylex.props(styles.modalActions)}>
          <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>
            Cancel
          </button>
          <button
            type="submit"
            {...stylex.props(styles.primary)}
            data-testid="confirm-split-btn"
            disabled={!conserved || mut.isPending}
          >
            {mut.isPending ? "Splitting…" : "Save split"}
          </button>
        </div>
      </form>
    </div>
  );
}

function TransferLinkModal({
  token,
  txn,
  defaultCounterpartyId,
  onClose,
}: {
  token: string | null;
  txn: RichMatchableTx;
  defaultCounterpartyId: string;
  onClose: () => void;
}) {
  const qc = useQueryClient();
  const [counterpartyId, setCounterpartyId] = useState(defaultCounterpartyId);
  const [notes, setNotes] = useState("");
  const isDebit = (txn.direction ?? "debit") === "debit";

  const mut = useMutation({
    mutationFn: () =>
      createTransferLink(token, {
        outflowTxId: isDebit ? txn.id : counterpartyId.trim(),
        inflowTxId: isDebit ? counterpartyId.trim() : txn.id,
        notes: notes.trim() || null,
      }),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["bank"] });
      qc.invalidateQueries({ queryKey: ["reconciliation"] });
      qc.invalidateQueries({ queryKey: ["budgets"] });
      onClose();
    },
  });

  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" onClick={onClose}>
      <form
        {...stylex.props(styles.modal)}
        data-testid="transfer-link-modal"
        onClick={(e) => e.stopPropagation()}
        onSubmit={(e) => {
          e.preventDefault();
          if (counterpartyId.trim()) mut.mutate();
        }}
      >
        <div {...stylex.props(styles.modalTitle)}>Mark internal transfer</div>
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.flabel)}>Counterparty transaction ID (receiving/sending account)</span>
          <input
            {...stylex.props(styles.control)}
            aria-label="Counterparty transaction ID"
            value={counterpartyId}
            onChange={(e) => setCounterpartyId(e.target.value)}
            placeholder="UUID on other account"
          />
        </label>
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.flabel)}>Notes (optional)</span>
          <input
            {...stylex.props(styles.control)}
            aria-label="Transfer notes"
            value={notes}
            onChange={(e) => setNotes(e.target.value)}
            placeholder="e.g. Coutts GBP -> DBS SGD treasury sweep"
          />
        </label>
        <div {...stylex.props(styles.conservationBox)}>
          Both legs are marked <strong>internal_transfer</strong> (capturing implied &amp; observed FX for cross-currency
          pairs) so income/expense rollups and budgets never double-count internal transfers.
        </div>
        <div {...stylex.props(styles.modalActions)}>
          <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>
            Cancel
          </button>
          <button
            type="submit"
            {...stylex.props(styles.primary)}
            data-testid="confirm-transfer-btn"
            disabled={!counterpartyId.trim() || mut.isPending}
          >
            {mut.isPending ? "Linking…" : "Link transfer"}
          </button>
        </div>
      </form>
    </div>
  );
}

function RefundLinkModal({
  token,
  txn,
  expenses,
  defaultExpenseId,
  defaultCounterpartyTxId,
  onClose,
}: {
  token: string | null;
  txn: RichMatchableTx;
  expenses: Expense[];
  defaultExpenseId: string;
  defaultCounterpartyTxId: string;
  onClose: () => void;
}) {
  const qc = useQueryClient();
  const [expenseId, setExpenseId] = useState(defaultExpenseId);
  const [counterpartyTxId, setCounterpartyTxId] = useState(defaultCounterpartyTxId);
  const [notes, setNotes] = useState("");

  const mut = useMutation({
    mutationFn: () =>
      createRefundLink(token, {
        refundTxId: txn.id,
        expenseId: expenseId || null,
        counterpartyTxId: counterpartyTxId.trim() || null,
        amountMinor: Math.abs(txn.amountMinor),
        notes: notes.trim() || null,
      }),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["bank"] });
      qc.invalidateQueries({ queryKey: ["reconciliation"] });
      qc.invalidateQueries({ queryKey: ["budgets"] });
      onClose();
    },
  });

  const valid = Boolean(expenseId || counterpartyTxId.trim());

  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" onClick={onClose}>
      <form
        {...stylex.props(styles.modal)}
        data-testid="refund-link-modal"
        onClick={(e) => e.stopPropagation()}
        onSubmit={(e) => {
          e.preventDefault();
          if (valid) mut.mutate();
        }}
      >
        <div {...stylex.props(styles.modalTitle)}>
          Link refund / reversal · {fmtMoney(Math.abs(txn.amountMinor), txn.currency)}
        </div>
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.flabel)}>Original expense (optional)</span>
          <select
            {...stylex.props(styles.control)}
            aria-label="Original expense"
            value={expenseId}
            onChange={(e) => setExpenseId(e.target.value)}
          >
            <option value="">— select an expense</option>
            {expenses.map((ex) => (
              <option key={ex.id} value={ex.id}>
                {ex.payee ?? ex.id} · {fmtMoney(ex.amountMinor, ex.currency)}
              </option>
            ))}
          </select>
        </label>
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.flabel)}>Or original outflow transaction ID</span>
          <input
            {...stylex.props(styles.control)}
            aria-label="Original outflow transaction ID"
            value={counterpartyTxId}
            onChange={(e) => setCounterpartyTxId(e.target.value)}
            placeholder="Outflow bank transaction UUID"
          />
        </label>
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.flabel)}>Notes (optional)</span>
          <input
            {...stylex.props(styles.control)}
            aria-label="Refund notes"
            value={notes}
            onChange={(e) => setNotes(e.target.value)}
          />
        </label>
        <div {...stylex.props(styles.conservationBox)}>
          Linking a refund reduces net spend (and budget actuals) rather than inflating household income.
        </div>
        <div {...stylex.props(styles.modalActions)}>
          <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>
            Cancel
          </button>
          <button
            type="submit"
            {...stylex.props(styles.primary)}
            data-testid="confirm-refund-btn"
            disabled={!valid || mut.isPending}
          >
            {mut.isPending ? "Linking…" : "Link refund"}
          </button>
        </div>
      </form>
    </div>
  );
}

function AllocateMatchModal({
  token,
  txn,
  bills,
  expenses,
  receipts,
  onClose,
}: {
  token: string | null;
  txn: RichMatchableTx;
  bills: Bill[];
  expenses: Expense[];
  receipts: { id: string; merchant: string | null; totalMinor: number | null; currency: string | null }[];
  onClose: () => void;
}) {
  const qc = useQueryClient();
  const maxRemaining = txn.remainingMinor && txn.remainingMinor > 0 ? txn.remainingMinor : Math.abs(txn.amountMinor);
  const firstId = receipts[0]?.id ?? bills[0]?.id ?? expenses[0]?.id ?? "";
  const firstType = receipts[0] ? "receipt" : bills[0] ? "bill" : "expense";

  const [targets, setTargets] = useState([
    { targetType: firstType, targetId: firstId, amount: (maxRemaining / 100).toFixed(2) },
  ]);

  const parsedTargets = targets.map((t) => ({
    targetType: t.targetType,
    targetId: t.targetId.trim(),
    allocatedMinor: Math.round((parseFloat(t.amount) || 0) * 100),
  }));
  const totalAlloc = parsedTargets.reduce((acc, t) => acc + t.allocatedMinor, 0);
  const valid =
    parsedTargets.length >= 1 &&
    parsedTargets.every((t) => t.targetId.length > 0 && t.allocatedMinor > 0) &&
    totalAlloc <= maxRemaining;

  const mut = useMutation({
    mutationFn: () => allocateReconciliationMatch(token, { txnId: txn.id, targets: parsedTargets }),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["bank"] });
      qc.invalidateQueries({ queryKey: ["reconciliation"] });
      onClose();
    },
  });

  const optionsFor = (tt: string) => {
    if (tt === "receipt")
      return receipts.map((r) => ({
        id: r.id,
        label: `${r.merchant ?? "Receipt"} · ${fmtMoney(r.totalMinor ?? 0, r.currency ?? txn.currency)}`,
      }));
    if (tt === "bill")
      return bills.map((b) => ({ id: b.id, label: `${b.payee} · ${fmtMoney(b.amountMinor, b.currency)}` }));
    return expenses.map((e) => ({ id: e.id, label: `${e.payee ?? e.id} · ${fmtMoney(e.amountMinor, e.currency)}` }));
  };

  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" onClick={onClose}>
      <form
        {...stylex.props(styles.modal)}
        data-testid="allocate-match-modal"
        onClick={(e) => e.stopPropagation()}
        onSubmit={(e) => {
          e.preventDefault();
          if (valid) mut.mutate();
        }}
      >
        <div {...stylex.props(styles.modalTitle)}>
          Partial / Many-to-One match · {fmtMoney(maxRemaining, txn.currency)} open
        </div>
        {targets.map((row, idx) => {
          const opts = optionsFor(row.targetType);
          return (
            <div key={idx} {...stylex.props(styles.allocRow)}>
              <select
                {...stylex.props(styles.control)}
                aria-label={`Target ${idx + 1} type`}
                value={row.targetType}
                onChange={(e) => {
                  const nextType = e.target.value;
                  const nextOpts = optionsFor(nextType);
                  setTargets((prev) =>
                    prev.map((p, i) =>
                      i === idx ? { ...p, targetType: nextType, targetId: nextOpts[0]?.id ?? "" } : p,
                    ),
                  );
                }}
              >
                <option value="receipt">Receipt</option>
                <option value="bill">Bill</option>
                <option value="expense">Expense</option>
              </select>
              {opts.length > 0 ? (
                <select
                  {...stylex.props(styles.control)}
                  aria-label={`Target ${idx + 1} record`}
                  value={row.targetId}
                  onChange={(e) =>
                    setTargets((prev) => prev.map((p, i) => (i === idx ? { ...p, targetId: e.target.value } : p)))
                  }
                >
                  {opts.map((o) => (
                    <option key={o.id} value={o.id}>
                      {o.label}
                    </option>
                  ))}
                </select>
              ) : (
                <input
                  {...stylex.props(styles.control)}
                  aria-label={`Target ${idx + 1} record`}
                  placeholder="Target UUID"
                  value={row.targetId}
                  onChange={(e) =>
                    setTargets((prev) => prev.map((p, i) => (i === idx ? { ...p, targetId: e.target.value } : p)))
                  }
                />
              )}
              <input
                {...stylex.props(styles.control)}
                aria-label={`Target ${idx + 1} amount`}
                inputMode="decimal"
                value={row.amount}
                onChange={(e) =>
                  setTargets((prev) => prev.map((p, i) => (i === idx ? { ...p, amount: e.target.value } : p)))
                }
              />
              {targets.length > 1 && (
                <button
                  type="button"
                  {...stylex.props(styles.btn)}
                  onClick={() => setTargets((prev) => prev.filter((_, i) => i !== idx))}
                >
                  <Trash size={12} />
                </button>
              )}
            </div>
          );
        })}
        <button
          type="button"
          {...stylex.props(styles.btn)}
          data-testid="add-alloc-target-btn"
          onClick={() =>
            setTargets((prev) => [...prev, { targetType: "bill", targetId: bills[0]?.id ?? "", amount: "0.00" }])
          }
        >
          <Plus size={12} /> Add another target (many-to-one)
        </button>

        <div {...stylex.props(styles.conservationBox)}>
          Allocating {fmtMoney(totalAlloc, txn.currency)} of {fmtMoney(maxRemaining, txn.currency)} (
          {targets.length > 1 ? "many_to_one" : totalAlloc < maxRemaining ? "partial instalment" : "full"} match)
        </div>

        <div {...stylex.props(styles.modalActions)}>
          <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>
            Cancel
          </button>
          <button
            type="submit"
            {...stylex.props(styles.primary)}
            data-testid="confirm-allocate-btn"
            disabled={!valid || mut.isPending}
          >
            {mut.isPending ? "Matching…" : "Confirm allocation"}
          </button>
        </div>
      </form>
    </div>
  );
}

export function ReconciliationPanel({
  token,
  suggestions,
  isPending,
  isError,
  error,
  overview,
  bills,
  expenses,
  receipts,
  onConfirmReceiptMatch,
}: {
  token: string | null;
  suggestions: RichSuggestion[] | undefined;
  isPending: boolean;
  isError: boolean;
  error: unknown;
  overview: AccountReconciliationOverview | undefined;
  bills: Bill[];
  expenses: Expense[];
  receipts: { id: string; merchant: string | null; totalMinor: number | null; currency: string | null }[];
  onConfirmReceiptMatch: (txnId: string, receiptId: string) => void;
}) {
  const qc = useQueryClient();
  const [splitTarget, setSplitTarget] = useState<RichMatchableTx | null>(null);
  const [transferTarget, setTransferTarget] = useState<{ txn: RichMatchableTx; cpId: string } | null>(null);
  const [refundTarget, setRefundTarget] = useState<{
    txn: RichMatchableTx;
    expId: string;
    cpTxId: string;
  } | null>(null);
  const [allocTarget, setAllocTarget] = useState<RichMatchableTx | null>(null);
  const [correctingId, setCorrectingId] = useState<string | null>(null);
  const [correctionCategory, setCorrectionCategory] = useState<string>("Groceries");

  const catMut = useMutation({
    mutationFn: ({ txnId, categoryLabel }: { txnId: string; categoryLabel: string }) =>
      categorizeTransaction(token, { txnId, categoryLabel }),
    onSuccess: () => {
      setCorrectingId(null);
      qc.invalidateQueries({ queryKey: ["bank"] });
      qc.invalidateQueries({ queryKey: ["reconciliation"] });
    },
  });

  const recombineMut = useMutation({
    mutationFn: (txId: string) => recombineTransaction(token, txId),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["bank"] });
      qc.invalidateQueries({ queryKey: ["reconciliation"] });
    },
  });

  const splitTxns = overview?.transactions.filter((t) => t.classification === "split") ?? [];

  return (
    <div>
      <Card>
        <CardHeader>
          <CardTitle>Auto-suggested reconciliations · {suggestions?.length ?? 0} unmatched</CardTitle>
        </CardHeader>

        {overview && overview.rollup.length > 0 && (
          <div {...stylex.props(styles.rollupBar)} data-testid="cashflow-rollup-bar">
            {overview.rollup.map((r) => (
              <span key={r.currency}>
                <strong>{r.currency} net:</strong> income {fmtMoney(r.netIncomeMinor, r.currency)} · spend{" "}
                {fmtMoney(r.netSpendMinor, r.currency)}
                {(r.internalTransferInMinor > 0 || r.internalTransferOutMinor > 0) &&
                  ` · transfers excluded (${fmtMoney(r.internalTransferOutMinor + r.internalTransferInMinor, r.currency)})`}
                {r.refundOffsetMinor > 0 && ` · refunds offset (${fmtMoney(r.refundOffsetMinor, r.currency)})`}
              </span>
            ))}
          </div>
        )}

        {isPending ? (
          <Loading />
        ) : isError ? (
          <ErrorState error={error} />
        ) : !suggestions || suggestions.length === 0 ? (
          <EmptyState title="All reconciled">No unmatched transactions.</EmptyState>
        ) : (
          suggestions.map((s) => {
            const c = s.candidates[0];
            const catSug = s.categorySuggestion ?? null;
            const billCand = s.billCandidates?.[0] ?? null;
            const xferCand = s.transferCandidates?.[0] ?? null;
            const refundCand = s.refundCandidates?.[0] ?? null;
            const isCredit = s.txn.direction === "credit";

            return (
              <div key={s.txn.id} {...stylex.props(styles.reconItem)} data-testid="recon-row">
                <div {...stylex.props(styles.reconTop)}>
                  <span {...stylex.props(styles.grow, styles.bold)}>
                    {s.txn.merchant ?? s.txn.description ?? "—"}
                  </span>
                  {s.txn.reconciliationState === "partially_reconciled" && (
                    <Pill tone="warn">
                      partial · {fmtMoney(s.txn.remainingMinor ?? 0, s.txn.currency)} open
                    </Pill>
                  )}
                  {s.txn.categoryLabel && <Pill>{s.txn.categoryLabel}</Pill>}
                  <span {...stylex.props(styles.metaText)}>{s.txn.bookedOn ?? ""}</span>
                  <span {...stylex.props(styles.amount)}>
                    {fmtMoney(s.txn.amountMinor, s.txn.currency)}
                  </span>
                </div>

                {c ? (
                  <div {...stylex.props(styles.suggest)} data-testid="suggestion">
                    <Pill tone="accent">{c.score}% match</Pill>
                    <div {...stylex.props(styles.grow)}>
                      <div {...stylex.props(styles.bold)}>
                        {c.merchant ?? "receipt"} · {fmtMoney(c.totalMinor, c.currency)}
                      </div>
                      <div {...stylex.props(styles.reasons)}>{c.reasons.join(" · ")}</div>
                    </div>
                    <button
                      type="button"
                      {...stylex.props(styles.btn, styles.approve)}
                      onClick={() => onConfirmReceiptMatch(s.txn.id, c.receiptId)}
                    >
                      <Check size={13} /> Confirm match
                    </button>
                  </div>
                ) : (
                  !billCand &&
                  !xferCand &&
                  !refundCand && (
                    <div {...stylex.props(styles.note)}>No suggestion — review and link a receipt manually.</div>
                  )
                )}

                {billCand && (
                  <div {...stylex.props(styles.suggest)} data-testid="bill-suggestion">
                    <Pill tone="accent">{billCand.score}% bill</Pill>
                    <div {...stylex.props(styles.grow)}>
                      <div {...stylex.props(styles.bold)}>
                        {billCand.payee} · {fmtMoney(billCand.amountMinor, billCand.currency)}
                      </div>
                      <div {...stylex.props(styles.reasons)}>{billCand.explanation}</div>
                    </div>
                  </div>
                )}

                {xferCand && (
                  <div {...stylex.props(styles.suggest)} data-testid="transfer-suggestion">
                    <Pill tone="accent">{xferCand.score}% transfer</Pill>
                    <div {...stylex.props(styles.grow)}>
                      <div {...stylex.props(styles.bold)}>{xferCand.counterpartyAccountName}</div>
                      <div {...stylex.props(styles.reasons)}>{xferCand.explanation}</div>
                    </div>
                    <button
                      type="button"
                      {...stylex.props(styles.btn, styles.approve)}
                      onClick={() => setTransferTarget({ txn: s.txn, cpId: xferCand.counterpartyTxId })}
                    >
                      Link transfer
                    </button>
                  </div>
                )}

                {refundCand && (
                  <div {...stylex.props(styles.suggest)} data-testid="refund-suggestion">
                    <Pill tone="accent">{refundCand.score}% refund</Pill>
                    <div {...stylex.props(styles.grow)}>
                      <div {...stylex.props(styles.bold)}>{refundCand.label}</div>
                      <div {...stylex.props(styles.reasons)}>{refundCand.explanation}</div>
                    </div>
                    <button
                      type="button"
                      {...stylex.props(styles.btn, styles.approve)}
                      onClick={() =>
                        setRefundTarget({
                          txn: s.txn,
                          expId: refundCand.targetType === "expense" ? refundCand.targetId : "",
                          cpTxId: refundCand.targetType === "transaction" ? refundCand.targetId : "",
                        })
                      }
                    >
                      Link refund
                    </button>
                  </div>
                )}

                {catSug && (
                  <div {...stylex.props(styles.catChipBox)} data-testid="category-suggestion-chip">
                    <Pill tone="positive">{catSug.categoryLabel}</Pill>
                    <span {...stylex.props(styles.grow, styles.reasons)}>{catSug.explanation}</span>
                    <button
                      type="button"
                      {...stylex.props(styles.btn, styles.approve)}
                      data-testid={`confirm-category-${s.txn.id}`}
                      onClick={() => catMut.mutate({ txnId: s.txn.id, categoryLabel: catSug.categoryLabel })}
                    >
                      <Check size={12} /> Confirm category
                    </button>
                    <button
                      type="button"
                      {...stylex.props(styles.btn)}
                      data-testid={`correct-category-${s.txn.id}`}
                      onClick={() => {
                        setCorrectingId(s.txn.id);
                        setCorrectionCategory(
                          CATEGORIES.find((x) => x !== catSug.categoryLabel) ?? "Utilities",
                        );
                      }}
                    >
                      Correct
                    </button>
                  </div>
                )}

                {correctingId === s.txn.id && (
                  <div {...stylex.props(styles.catChipBox)} data-testid="category-correction-box">
                    <select
                      {...stylex.props(styles.inlineSelect)}
                      aria-label="Corrected category"
                      value={correctionCategory}
                      onChange={(e) => setCorrectionCategory(e.target.value)}
                    >
                      {CATEGORIES.map((cat) => (
                        <option key={cat} value={cat}>
                          {cat}
                        </option>
                      ))}
                    </select>
                    <button
                      type="button"
                      {...stylex.props(styles.btn, styles.approve)}
                      data-testid="save-category-correction-btn"
                      onClick={() => catMut.mutate({ txnId: s.txn.id, categoryLabel: correctionCategory })}
                    >
                      Apply learned rule
                    </button>
                    <button type="button" {...stylex.props(styles.btn)} onClick={() => setCorrectingId(null)}>
                      Cancel
                    </button>
                  </div>
                )}

                <div {...stylex.props(styles.actionBar)}>
                  <button
                    type="button"
                    {...stylex.props(styles.btn)}
                    data-testid={`split-btn-${s.txn.id}`}
                    onClick={() => setSplitTarget(s.txn)}
                  >
                    Split allocation
                  </button>
                  <button
                    type="button"
                    {...stylex.props(styles.btn)}
                    data-testid={`allocate-btn-${s.txn.id}`}
                    onClick={() => setAllocTarget(s.txn)}
                  >
                    Partial / Multi-match
                  </button>
                  <button
                    type="button"
                    {...stylex.props(styles.btn)}
                    data-testid={`transfer-btn-${s.txn.id}`}
                    onClick={() => setTransferTarget({ txn: s.txn, cpId: xferCand?.counterpartyTxId ?? "" })}
                  >
                    Mark transfer
                  </button>
                  {(isCredit || refundCand) && (
                    <button
                      type="button"
                      {...stylex.props(styles.btn)}
                      data-testid={`refund-btn-${s.txn.id}`}
                      onClick={() =>
                        setRefundTarget({
                          txn: s.txn,
                          expId: refundCand?.targetType === "expense" ? refundCand.targetId : "",
                          cpTxId: refundCand?.targetType === "transaction" ? refundCand.targetId : "",
                        })
                      }
                    >
                      Link refund
                    </button>
                  )}
                  {!catSug && correctingId !== s.txn.id && (
                    <button
                      type="button"
                      {...stylex.props(styles.btn)}
                      data-testid={`categorize-btn-${s.txn.id}`}
                      onClick={() => {
                        setCorrectingId(s.txn.id);
                        setCorrectionCategory("Groceries");
                      }}
                    >
                      Categorize
                    </button>
                  )}
                </div>
              </div>
            );
          })
        )}

        {splitTxns.map((st) => (
          <div key={st.id} {...stylex.props(styles.reconItem)} data-testid={`split-tx-row-${st.id}`}>
            <div {...stylex.props(styles.reconTop)}>
              <span {...stylex.props(styles.grow, styles.bold)}>
                {st.merchant ?? st.description ?? "Split transaction"}
              </span>
              <Pill tone="positive">split</Pill>
              <span {...stylex.props(styles.amount)}>{fmtMoney(st.amountMinor, st.currency)}</span>
              <button
                type="button"
                {...stylex.props(styles.btn)}
                data-testid={`recombine-btn-${st.id}`}
                disabled={recombineMut.isPending}
                onClick={() => recombineMut.mutate(st.id)}
              >
                <Refresh size={12} /> Recombine
              </button>
            </div>
          </div>
        ))}
      </Card>

      {splitTarget && (
        <SplitTransactionModal token={token} txn={splitTarget} onClose={() => setSplitTarget(null)} />
      )}
      {transferTarget && (
        <TransferLinkModal
          token={token}
          txn={transferTarget.txn}
          defaultCounterpartyId={transferTarget.cpId}
          onClose={() => setTransferTarget(null)}
        />
      )}
      {refundTarget && (
        <RefundLinkModal
          token={token}
          txn={refundTarget.txn}
          expenses={expenses}
          defaultExpenseId={refundTarget.expId}
          defaultCounterpartyTxId={refundTarget.cpTxId}
          onClose={() => setRefundTarget(null)}
        />
      )}
      {allocTarget && (
        <AllocateMatchModal
          token={token}
          txn={allocTarget}
          bills={bills}
          expenses={expenses}
          receipts={receipts}
          onClose={() => setAllocTarget(null)}
        />
      )}
    </div>
  );
}
