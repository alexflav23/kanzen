import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Pill } from "../../components/Pill";
import { Calendar as CalendarIcon, External } from "../../components/icons";
import { fmtMoney } from "../../data/money";
import { listProperties } from "../../services/properties";
import {
  skipBillCycle,
  updateBill,
  type Bill,
  type BillApplyScope,
} from "../../services/finance";

const BILL_CATEGORIES = ["utilities", "insurance", "services", "subscriptions", "tax", "other"];
const CADENCES = ["weekly", "monthly", "quarterly", "semi_annually", "annually"];
const CURRENCIES = ["GBP", "SGD", "USD", "EUR"];
const STATUSES: ("active" | "paused" | "cancelled")[] = ["active", "paused", "cancelled"];

const styles = stylex.create({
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
  topRow: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    gap: "10px",
    marginBottom: "16px",
  },
  modalTitle: {
    fontSize: "18px",
    fontWeight: 600,
    color: colors.ink,
  },
  calLink: {
    display: "inline-flex",
    alignItems: "center",
    gap: "5px",
    fontSize: "12.5px",
    color: colors.accent,
    textDecoration: "none",
    fontWeight: 500,
  },
  grid2: {
    display: "grid",
    gridTemplateColumns: "1fr 1fr",
    gap: "12px",
  },
  field: {
    display: "block",
    marginBottom: "13px",
  },
  flabel: {
    display: "block",
    fontSize: "12px",
    color: colors.ink3,
    marginBottom: "5px",
  },
  control: {
    width: "100%",
    padding: "8px 10px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "13.5px",
    boxSizing: "border-box",
  },
  checkRow: {
    display: "flex",
    alignItems: "center",
    gap: "8px",
    fontSize: "13px",
    color: colors.ink2,
    marginBottom: "14px",
  },
  scopeBox: {
    padding: "12px 14px",
    borderRadius: radius.md,
    backgroundColor: colors.bgSunken,
    border: `1px solid ${colors.line}`,
    marginBottom: "14px",
  },
  scopeTitle: {
    fontSize: "12px",
    fontWeight: 600,
    color: colors.ink,
    marginBottom: "8px",
    textTransform: "uppercase",
    letterSpacing: "0.04em",
  },
  radioRow: {
    display: "flex",
    alignItems: "flex-start",
    gap: "8px",
    fontSize: "13px",
    color: colors.ink2,
    marginBottom: "6px",
    cursor: "pointer",
  },
  note: {
    padding: "10px 12px",
    borderRadius: radius.sm,
    backgroundColor: colors.accentSoft,
    fontSize: "12.5px",
    color: colors.ink2,
    marginBottom: "12px",
  },
  errNote: {
    padding: "10px 12px",
    borderRadius: radius.sm,
    backgroundColor: colors.dangerSoft,
    fontSize: "12.5px",
    color: colors.danger,
    marginBottom: "12px",
  },
  quickRow: {
    display: "flex",
    alignItems: "center",
    gap: "8px",
    flexWrap: "wrap",
    marginBottom: "14px",
  },
  btn: {
    padding: "7px 12px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink,
    cursor: "pointer",
    fontSize: "12.5px",
  },
  dangerBtn: {
    padding: "7px 12px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.danger}`,
    backgroundColor: colors.dangerSoft,
    color: colors.danger,
    cursor: "pointer",
    fontSize: "12.5px",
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

export function BillEditorModal({
  token,
  bill,
  onClose,
}: {
  token: string | null;
  bill: Bill;
  onClose: () => void;
}) {
  const qc = useQueryClient();
  const props = useQuery({
    queryKey: ["properties", token],
    queryFn: () => listProperties(token),
  });

  const [payee, setPayee] = useState(bill.payee);
  const [expectedAmount, setExpectedAmount] = useState((bill.amountMinor / 100).toFixed(2));
  const [currency, setCurrency] = useState(bill.currency || "GBP");
  const [cadence, setCadence] = useState(bill.frequency ?? "monthly");
  const [nextDueOn, setNextDueOn] = useState(bill.nextDueOn ?? "");
  const [reminderLeadDays, setReminderLeadDays] = useState(String(bill.reminderLeadDays ?? 5));
  const [propertyId, setPropertyId] = useState(bill.propertyId ?? "");
  const [category, setCategory] = useState(bill.category ?? "utilities");
  const [autoPay, setAutoPay] = useState(Boolean(bill.autoPay));
  const [status, setStatus] = useState<"active" | "paused" | "cancelled">(
    (bill.status as "active" | "paused" | "cancelled") ?? "active",
  );
  const [applyScope, setApplyScope] = useState<BillApplyScope>("future_only");

  const expectedAmountMinor = Math.round((parseFloat(expectedAmount) || 0) * 100);
  const leadDaysInt = Math.max(0, Math.min(365, parseInt(reminderLeadDays, 10) || 0));
  const amountChanged = expectedAmountMinor !== bill.amountMinor;

  const invalidateAll = () => {
    qc.invalidateQueries({ queryKey: ["bills"] });
    qc.invalidateQueries({ queryKey: ["payments"] });
    qc.invalidateQueries({ queryKey: ["finance", "reminders"] });
  };

  const saveMut = useMutation({
    mutationFn: () =>
      updateBill(
        bill.id,
        {
          payee: payee.trim(),
          expectedAmountMinor,
          currency,
          cadence,
          nextDueOn: nextDueOn || null,
          clearNextDueOn: !nextDueOn && Boolean(bill.nextDueOn),
          reminderLeadDays: leadDaysInt,
          propertyId: propertyId || null,
          clearPropertyId: !propertyId && Boolean(bill.propertyId),
          category,
          autoPay,
          status,
          applyScope,
        },
        token,
      ),
    onSuccess: () => {
      invalidateAll();
      onClose();
    },
  });

  const skipMut = useMutation({
    mutationFn: () => skipBillCycle(bill.id, applyScope, token),
    onSuccess: () => {
      invalidateAll();
      onClose();
    },
  });

  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" onClick={onClose}>
      <form
        {...stylex.props(styles.modal)}
        data-testid="bill-editor-modal"
        onClick={(e) => e.stopPropagation()}
        onSubmit={(e) => {
          e.preventDefault();
          if (payee.trim() && expectedAmountMinor > 0) saveMut.mutate();
        }}
      >
        <div {...stylex.props(styles.topRow)}>
          <div {...stylex.props(styles.modalTitle)}>Edit recurring bill</div>
          <a
            href={`/calendar?category=bill&billId=${encodeURIComponent(bill.id)}`}
            {...stylex.props(styles.calLink)}
            data-testid="bill-calendar-deeplink"
          >
            <CalendarIcon size={14} /> Open in Calendar <External size={12} />
          </a>
        </div>

        <div {...stylex.props(styles.quickRow)}>
          <Pill tone={status === "active" ? "positive" : status === "paused" ? "warn" : "danger"}>
            {status}
          </Pill>
          {status !== "paused" ? (
            <button
              type="button"
              {...stylex.props(styles.btn)}
              data-testid="bill-pause-btn"
              onClick={() => setStatus("paused")}
            >
              Pause schedule
            </button>
          ) : (
            <button
              type="button"
              {...stylex.props(styles.btn)}
              data-testid="bill-resume-btn"
              onClick={() => setStatus("active")}
            >
              Resume schedule
            </button>
          )}
          {status !== "cancelled" && (
            <button
              type="button"
              {...stylex.props(styles.dangerBtn)}
              data-testid="bill-cancel-btn"
              onClick={() => setStatus("cancelled")}
            >
              Cancel bill
            </button>
          )}
          <button
            type="button"
            {...stylex.props(styles.btn)}
            data-testid="bill-skip-cycle-btn"
            disabled={skipMut.isPending}
            onClick={() => skipMut.mutate()}
          >
            {skipMut.isPending ? "Skipping…" : "Skip next cycle"}
          </button>
        </div>

        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.flabel)}>Payee</span>
          <input
            {...stylex.props(styles.control)}
            aria-label="Edit payee"
            value={payee}
            onChange={(e) => setPayee(e.target.value)}
          />
        </label>

        <div {...stylex.props(styles.grid2)}>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.flabel)}>Expected amount</span>
            <input
              {...stylex.props(styles.control)}
              aria-label="Expected amount"
              inputMode="decimal"
              value={expectedAmount}
              onChange={(e) => setExpectedAmount(e.target.value)}
            />
          </label>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.flabel)}>Currency</span>
            <select
              {...stylex.props(styles.control)}
              aria-label="Edit currency"
              value={currency}
              onChange={(e) => setCurrency(e.target.value)}
            >
              {CURRENCIES.map((c) => (
                <option key={c} value={c}>
                  {c}
                </option>
              ))}
            </select>
          </label>
        </div>

        <div {...stylex.props(styles.grid2)}>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.flabel)}>Cadence</span>
            <select
              {...stylex.props(styles.control)}
              aria-label="Edit cadence"
              value={cadence}
              onChange={(e) => setCadence(e.target.value)}
            >
              {CADENCES.map((c) => (
                <option key={c} value={c}>
                  {c.replace("_", "-")}
                </option>
              ))}
            </select>
          </label>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.flabel)}>Next due date</span>
            <input
              type="date"
              {...stylex.props(styles.control)}
              aria-label="Next due date"
              value={nextDueOn}
              onChange={(e) => setNextDueOn(e.target.value)}
            />
          </label>
        </div>

        <div {...stylex.props(styles.grid2)}>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.flabel)}>Reminder lead days</span>
            <input
              type="number"
              min={0}
              max={365}
              {...stylex.props(styles.control)}
              aria-label="Reminder lead days"
              value={reminderLeadDays}
              onChange={(e) => setReminderLeadDays(e.target.value)}
            />
          </label>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.flabel)}>Lifecycle status</span>
            <select
              {...stylex.props(styles.control)}
              aria-label="Lifecycle status"
              value={status}
              onChange={(e) => setStatus(e.target.value as "active" | "paused" | "cancelled")}
            >
              {STATUSES.map((s) => (
                <option key={s} value={s}>
                  {s}
                </option>
              ))}
            </select>
          </label>
        </div>

        <div {...stylex.props(styles.grid2)}>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.flabel)}>Property (optional)</span>
            <select
              {...stylex.props(styles.control)}
              aria-label="Edit property"
              value={propertyId}
              onChange={(e) => setPropertyId(e.target.value)}
            >
              <option value="">— none</option>
              {(props.data ?? []).map((p) => (
                <option key={p.id} value={p.id}>
                  {p.name}
                </option>
              ))}
            </select>
          </label>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.flabel)}>Category</span>
            <select
              {...stylex.props(styles.control)}
              aria-label="Edit category"
              value={category}
              onChange={(e) => setCategory(e.target.value)}
            >
              {BILL_CATEGORIES.map((c) => (
                <option key={c} value={c}>
                  {c}
                </option>
              ))}
            </select>
          </label>
        </div>

        <label {...stylex.props(styles.checkRow)}>
          <input
            type="checkbox"
            aria-label="Settles externally via Direct Debit / Auto-pay"
            checked={autoPay}
            onChange={(e) => setAutoPay(e.target.checked)}
          />
          <span>Settles externally via Direct Debit / Auto-pay (Kanzen never moves money)</span>
        </label>

        <div {...stylex.props(styles.scopeBox)} data-testid="apply-scope-selector">
          <div {...stylex.props(styles.scopeTitle)}>Apply changes to</div>
          <label {...stylex.props(styles.radioRow)}>
            <input
              type="radio"
              name="applyScope"
              value="future_only"
              checked={applyScope === "future_only"}
              onChange={() => setApplyScope("future_only")}
            />
            <span>
              <strong>Future occurrences only</strong> — leave any open scheduled payment in the Pay queue untouched.
            </span>
          </label>
          <label {...stylex.props(styles.radioRow)}>
            <input
              type="radio"
              name="applyScope"
              value="include_pending"
              checked={applyScope === "include_pending"}
              onChange={() => setApplyScope("include_pending")}
            />
            <span>
              <strong>Include open pending payment</strong> — update (or cancel if paused/cancelled) open scheduled payments.
            </span>
          </label>
        </div>

        {amountChanged && expectedAmountMinor > 0 && (
          <div {...stylex.props(styles.note)} data-testid="variance-recalibration-hint">
            Updating expected amount from {fmtMoney(bill.amountMinor, bill.currency)} to{" "}
            {fmtMoney(expectedAmountMinor, currency)} recalibrates the ±15% variance baseline so the next expected
            invoice won&apos;t raise a false alarm.
          </div>
        )}

        {(saveMut.isError || skipMut.isError) && (
          <div {...stylex.props(styles.errNote)}>
            {String((saveMut.error ?? skipMut.error) ?? "Failed to update bill")}
          </div>
        )}

        <div {...stylex.props(styles.modalActions)}>
          <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>
            Cancel
          </button>
          <button
            type="submit"
            {...stylex.props(styles.primary)}
            data-testid="save-bill-edits-btn"
            disabled={!payee.trim() || expectedAmountMinor <= 0 || saveMut.isPending}
          >
            {saveMut.isPending ? "Saving…" : "Save changes"}
          </button>
        </div>
      </form>
    </div>
  );
}
