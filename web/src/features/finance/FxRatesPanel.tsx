import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Card, CardHeader, CardTitle } from "../../components/Card";
import { Pill, type PillTone } from "../../components/Pill";
import * as fxApi from "../../services/fx";

const styles = stylex.create({
  actions: { display: "flex", gap: "8px", marginLeft: "auto", flexWrap: "wrap" },
  smallBtn: { display: "inline-flex", alignItems: "center", gap: "5px", padding: "6px 11px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "12.5px" },
  accentBtn: { border: 0, backgroundColor: colors.accent, color: colors.accentInk, fontWeight: 500 },
  table: { width: "100%", borderCollapse: "collapse" },
  th: { textAlign: "left", fontSize: "11px", letterSpacing: "0.04em", textTransform: "uppercase", color: colors.ink3, padding: "10px 16px", borderBottom: `1px solid ${colors.line}` },
  thR: { textAlign: "right" },
  td: { padding: "10px 16px", borderBottom: `1px solid ${colors.line}`, fontSize: "13px" },
  tdR: { textAlign: "right", fontVariantNumeric: "tabular-nums", fontWeight: 500 },
  note: { padding: "14px 16px", fontSize: "13px", color: colors.ink3 },
  overlay: { position: "fixed", inset: 0, backgroundColor: "rgba(0,0,0,0.45)", display: "grid", placeItems: "center", zIndex: 60 },
  modal: { width: "420px", maxWidth: "92vw", backgroundColor: colors.bgElev, borderRadius: radius.lg, border: `1px solid ${colors.line}`, padding: "24px" },
  modalTitle: { fontSize: "17px", fontWeight: 600, marginBottom: "14px", color: colors.ink },
  two: { display: "grid", gridTemplateColumns: "1fr 1fr", gap: "10px" },
  field: { display: "block", marginBottom: "12px" },
  label: { display: "block", fontSize: "12px", color: colors.ink3, marginBottom: "5px" },
  control: { width: "100%", padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13px", boxSizing: "border-box" },
  modalActions: { display: "flex", justifyContent: "flex-end", gap: "8px", marginTop: "16px" },
  errText: { color: colors.danger, fontSize: "12.5px", marginTop: "6px" },
});

export function freshnessTone(state?: string | null): PillTone {
  switch (state) {
    case "fresh":
      return "positive";
    case "weekend_carry":
      return "accent";
    case "stale":
      return "warn";
    case "unavailable":
      return "danger";
    default:
      return "default";
  }
}

export function freshnessLabel(state?: string | null): string {
  switch (state) {
    case "fresh":
      return "fresh";
    case "weekend_carry":
      return "weekend carry";
    case "stale":
      return "stale";
    case "unavailable":
      return "unavailable";
    default:
      return state ?? "—";
  }
}

export function FxRatesPanel({ token }: { token: string | null }) {
  const qc = useQueryClient();
  const [showOverride, setShowOverride] = useState(false);
  const [baseCurrency, setBaseCurrency] = useState("USD");
  const [quoteCurrency, setQuoteCurrency] = useState("GBP");
  const [rate, setRate] = useState("");
  const [effectiveDate, setEffectiveDate] = useState("");
  const [reason, setReason] = useState("");

  const hasGetFx = typeof fxApi.getFxRates === "function";
  const fxQuery = useQuery({
    queryKey: ["fx", "rates", token],
    queryFn: () => fxApi.getFxRates(token),
    enabled: hasGetFx,
    retry: false,
  });

  const invalidateFx = () => {
    qc.invalidateQueries({ queryKey: ["fx", "rates"] });
    qc.invalidateQueries({ queryKey: ["wealth"] });
  };

  const refreshToday = useMutation({
    mutationFn: () => fxApi.refreshFxRates(token, 1),
    onSuccess: invalidateFx,
  });

  const backfill90d = useMutation({
    mutationFn: () => fxApi.refreshFxRates(token, 90),
    onSuccess: invalidateFx,
  });

  const overrideMut = useMutation({
    mutationFn: () =>
      fxApi.setFxOverride(
        {
          baseCurrency,
          quoteCurrency,
          rate: Number(rate),
          effectiveDate: effectiveDate.trim() || null,
          reason: reason.trim(),
        },
        token,
      ),
    onSuccess: () => {
      invalidateFx();
      setShowOverride(false);
      setRate("");
      setReason("");
    },
  });

  const validOverride =
    baseCurrency !== quoteCurrency && Number(rate) > 0 && Number.isFinite(Number(rate)) && reason.trim().length > 0;

  return (
    <Card>
      <CardHeader>
        <CardTitle>FX reference rates (ECB · {fxQuery.data?.reportingCurrency ?? "GBP"})</CardTitle>
        <div {...stylex.props(styles.actions)}>
          <button
            type="button"
            {...stylex.props(styles.smallBtn)}
            data-testid="fx-refresh-btn"
            disabled={refreshToday.isPending}
            onClick={() => refreshToday.mutate()}
          >
            {refreshToday.isPending ? "Refreshing…" : "Refresh ECB"}
          </button>
          <button
            type="button"
            {...stylex.props(styles.smallBtn)}
            data-testid="fx-backfill-btn"
            disabled={backfill90d.isPending}
            onClick={() => backfill90d.mutate()}
          >
            {backfill90d.isPending ? "Backfilling…" : "Backfill 90d"}
          </button>
          <button
            type="button"
            {...stylex.props(styles.smallBtn, styles.accentBtn)}
            data-testid="fx-override-open-btn"
            onClick={() => setShowOverride(true)}
          >
            Manual override
          </button>
        </div>
      </CardHeader>

      {!fxQuery.data ? (
        <div {...stylex.props(styles.note)}>
          ECB reference rates overlay native balances; unavailable pairs are flagged explicitly and never fabricated.
        </div>
      ) : (
        <table {...stylex.props(styles.table)} data-testid="fx-rates-table">
          <thead>
            <tr>
              <th {...stylex.props(styles.th)}>Pair</th>
              <th {...stylex.props(styles.th)}>Source</th>
              <th {...stylex.props(styles.th)}>Effective</th>
              <th {...stylex.props(styles.th)}>Freshness</th>
              <th {...stylex.props(styles.th, styles.thR)}>Rate</th>
            </tr>
          </thead>
          <tbody>
            {fxQuery.data.rates.map((row) => (
              <tr key={`${row.baseCurrency}-${row.quoteCurrency}`} data-testid="fx-rate-row">
                <td {...stylex.props(styles.td)}>
                  {row.baseCurrency} → {row.quoteCurrency}
                </td>
                <td {...stylex.props(styles.td)}>
                  {row.isOverride ? <Pill tone="accent">Principal override</Pill> : (row.provider ?? "—")}
                </td>
                <td {...stylex.props(styles.td)}>{row.effectiveDate ?? "—"}</td>
                <td {...stylex.props(styles.td)}>
                  <Pill tone={freshnessTone(row.freshness)}>{freshnessLabel(row.freshness)}</Pill>
                </td>
                <td {...stylex.props(styles.td, styles.tdR)}>
                  {row.rate != null ? row.rate.toFixed(4) : "—"}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}

      {showOverride && (
        <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" onClick={() => setShowOverride(false)}>
          <form
            {...stylex.props(styles.modal)}
            data-testid="fx-override-modal"
            onClick={(e) => e.stopPropagation()}
            onSubmit={(e) => {
              e.preventDefault();
              if (validOverride) overrideMut.mutate();
            }}
          >
            <div {...stylex.props(styles.modalTitle)}>Principal FX rate override</div>
            <div {...stylex.props(styles.two)}>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Base currency</span>
                <select
                  {...stylex.props(styles.control)}
                  aria-label="Base currency"
                  value={baseCurrency}
                  onChange={(e) => setBaseCurrency(e.target.value)}
                >
                  {["USD", "EUR", "SGD", "CHF", "GBP"].map((c) => (
                    <option key={c} value={c}>{c}</option>
                  ))}
                </select>
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Quote currency</span>
                <select
                  {...stylex.props(styles.control)}
                  aria-label="Quote currency"
                  value={quoteCurrency}
                  onChange={(e) => setQuoteCurrency(e.target.value)}
                >
                  {["GBP", "USD", "EUR", "SGD", "CHF"].map((c) => (
                    <option key={c} value={c}>{c}</option>
                  ))}
                </select>
              </label>
            </div>
            <div {...stylex.props(styles.two)}>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Override rate</span>
                <input
                  {...stylex.props(styles.control)}
                  aria-label="Override rate"
                  inputMode="decimal"
                  value={rate}
                  onChange={(e) => setRate(e.target.value)}
                  placeholder="0.8125"
                />
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Effective date (optional)</span>
                <input
                  {...stylex.props(styles.control)}
                  aria-label="Effective date"
                  type="date"
                  value={effectiveDate}
                  onChange={(e) => setEffectiveDate(e.target.value)}
                />
              </label>
            </div>
            <label {...stylex.props(styles.field)}>
              <span {...stylex.props(styles.label)}>Audit reason (required)</span>
              <input
                {...stylex.props(styles.control)}
                aria-label="Override reason"
                value={reason}
                onChange={(e) => setReason(e.target.value)}
                placeholder="e.g. Treasury forward contract lock"
              />
            </label>
            {overrideMut.isError && (
              <div {...stylex.props(styles.errText)} role="alert">
                {(overrideMut.error as Error).message}
              </div>
            )}
            <div {...stylex.props(styles.modalActions)}>
              <button type="button" {...stylex.props(styles.smallBtn)} onClick={() => setShowOverride(false)}>
                Cancel
              </button>
              <button
                type="submit"
                {...stylex.props(styles.smallBtn, styles.accentBtn)}
                disabled={!validOverride || overrideMut.isPending}
              >
                {overrideMut.isPending ? "Saving…" : "Save override"}
              </button>
            </div>
          </form>
        </div>
      )}
    </Card>
  );
}
