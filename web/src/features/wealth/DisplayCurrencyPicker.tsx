import * as stylex from "@stylexjs/stylex";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Pill } from "../../components/Pill";
import { fmtMoney } from "../../data/money";
import { freshnessLabel, freshnessTone } from "../finance/FxRatesPanel";
import * as systemApi from "../../services/system";
import type { FxRateUsed, NativeCurrencyTotal, UnconvertibleComponent } from "../../services/wealth";

const styles = stylex.create({
  bar: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    gap: "12px",
    flexWrap: "wrap",
    padding: "10px 14px",
    borderRadius: radius.md,
    backgroundColor: colors.bgSunken,
    marginBottom: "16px",
  },
  left: { display: "flex", alignItems: "center", gap: "8px", flexWrap: "wrap" },
  label: { fontSize: "11.5px", fontWeight: 600, letterSpacing: "0.05em", textTransform: "uppercase", color: colors.ink3 },
  seg: { display: "inline-flex", gap: "3px", padding: "3px", borderRadius: radius.sm, backgroundColor: colors.bgElev, border: `1px solid ${colors.line}` },
  btn: {
    padding: "4px 10px",
    borderRadius: "5px",
    border: 0,
    background: "transparent",
    color: colors.ink3,
    cursor: "pointer",
    fontSize: "12px",
    fontWeight: 500,
  },
  btnOn: { backgroundColor: colors.accentSoft, color: colors.accent },
  saveBtn: {
    padding: "5px 10px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink2,
    cursor: "pointer",
    fontSize: "12px",
  },
  breakdownWrap: { marginTop: "14px", paddingTop: "12px", borderTop: `1px solid ${colors.line}` },
  subHead: { fontSize: "11px", letterSpacing: "0.05em", textTransform: "uppercase", color: colors.ink3, marginBottom: "8px", fontWeight: 600 },
  chips: { display: "flex", gap: "8px", flexWrap: "wrap" },
  chip: {
    display: "inline-flex",
    alignItems: "center",
    gap: "6px",
    padding: "5px 10px",
    borderRadius: radius.sm,
    backgroundColor: colors.bgSunken,
    fontSize: "12.5px",
    color: colors.ink2,
    fontVariantNumeric: "tabular-nums",
  },
  warnList: { marginTop: "10px", display: "flex", flexDirection: "column", gap: "6px" },
  warnRow: {
    display: "flex",
    alignItems: "center",
    gap: "8px",
    fontSize: "12.5px",
    color: colors.ink2,
  },
});

const CURRENCIES = ["GBP", "USD", "SGD", "EUR", "CHF"] as const;

export function DisplayCurrencyPicker({
  token,
  value,
  onChange,
}: {
  token: string | null;
  value: string | null;
  onChange: (ccy: string | null) => void;
}) {
  const qc = useQueryClient();
  const hasPrefs = typeof systemApi.getTenantPreferences === "function";
  const prefsQ = useQuery({
    queryKey: ["tenant", "preferences", token],
    queryFn: () => systemApi.getTenantPreferences(token),
    enabled: hasPrefs,
    retry: false,
  });

  const savePrefMut = useMutation({
    mutationFn: async (nextCcy: string) => {
      const current = prefsQ.data ?? {
        approvalThresholdGbpMinor: 150000,
        approvalThresholdSgdMinor: 250000,
        displayCurrency: "native",
        varianceFlagPct: 15,
        billReminderDays: 5,
        onepasswordVaults: [],
      };
      return systemApi.updateTenantPreferences(token, { ...current, displayCurrency: nextCcy });
    },
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["tenant", "preferences"] });
      qc.invalidateQueries({ queryKey: ["wealth"] });
      qc.invalidateQueries({ queryKey: ["ledger"] });
    },
  });

  const prefCcy = prefsQ.data?.displayCurrency ?? "native";
  const active = value ?? (prefCcy !== "native" ? prefCcy : "GBP");

  return (
    <div {...stylex.props(styles.bar)} data-testid="display-currency-picker">
      <div {...stylex.props(styles.left)}>
        <span {...stylex.props(styles.label)}>Display currency</span>
        <div {...stylex.props(styles.seg)} role="group" aria-label="Display currency">
          {CURRENCIES.map((c) => (
            <button
              key={c}
              type="button"
              aria-pressed={active === c}
              data-testid={`display-ccy-${c}`}
              {...stylex.props(styles.btn, active === c && styles.btnOn)}
              onClick={() => onChange(c)}
            >
              {c}
            </button>
          ))}
        </div>
        {prefCcy === "native" ? (
          <Pill>Pref: native (GBP fallback)</Pill>
        ) : (
          <Pill tone="accent">Default: {prefCcy}</Pill>
        )}
      </div>
      {hasPrefs && value && value !== prefCcy && (
        <button
          type="button"
          {...stylex.props(styles.saveBtn)}
          data-testid="save-display-currency-pref"
          disabled={savePrefMut.isPending}
          onClick={() => savePrefMut.mutate(value)}
        >
          {savePrefMut.isPending ? "Saving…" : `Save ${value} as default`}
        </button>
      )}
    </div>
  );
}

export function ConvertedBreakdownBar({
  displayCurrency,
  nativeBreakdown,
  fxRatesUsed,
  unconvertibleComponents,
}: {
  displayCurrency: string;
  nativeBreakdown?: NativeCurrencyTotal[];
  fxRatesUsed?: FxRateUsed[];
  unconvertibleComponents?: UnconvertibleComponent[];
}) {
  const hasNative = (nativeBreakdown?.length ?? 0) > 0;
  const hasFx = (fxRatesUsed?.length ?? 0) > 0;
  const hasWarnings = (unconvertibleComponents?.length ?? 0) > 0;

  if (!hasNative && !hasFx && !hasWarnings) return null;

  return (
    <div {...stylex.props(styles.breakdownWrap)} data-testid="converted-breakdown">
      {hasNative && (
        <>
          <div {...stylex.props(styles.subHead)}>Native currency breakdown (never summed unconverted)</div>
          <div {...stylex.props(styles.chips)}>
            {nativeBreakdown?.map((nb) => (
              <span key={nb.currency} {...stylex.props(styles.chip)} data-testid="native-bucket-chip">
                <strong>{nb.currency}</strong> {fmtMoney(nb.nativeAmountMinor, nb.currency)}
                {nb.currency !== displayCurrency && (
                  <span>
                    → {nb.convertedAmountMinor != null ? fmtMoney(nb.convertedAmountMinor, displayCurrency) : "unconvertible"}
                  </span>
                )}
              </span>
            ))}
          </div>
        </>
      )}
      {hasFx && (
        <div {...stylex.props(styles.warnList)}>
          {fxRatesUsed?.map((fx) => (
            <div key={`${fx.pair}-${fx.effectiveDate}`} {...stylex.props(styles.warnRow)} data-testid="fx-used-badge">
              <span>
                FX {fx.pair} @ {fx.rate.toFixed(4)} ({fx.provider} · {fx.effectiveDate})
              </span>
              <Pill tone={freshnessTone(fx.freshness)}>{freshnessLabel(fx.freshness)}</Pill>
            </div>
          ))}
        </div>
      )}
      {hasWarnings && (
        <div {...stylex.props(styles.warnList)}>
          {unconvertibleComponents?.map((u, idx) => (
            <div key={`${u.component}-${idx}`} {...stylex.props(styles.warnRow)} data-testid="unconvertible-disclosure">
              <Pill tone={u.status === "unavailable" ? "danger" : "warn"}>{u.status}</Pill>
              <span>{u.reason}</span>
            </div>
          ))}
        </div>
      )}
    </div>
  );
}
