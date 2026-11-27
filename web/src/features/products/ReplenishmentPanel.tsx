import * as stylex from "@stylexjs/stylex";
import { useState, type ReactNode } from "react";
import { Link, useInRouterContext } from "react-router-dom";
import { colors, radius } from "../../styles/tokens.stylex";
import { Card, CardHeader, CardTitle, CardRow } from "../../components/Card";
import { Pill } from "../../components/Pill";
import { Check, External, Refresh, Sparkle, X } from "../../components/icons";
import type { ReplenishmentSuggestion, ReviewSuggestionInput } from "../../services/products";

const styles = stylex.create({
  section: { marginBottom: "20px" },
  headerRight: { display: "flex", alignItems: "center", gap: "8px", flexWrap: "wrap" },
  seg: { display: "inline-flex", borderRadius: radius.sm, border: `1px solid ${colors.line}`, overflow: "hidden" },
  segBtn: {
    padding: "5px 10px",
    border: 0,
    borderLeft: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink3,
    cursor: "pointer",
    fontSize: "12px",
  },
  segFirst: { borderLeft: 0 },
  segActive: { backgroundColor: colors.accent, color: colors.accentInk },
  scanBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "6px",
    padding: "6px 12px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.lineStrong}`,
    backgroundColor: colors.bgElev,
    color: colors.ink,
    cursor: "pointer",
    fontSize: "12.5px",
    fontWeight: 500,
  },
  empty: { padding: "18px 20px", fontSize: "13px", color: colors.ink3 },
  rowWrap: { display: "flex", flexDirection: "column", gap: "8px", width: "100%" },
  topLine: { display: "flex", alignItems: "flex-start", justifyContent: "space-between", gap: "12px", flexWrap: "wrap" },
  prodBtn: {
    border: 0,
    padding: 0,
    backgroundColor: "transparent",
    color: colors.ink,
    fontWeight: 600,
    fontSize: "14px",
    cursor: "pointer",
    textAlign: "left",
  },
  meta: { fontSize: "12px", color: colors.ink3, marginTop: "3px" },
  badges: { display: "flex", alignItems: "center", gap: "6px", flexWrap: "wrap" },
  evidenceBox: {
    padding: "8px 10px",
    borderRadius: radius.sm,
    backgroundColor: colors.bgSunken,
    fontSize: "12px",
    color: colors.ink2,
    display: "flex",
    flexDirection: "column",
    gap: "4px",
  },
  evidenceSub: { color: colors.ink3, fontSize: "11.5px" },
  actionsRow: { display: "flex", alignItems: "center", gap: "8px", flexWrap: "wrap" },
  acceptBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "5px",
    padding: "5px 10px",
    borderRadius: radius.sm,
    border: 0,
    backgroundColor: colors.positive,
    color: colors.accentInk,
    cursor: "pointer",
    fontSize: "12px",
    fontWeight: 500,
  },
  ghostBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "5px",
    padding: "5px 10px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.lineStrong}`,
    backgroundColor: colors.bgElev,
    color: colors.ink2,
    cursor: "pointer",
    fontSize: "12px",
  },
  correctRow: { display: "inline-flex", alignItems: "center", gap: "6px" },
  smallInput: {
    width: "76px",
    padding: "4px 8px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.lineStrong}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "12px",
  },
  navLink: {
    display: "inline-flex",
    alignItems: "center",
    gap: "4px",
    fontSize: "12px",
    color: colors.accent,
    textDecoration: "none",
    fontWeight: 500,
  },
});

function SafeNavLink({ to, children, testId }: { to: string; children: ReactNode; testId?: string }) {
  const inRouter = useInRouterContext();
  if (inRouter) {
    return (
      <Link to={to} {...stylex.props(styles.navLink)} data-testid={testId}>
        {children}
      </Link>
    );
  }
  return (
    <a href={to} {...stylex.props(styles.navLink)} data-testid={testId}>
      {children}
    </a>
  );
}

const STATUS_TABS = [
  { value: "pending", label: "Pending" },
  { value: "deferred", label: "Deferred" },
  { value: "accepted", label: "Accepted" },
  { value: "dismissed", label: "Dismissed" },
] as const;

function confidenceLabel(c: number): { text: string; tone: "default" | "warn" | "danger" } {
  const pct = Math.round(c * 100);
  if (c >= 0.7) return { text: `${pct}% confidence`, tone: "default" };
  if (c >= 0.4) return { text: `${pct}% confidence`, tone: "warn" };
  return { text: `${pct}% low confidence`, tone: "danger" };
}

type Props = {
  suggestions: ReplenishmentSuggestion[];
  statusFilter: string;
  onStatusFilterChange: (next: string) => void;
  canManage: boolean;
  isScanning: boolean;
  isReviewing: boolean;
  onRunScan: () => void;
  onReview: (id: string, input: ReviewSuggestionInput) => void;
  onInspectProduct: (productId: string) => void;
};

export function ReplenishmentPanel({
  suggestions,
  statusFilter,
  onStatusFilterChange,
  canManage,
  isScanning,
  isReviewing,
  onRunScan,
  onReview,
  onInspectProduct,
}: Props) {
  const [correctingId, setCorrectingId] = useState<string | null>(null);
  const [overrideDays, setOverrideDays] = useState<string>("");

  const submitCorrection = (id: string) => {
    const parsed = Number(overrideDays);
    if (!Number.isFinite(parsed) || parsed <= 0) return;
    onReview(id, { action: "correct", overrideCadenceDays: parsed });
    setCorrectingId(null);
    setOverrideDays("");
  };

  const deferDatePlus7 = () => {
    const d = new Date();
    d.setDate(d.getDate() + 7);
    return d.toISOString().slice(0, 10);
  };

  return (
    <div {...stylex.props(styles.section)} data-testid="replenishment-panel">
      <Card>
        <CardHeader>
          <CardTitle>
            <Sparkle size={14} /> Predictive replenishment · {suggestions.length}
          </CardTitle>
          <div {...stylex.props(styles.headerRight)}>
            <div {...stylex.props(styles.seg)} role="group" aria-label="Filter replenishment suggestions">
              {STATUS_TABS.map((t, idx) => (
                <button
                  key={t.value}
                  type="button"
                  aria-pressed={statusFilter === t.value}
                  {...stylex.props(
                    styles.segBtn,
                    idx === 0 && styles.segFirst,
                    statusFilter === t.value && styles.segActive,
                  )}
                  onClick={() => onStatusFilterChange(t.value)}
                >
                  {t.label}
                </button>
              ))}
            </div>
            {canManage && (
              <button
                type="button"
                {...stylex.props(styles.scanBtn)}
                disabled={isScanning}
                onClick={onRunScan}
                data-testid="run-replenishment-scan"
              >
                <Refresh size={13} /> {isScanning ? "Scanning…" : "Run due scan"}
              </button>
            )}
          </div>
        </CardHeader>

        {suggestions.length === 0 ? (
          <div {...stylex.props(styles.empty)}>
            No {statusFilter} replenishment suggestions. Run a due scan to evaluate persisted purchase history — items
            are always proposed for human review, never ordered automatically.
          </div>
        ) : (
          suggestions.map((s) => {
            const conf = confidenceLabel(s.confidence);
            const ev = s.evidence;
            return (
              <CardRow key={s.id}>
                <div {...stylex.props(styles.rowWrap)} data-testid={`suggestion-row-${s.id}`}>
                  <div {...stylex.props(styles.topLine)}>
                    <div>
                      <button
                        type="button"
                        {...stylex.props(styles.prodBtn)}
                        onClick={() => onInspectProduct(s.productId)}
                      >
                        {s.productName}
                      </button>
                      <div {...stylex.props(styles.meta)}>
                        {[
                          s.propertyName,
                          s.locationName,
                          s.preferredVendorName,
                          s.cadenceDays != null ? `Every ${s.cadenceDays}d` : null,
                          s.predictedDueOn ? `Due ${s.predictedDueOn}` : null,
                        ]
                          .filter(Boolean)
                          .join(" · ")}
                      </div>
                    </div>
                    <div {...stylex.props(styles.badges)}>
                      <Pill tone={conf.tone}>{conf.text}</Pill>
                      {ev.regime && <Pill>{ev.regime.replace(/_/g, " ")}</Pill>}
                      {s.status === "deferred" && s.deferredUntil && (
                        <Pill tone="warn">Snoozed until {s.deferredUntil}</Pill>
                      )}
                      {s.status === "accepted" && (
                        <SafeNavLink to="/lists" testId={`suggestion-list-link-${s.id}`}>
                          On {s.targetListName ?? "Shopping list"} <External size={11} />
                        </SafeNavLink>
                      )}
                    </div>
                  </div>

                  <div {...stylex.props(styles.evidenceBox)} data-testid={`suggestion-evidence-${s.id}`}>
                    <div>
                      {ev.explanation ?? "Derived from tenant purchase history."}
                    </div>
                    <div {...stylex.props(styles.evidenceSub)}>
                      {[
                        ev.sampleSize != null ? `${ev.sampleSize} purchases` : null,
                        ev.lastPurchasedOn ? `Last bought ${ev.lastPurchasedOn}` : null,
                        ev.observedIntervalsDays && ev.observedIntervalsDays.length > 0
                          ? `Intervals: ${ev.observedIntervalsDays.join("d, ")}d`
                          : null,
                        ev.outlierNote,
                        ev.seasonalNote,
                      ]
                        .filter(Boolean)
                        .join(" · ")}
                    </div>
                  </div>

                  {canManage && s.status !== "accepted" && (
                    <div {...stylex.props(styles.actionsRow)}>
                      <button
                        type="button"
                        {...stylex.props(styles.acceptBtn)}
                        disabled={isReviewing}
                        onClick={() => onReview(s.id, { action: "accept" })}
                        data-testid={`accept-suggestion-${s.id}`}
                      >
                        <Check size={12} /> Accept to list
                      </button>
                      <button
                        type="button"
                        {...stylex.props(styles.ghostBtn)}
                        disabled={isReviewing}
                        onClick={() => onReview(s.id, { action: "defer", deferredUntil: deferDatePlus7() })}
                        data-testid={`defer-suggestion-${s.id}`}
                      >
                        Defer 7d
                      </button>
                      <button
                        type="button"
                        {...stylex.props(styles.ghostBtn)}
                        disabled={isReviewing}
                        onClick={() => onReview(s.id, { action: "dismiss" })}
                        data-testid={`dismiss-suggestion-${s.id}`}
                      >
                        <X size={12} /> Dismiss
                      </button>

                      {correctingId === s.id ? (
                        <div {...stylex.props(styles.correctRow)}>
                          <input
                            type="number"
                            min={1}
                            aria-label="Override cadence days"
                            placeholder="Days"
                            value={overrideDays}
                            onChange={(e) => setOverrideDays(e.target.value)}
                            {...stylex.props(styles.smallInput)}
                          />
                          <button
                            type="button"
                            {...stylex.props(styles.ghostBtn)}
                            disabled={!overrideDays.trim() || isReviewing}
                            onClick={() => submitCorrection(s.id)}
                            data-testid={`save-cadence-${s.id}`}
                          >
                            Save cadence
                          </button>
                        </div>
                      ) : (
                        <button
                          type="button"
                          {...stylex.props(styles.ghostBtn)}
                          onClick={() => {
                            setCorrectingId(s.id);
                            setOverrideDays(s.cadenceDays != null ? String(s.cadenceDays) : "14");
                          }}
                          data-testid={`correct-suggestion-${s.id}`}
                        >
                          Correct cadence
                        </button>
                      )}
                    </div>
                  )}
                </div>
              </CardRow>
            );
          })
        )}
      </Card>
    </div>
  );
}
