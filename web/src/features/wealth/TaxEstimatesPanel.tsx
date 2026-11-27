import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Card, CardHeader, CardTitle } from "../../components/Card";
import { Pill } from "../../components/Pill";
import { fmtMoney } from "../../data/money";
import * as taxApi from "../../services/tax";

const styles = stylex.create({
  card: { padding: "24px", marginBottom: "20px" },
  controls: { display: "grid", gridTemplateColumns: "repeat(4, 1fr)", gap: "10px", marginBottom: "16px" },
  field: { display: "block" },
  label: { display: "block", fontSize: "11.5px", color: colors.ink3, marginBottom: "5px" },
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
  grid: { display: "grid", gridTemplateColumns: "repeat(3, 1fr)", gap: "12px", marginBottom: "14px" },
  cell: { padding: "12px 14px", borderRadius: radius.md, backgroundColor: colors.bgSunken },
  cellLabel: { fontSize: "11px", color: colors.ink3, textTransform: "uppercase", letterSpacing: "0.05em" },
  cellVal: { fontSize: "19px", fontWeight: 600, color: colors.ink, fontVariantNumeric: "tabular-nums", marginTop: "4px" },
  cellSub: { fontSize: "11.5px", color: colors.ink3, marginTop: "4px" },
  bannerWarn: {
    padding: "14px 16px",
    borderRadius: radius.md,
    backgroundColor: colors.bgSunken,
    border: `1px solid ${colors.line}`,
    color: colors.ink2,
    fontSize: "13px",
  },
  disclaimer: { fontSize: "12px", color: colors.ink3, marginTop: "12px" },
  headMeta: { display: "flex", gap: "8px", marginLeft: "auto", alignItems: "center", flexWrap: "wrap" },
});

const gbp = (minor: number) => fmtMoney(minor, "GBP");
const toMinor = (major: string) => Math.round((parseFloat(major) || 0) * 100);

export function TaxEstimatesPanel({
  token,
  entity,
}: {
  token: string | null;
  entity: string | null;
}) {
  const [taxYear, setTaxYear] = useState("2025-26");
  const [jurisdiction, setJurisdiction] = useState("uk");
  const [salaryMajor, setSalaryMajor] = useState("60000");
  const [selfEmpMajor, setSelfEmpMajor] = useState("0");

  const hasTax = typeof taxApi.getComprehensiveTaxEstimate === "function";
  const estQ = useQuery({
    queryKey: [
      "tax",
      "comprehensive",
      token,
      taxYear,
      jurisdiction,
      entity,
      salaryMajor,
      selfEmpMajor,
    ],
    queryFn: () =>
      taxApi.getComprehensiveTaxEstimate(token, {
        taxYear,
        jurisdiction,
        entityId: entity,
        employmentIncomeMinor: toMinor(salaryMajor),
        selfEmploymentIncomeMinor: toMinor(selfEmpMajor),
      }),
    enabled: hasTax,
    retry: false,
  });

  if (!hasTax) return null;
  const d = estQ.data;

  return (
    <Card style={styles.card}>
      <CardHeader>
        <CardTitle>UK tax estimates (Income · Dividend · NI · CGT · Corp Tax)</CardTitle>
        <div {...stylex.props(styles.headMeta)}>
          {d?.rulesetVersion && <Pill tone="accent">{d.rulesetVersion}</Pill>}
          <Pill>Estimate only — never filed</Pill>
        </div>
      </CardHeader>

      <div {...stylex.props(styles.controls)} data-testid="tax-estimates-panel">
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.label)}>UK tax year</span>
          <select
            {...stylex.props(styles.control)}
            aria-label="UK tax year"
            value={taxYear}
            onChange={(e) => setTaxYear(e.target.value)}
          >
            <option value="2024-25">2024-25 (6 Apr 2024 – 5 Apr 2025)</option>
            <option value="2025-26">2025-26 (6 Apr 2025 – 5 Apr 2026)</option>
            <option value="2026-27">2026-27 (6 Apr 2026 – 5 Apr 2027)</option>
          </select>
        </label>
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.label)}>Jurisdiction</span>
          <select
            {...stylex.props(styles.control)}
            aria-label="Tax jurisdiction"
            value={jurisdiction}
            onChange={(e) => setJurisdiction(e.target.value)}
          >
            <option value="uk">United Kingdom (HMRC)</option>
            <option value="sg">Singapore (Unsupported)</option>
            <option value="us">United States (Unsupported)</option>
          </select>
        </label>
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.label)}>Employment salary (£)</span>
          <input
            {...stylex.props(styles.control)}
            aria-label="Employment salary"
            inputMode="decimal"
            value={salaryMajor}
            onChange={(e) => setSalaryMajor(e.target.value)}
          />
        </label>
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.label)}>Self-employment profits (£)</span>
          <input
            {...stylex.props(styles.control)}
            aria-label="Self-employment profits"
            inputMode="decimal"
            value={selfEmpMajor}
            onChange={(e) => setSelfEmpMajor(e.target.value)}
          />
        </label>
      </div>

      {!d ? null : d.status === "incomplete_or_unsupported" ? (
        <div {...stylex.props(styles.bannerWarn)} data-testid="tax-incomplete-banner">
          <strong>Incomplete or unsupported jurisdiction/inputs:</strong>{" "}
          {d.missingOrUnsupportedReasons.join(" ")}
        </div>
      ) : (
        <>
          <div {...stylex.props(styles.grid)}>
            <div {...stylex.props(styles.cell)}>
              <div {...stylex.props(styles.cellLabel)}>Income tax</div>
              <div {...stylex.props(styles.cellVal)} data-testid="tax-income-val">
                {gbp(d.incomeTax?.totalIncomeTaxMinor ?? 0)}
              </div>
              <div {...stylex.props(styles.cellSub)}>
                PA: {gbp(d.incomeTax?.effectivePersonalAllowanceMinor ?? 0)}
                {(d.incomeTax?.personalAllowanceTaperedMinor ?? 0) > 0
                  ? ` (tapered −${gbp(d.incomeTax?.personalAllowanceTaperedMinor ?? 0)})`
                  : ""}
              </div>
            </div>
            <div {...stylex.props(styles.cell)}>
              <div {...stylex.props(styles.cellLabel)}>Dividend tax</div>
              <div {...stylex.props(styles.cellVal)} data-testid="tax-dividend-val">
                {gbp(d.dividendTax?.totalDividendTaxMinor ?? 0)}
              </div>
              <div {...stylex.props(styles.cellSub)}>
                Portfolio divs: {gbp(d.dividendTax?.fromPortfolioDistributionsMinor ?? 0)}
              </div>
            </div>
            <div {...stylex.props(styles.cell)}>
              <div {...stylex.props(styles.cellLabel)}>National Insurance</div>
              <div {...stylex.props(styles.cellVal)} data-testid="tax-ni-val">
                {gbp(d.nationalInsurance?.totalNiMinor ?? 0)}
              </div>
              <div {...stylex.props(styles.cellSub)}>
                C1 {gbp(d.nationalInsurance?.class1Minor ?? 0)} · C4 {gbp(d.nationalInsurance?.class4Minor ?? 0)}
              </div>
            </div>
            <div {...stylex.props(styles.cell)}>
              <div {...stylex.props(styles.cellLabel)}>Capital Gains Tax (FIFO)</div>
              <div {...stylex.props(styles.cellVal)} data-testid="tax-cgt-val">
                {gbp(d.capitalGainsTax?.totalCgtMinor ?? 0)}
              </div>
              <div {...stylex.props(styles.cellSub)}>
                {d.capitalGainsTax?.disposalCount ?? 0} disposal(s) · net gain{" "}
                {gbp(d.capitalGainsTax?.netGainsBeforeExemptionMinor ?? 0)}
              </div>
            </div>
            <div {...stylex.props(styles.cell)}>
              <div {...stylex.props(styles.cellLabel)}>UK Corporation Tax</div>
              <div {...stylex.props(styles.cellVal)} data-testid="tax-corp-val">
                {gbp(d.corporationTax?.totalCorporationTaxMinor ?? 0)}
              </div>
              <div {...stylex.props(styles.cellSub)}>
                {d.corporationTax?.rateRegime === "marginal_relief"
                  ? `Marginal relief −${gbp(d.corporationTax.marginalReliefMinor)} (${d.corporationTax.effectiveRatePct}%)`
                  : `Regime: ${d.corporationTax?.rateRegime ?? "none"}`}
              </div>
            </div>
            <div {...stylex.props(styles.cell)}>
              <div {...stylex.props(styles.cellLabel)}>Total estimated tax &amp; NI</div>
              <div {...stylex.props(styles.cellVal)} data-testid="tax-total-val">
                {gbp(d.totalEstimatedLiabilityMinor)}
              </div>
              <div {...stylex.props(styles.cellSub)}>{d.roundingPolicy}</div>
            </div>
          </div>
          <div {...stylex.props(styles.disclaimer)}>{d.disclaimer}</div>
        </>
      )}
    </Card>
  );
}
