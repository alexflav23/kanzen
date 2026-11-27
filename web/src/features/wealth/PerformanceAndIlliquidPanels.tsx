import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Card, CardHeader, CardTitle } from "../../components/Card";
import { Pill } from "../../components/Pill";
import { fmtMoney } from "../../data/money";
import * as wealthApi from "../../services/wealth";
import type { IlliquidValuation } from "../../services/wealth";

const styles = stylex.create({
  card: { padding: "22px", marginBottom: "20px" },
  metrics: { display: "grid", gridTemplateColumns: "repeat(4, 1fr)", gap: "12px", marginTop: "12px" },
  cell: { padding: "12px 14px", borderRadius: radius.md, backgroundColor: colors.bgSunken },
  cellLabel: { fontSize: "11px", color: colors.ink3, textTransform: "uppercase", letterSpacing: "0.05em" },
  cellVal: { fontSize: "19px", fontWeight: 600, color: colors.ink, fontVariantNumeric: "tabular-nums", marginTop: "4px" },
  pos: { color: colors.positive },
  neg: { color: colors.danger },
  meta: { fontSize: "12px", color: colors.ink3, marginTop: "10px" },
  row: { display: "flex", alignItems: "center", justifyContent: "space-between", gap: "10px", padding: "11px 0", borderBottom: `1px solid ${colors.line}`, fontSize: "13.5px" },
  rowLeft: { display: "flex", alignItems: "center", gap: "8px", flexWrap: "wrap" },
  bold: { fontWeight: 500, color: colors.ink },
  sub: { fontSize: "12px", color: colors.ink3 },
  amt: { fontWeight: 600, fontVariantNumeric: "tabular-nums", color: colors.ink },
  inlineForm: { display: "flex", alignItems: "center", gap: "8px", marginTop: "12px", flexWrap: "wrap" },
  input: { padding: "6px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "12.5px" },
  btn: { padding: "6px 11px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "12.5px" },
  accentBtn: { border: 0, backgroundColor: colors.accent, color: colors.accentInk, fontWeight: 500 },
});

export function TwrPerformanceCard({
  token,
  entity,
  from,
  to,
  displayCurrency,
}: {
  token: string | null;
  entity: string | null;
  from: string;
  to: string;
  displayCurrency: string | null;
}) {
  const [benchmark, setBenchmark] = useState("VWRL");
  const hasPerf = typeof wealthApi.getPerformance === "function";
  const perfQ = useQuery({
    queryKey: ["wealth", "performance", token, entity, from, to, displayCurrency, benchmark],
    queryFn: () =>
      wealthApi.getPerformance(token, {
        entity,
        from,
        to,
        displayCurrency,
        benchmarkSymbol: benchmark || null,
      }),
    enabled: hasPerf,
    retry: false,
  });

  if (!hasPerf || !perfQ.data) return null;
  const p = perfQ.data;
  const ccy = p.currency || displayCurrency || "GBP";

  return (
    <Card style={styles.card}>
      <CardHeader>
        <CardTitle>Time-weighted return (TWR)</CardTitle>
        <input
          {...stylex.props(styles.input)}
          aria-label="Benchmark ticker"
          value={benchmark}
          onChange={(e) => setBenchmark(e.target.value.toUpperCase())}
          placeholder="Benchmark (e.g. VWRL)"
        />
      </CardHeader>
      <div {...stylex.props(styles.metrics)} data-testid="twr-performance-card">
        <div {...stylex.props(styles.cell)}>
          <div {...stylex.props(styles.cellLabel)}>Portfolio TWR</div>
          <div {...stylex.props(styles.cellVal, p.twrPct >= 0 ? styles.pos : styles.neg)} data-testid="twr-pct">
            {p.twrPct >= 0 ? "+" : ""}
            {p.twrPct.toFixed(2)}%
          </div>
        </div>
        <div {...stylex.props(styles.cell)}>
          <div {...stylex.props(styles.cellLabel)}>Net external flows</div>
          <div {...stylex.props(styles.cellVal)}>{fmtMoney(p.netContributionsMinor, ccy)}</div>
        </div>
        <div {...stylex.props(styles.cell)}>
          <div {...stylex.props(styles.cellLabel)}>Distributions</div>
          <div {...stylex.props(styles.cellVal)}>{fmtMoney(p.distributionsMinor, ccy)}</div>
        </div>
        <div {...stylex.props(styles.cell)}>
          <div {...stylex.props(styles.cellLabel)}>
            {p.benchmark ? `vs ${p.benchmark.symbol}` : "Annualised"}
          </div>
          <div {...stylex.props(styles.cellVal)}>
            {p.benchmark
              ? `${p.benchmark.alphaPct >= 0 ? "+" : ""}${p.benchmark.alphaPct.toFixed(2)}% α`
              : p.annualizedTwrPct != null
                ? `${p.annualizedTwrPct.toFixed(2)}%`
                : "—"}
          </div>
        </div>
      </div>
      <div {...stylex.props(styles.meta)}>{p.methodology}</div>
    </Card>
  );
}

export function IlliquidAndLiabilitiesPanel({
  token,
  entity,
  illiquidItems,
  illiquidStaleCount,
}: {
  token: string | null;
  entity: string | null;
  illiquidItems?: IlliquidValuation[];
  illiquidStaleCount?: number;
}) {
  const qc = useQueryClient();
  const hasLiab = typeof wealthApi.listLiabilities === "function";
  const liabQ = useQuery({
    queryKey: ["wealth", "liabilities", token, entity],
    queryFn: () => wealthApi.listLiabilities(token, entity),
    enabled: hasLiab,
    retry: false,
  });

  const [repayId, setRepayId] = useState<string | null>(null);
  const [principalMajor, setPrincipalMajor] = useState("");
  const [interestMajor, setInterestMajor] = useState("0");

  const repayMut = useMutation({
    mutationFn: (id: string) =>
      wealthApi.recordLiabilityRepayment(
        id,
        {
          eventKind: "repayment",
          principalMinor: Math.round((parseFloat(principalMajor) || 0) * 100),
          interestMinor: Math.round((parseFloat(interestMajor) || 0) * 100),
          postToLedger: true,
        },
        token,
      ),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["wealth"] });
      setRepayId(null);
      setPrincipalMajor("");
      setInterestMajor("0");
    },
  });

  const hasIlliquid = (illiquidItems?.length ?? 0) > 0;
  const liabilities = liabQ.data ?? [];
  if (!hasIlliquid && liabilities.length === 0) return null;

  return (
    <Card style={styles.card}>
      <CardHeader>
        <CardTitle>Illiquid registry valuations &amp; credit facilities</CardTitle>
        {(illiquidStaleCount ?? 0) > 0 && (
          <Pill tone="warn">{illiquidStaleCount} illiquid &gt;365d stale</Pill>
        )}
      </CardHeader>

      {hasIlliquid && (
        <div data-testid="illiquid-valuations-list">
          {illiquidItems?.map((it) => (
            <div key={it.assetId} {...stylex.props(styles.row)} data-testid="illiquid-valuation-row">
              <div {...stylex.props(styles.rowLeft)}>
                <span {...stylex.props(styles.bold)}>{it.title}</span>
                <span {...stylex.props(styles.sub)}>({it.valuationKind}{it.valuedAt ? ` · ${it.valuedAt}` : ""})</span>
                <Pill tone={it.freshness === "illiquid_stale" ? "warn" : "positive"}>
                  {it.freshness === "illiquid_stale" ? "illiquid stale (>365d)" : "fresh"}
                </Pill>
              </div>
              <span {...stylex.props(styles.amt)}>{fmtMoney(it.amountMinor, it.currency)}</span>
            </div>
          ))}
        </div>
      )}

      {liabilities.length > 0 && (
        <div data-testid="liabilities-list">
          {liabilities.map((lb) => (
            <div key={lb.id} {...stylex.props(styles.row)} data-testid="liability-row">
              <div {...stylex.props(styles.rowLeft)}>
                <span {...stylex.props(styles.bold)}>{lb.name}</span>
                <Pill>{lb.kind.replace(/_/g, " ")}</Pill>
                {lb.creditUtilizationPct != null && (
                  <Pill tone={lb.creditUtilizationPct >= 85 ? "warn" : "default"}>
                    {lb.creditUtilizationPct.toFixed(1)}% limit used
                  </Pill>
                )}
                {lb.currentLtvPct != null && (
                  <Pill tone={lb.ltvBreached ? "danger" : lb.ltvWarning ? "warn" : "positive"}>
                    LTV {lb.currentLtvPct.toFixed(1)}%
                    {lb.ltvLimitPct != null ? ` / ${lb.ltvLimitPct}%` : ""}
                  </Pill>
                )}
              </div>
              <div {...stylex.props(styles.rowLeft)}>
                <span {...stylex.props(styles.amt)}>{fmtMoney(lb.principalOutstandingMinor, lb.currency)}</span>
                <button
                  type="button"
                  {...stylex.props(styles.btn)}
                  onClick={() => setRepayId(repayId === lb.id ? null : lb.id)}
                >
                  Record repayment
                </button>
              </div>
            </div>
          ))}
          {repayId && (
            <form
              {...stylex.props(styles.inlineForm)}
              data-testid="liability-repay-form"
              onSubmit={(e) => {
                e.preventDefault();
                if ((parseFloat(principalMajor) || 0) > 0) repayMut.mutate(repayId);
              }}
            >
              <input
                {...stylex.props(styles.input)}
                aria-label="Principal repayment"
                inputMode="decimal"
                placeholder="Principal (e.g. 5000)"
                value={principalMajor}
                onChange={(e) => setPrincipalMajor(e.target.value)}
              />
              <input
                {...stylex.props(styles.input)}
                aria-label="Interest payment"
                inputMode="decimal"
                placeholder="Interest"
                value={interestMajor}
                onChange={(e) => setInterestMajor(e.target.value)}
              />
              <button type="submit" {...stylex.props(styles.btn, styles.accentBtn)} disabled={repayMut.isPending}>
                {repayMut.isPending ? "Recording…" : "Confirm repayment"}
              </button>
            </form>
          )}
        </div>
      )}
    </Card>
  );
}
