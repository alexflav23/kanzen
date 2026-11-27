import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import * as wealthApi from "../../services/wealth";
import type { Entity, Security } from "../../services/wealth";

const styles = stylex.create({
  overlay: { position: "fixed", inset: 0, backgroundColor: "rgba(0,0,0,0.45)", display: "grid", placeItems: "center", zIndex: 55 },
  modal: { width: "460px", maxWidth: "92vw", backgroundColor: colors.bgElev, borderRadius: radius.lg, border: `1px solid ${colors.line}`, padding: "24px" },
  title: { fontSize: "18px", fontWeight: 600, marginBottom: "14px", color: colors.ink },
  seg: { display: "inline-flex", gap: "2px", padding: "3px", borderRadius: radius.md, backgroundColor: colors.bgSunken, marginBottom: "16px" },
  segBtn: { padding: "6px 14px", borderRadius: radius.sm, border: 0, background: "transparent", color: colors.ink3, cursor: "pointer", fontSize: "13px", fontWeight: 500 },
  segOn: { backgroundColor: colors.bgElev, color: colors.ink },
  field: { display: "block", marginBottom: "12px" },
  two: { display: "grid", gridTemplateColumns: "1fr 1fr", gap: "10px" },
  label: { display: "block", fontSize: "12px", color: colors.ink3, marginBottom: "5px" },
  control: { width: "100%", padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13px", boxSizing: "border-box" },
  err: { color: colors.danger, fontSize: "12.5px", marginBottom: "8px" },
  actions: { display: "flex", justifyContent: "flex-end", gap: "8px", marginTop: "16px" },
  ghost: { padding: "8px 14px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "13px" },
  primary: { padding: "8px 14px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px", fontWeight: 500 },
});

const toMinor = (v: string) => Math.round((parseFloat(v) || 0) * 100);

export function CorporateActionsAndDividendsModal({
  entities,
  defaultEntity,
  securities,
  token,
  onClose,
}: {
  entities: Entity[];
  defaultEntity: string | null;
  securities: Security[];
  token: string | null;
  onClose: () => void;
}) {
  const qc = useQueryClient();
  const [mode, setMode] = useState<"dividend" | "corporate_action">("dividend");
  const [entityId, setEntityId] = useState(defaultEntity ?? entities[0]?.id ?? "");
  const [securityId, setSecurityId] = useState(securities[0]?.id ?? "");

  // Dividend fields
  const [divKind, setDivKind] = useState("cash_dividend");
  const [grossMajor, setGrossMajor] = useState("");
  const [whtMajor, setWhtMajor] = useState("0");
  const [dripQty, setDripQty] = useState("");
  const [paidOn, setPaidOn] = useState("");

  // Corporate action fields
  const [actionType, setActionType] = useState("stock_split");
  const [ratioNum, setRatioNum] = useState("2");
  const [ratioDen, setRatioDen] = useState("1");
  const [cashMajor, setCashMajor] = useState("0");
  const [targetSecId, setTargetSecId] = useState(securities[1]?.id ?? securities[0]?.id ?? "");
  const [allocPct, setAllocPct] = useState("20");
  const [effectiveDate, setEffectiveDate] = useState("");

  const invalidateAll = () => {
    qc.invalidateQueries({ queryKey: ["wealth"] });
    qc.invalidateQueries({ queryKey: ["tax"] });
  };

  const divMut = useMutation({
    mutationFn: () =>
      wealthApi.recordDistribution(
        {
          entityId,
          securityId,
          kind: divKind,
          grossAmountMinor: toMinor(grossMajor),
          withholdingTaxMinor: toMinor(whtMajor),
          reinvestedQuantity: divKind === "reinvested_dividend" ? parseFloat(dripQty) || null : null,
          paidOn: paidOn || null,
        },
        token,
      ),
    onSuccess: () => {
      invalidateAll();
      onClose();
    },
  });

  const caMut = useMutation({
    mutationFn: () =>
      wealthApi.applyCorporateAction(
        {
          entityId,
          securityId,
          targetSecurityId: actionType === "spin_off" ? targetSecId || null : null,
          actionType,
          effectiveDate: effectiveDate || null,
          ratioNumerator: parseFloat(ratioNum) || 1,
          ratioDenominator: parseFloat(ratioDen) || 1,
          cashAmountMinor: toMinor(cashMajor),
          basisAllocationPct: actionType === "spin_off" ? parseFloat(allocPct) || 20 : null,
        },
        token,
      ),
    onSuccess: () => {
      invalidateAll();
      onClose();
    },
  });

  const validDiv =
    Boolean(entityId && securityId) &&
    toMinor(grossMajor) > 0 &&
    (divKind !== "reinvested_dividend" || (parseFloat(dripQty) || 0) > 0);
  const validCa =
    Boolean(entityId && securityId) &&
    (parseFloat(ratioNum) || 0) > 0 &&
    (parseFloat(ratioDen) || 0) > 0;

  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" onClick={onClose}>
      <form
        {...stylex.props(styles.modal)}
        data-testid="dividend-corp-action-modal"
        onClick={(e) => e.stopPropagation()}
        onSubmit={(e) => {
          e.preventDefault();
          if (mode === "dividend" && validDiv) divMut.mutate();
          if (mode === "corporate_action" && validCa) caMut.mutate();
        }}
      >
        <div {...stylex.props(styles.title)}>Dividends &amp; corporate actions</div>
        <div {...stylex.props(styles.seg)} role="tablist" aria-label="Action type">
          <button
            type="button"
            role="tab"
            aria-selected={mode === "dividend"}
            {...stylex.props(styles.segBtn, mode === "dividend" && styles.segOn)}
            onClick={() => setMode("dividend")}
          >
            Dividend / DRIP
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={mode === "corporate_action"}
            {...stylex.props(styles.segBtn, mode === "corporate_action" && styles.segOn)}
            onClick={() => setMode("corporate_action")}
          >
            Corporate action
          </button>
        </div>

        <div {...stylex.props(styles.two)}>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>Entity</span>
            <select {...stylex.props(styles.control)} aria-label="Distribution entity" value={entityId} onChange={(e) => setEntityId(e.target.value)}>
              {entities.map((en) => (
                <option key={en.id} value={en.id}>{en.name}</option>
              ))}
            </select>
          </label>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>Security</span>
            <select {...stylex.props(styles.control)} aria-label="Distribution security" value={securityId} onChange={(e) => setSecurityId(e.target.value)}>
              {securities.map((s) => (
                <option key={s.id} value={s.id}>{s.symbol} — {s.name}</option>
              ))}
            </select>
          </label>
        </div>

        {mode === "dividend" ? (
          <>
            <div {...stylex.props(styles.two)}>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Distribution kind</span>
                <select {...stylex.props(styles.control)} aria-label="Distribution kind" value={divKind} onChange={(e) => setDivKind(e.target.value)}>
                  <option value="cash_dividend">Cash dividend</option>
                  <option value="reinvested_dividend">Reinvested dividend (DRIP)</option>
                  <option value="return_of_capital">Return of capital</option>
                  <option value="interest">Interest distribution</option>
                </select>
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Paid date</span>
                <input {...stylex.props(styles.control)} aria-label="Paid date" type="date" value={paidOn} onChange={(e) => setPaidOn(e.target.value)} />
              </label>
            </div>
            <div {...stylex.props(styles.two)}>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Gross amount</span>
                <input {...stylex.props(styles.control)} aria-label="Gross amount" inputMode="decimal" value={grossMajor} onChange={(e) => setGrossMajor(e.target.value)} placeholder="1250.00" />
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Withholding tax</span>
                <input {...stylex.props(styles.control)} aria-label="Withholding tax" inputMode="decimal" value={whtMajor} onChange={(e) => setWhtMajor(e.target.value)} placeholder="0.00" />
              </label>
            </div>
            {divKind === "reinvested_dividend" && (
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Reinvested shares (opens FIFO lot)</span>
                <input {...stylex.props(styles.control)} aria-label="Reinvested shares" inputMode="decimal" value={dripQty} onChange={(e) => setDripQty(e.target.value)} placeholder="12.5" />
              </label>
            )}
            {divMut.isError && <div {...stylex.props(styles.err)} role="alert">{(divMut.error as Error).message}</div>}
            <div {...stylex.props(styles.actions)}>
              <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>Cancel</button>
              <button type="submit" {...stylex.props(styles.primary)} disabled={!validDiv || divMut.isPending}>
                {divMut.isPending ? "Recording…" : "Record distribution"}
              </button>
            </div>
          </>
        ) : (
          <>
            <div {...stylex.props(styles.two)}>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Corporate action</span>
                <select {...stylex.props(styles.control)} aria-label="Corporate action type" value={actionType} onChange={(e) => setActionType(e.target.value)}>
                  <option value="stock_split">Stock split</option>
                  <option value="reverse_split">Reverse split</option>
                  <option value="return_of_capital">Return of capital</option>
                  <option value="spin_off">Spin-off</option>
                </select>
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Effective date</span>
                <input {...stylex.props(styles.control)} aria-label="Action effective date" type="date" value={effectiveDate} onChange={(e) => setEffectiveDate(e.target.value)} />
              </label>
            </div>
            <div {...stylex.props(styles.two)}>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>New shares (numerator)</span>
                <input {...stylex.props(styles.control)} aria-label="Ratio numerator" inputMode="decimal" value={ratioNum} onChange={(e) => setRatioNum(e.target.value)} />
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Per old shares (denominator)</span>
                <input {...stylex.props(styles.control)} aria-label="Ratio denominator" inputMode="decimal" value={ratioDen} onChange={(e) => setRatioDen(e.target.value)} />
              </label>
            </div>
            {actionType === "return_of_capital" && (
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Total capital returned (reduces FIFO lot basis)</span>
                <input {...stylex.props(styles.control)} aria-label="Capital returned" inputMode="decimal" value={cashMajor} onChange={(e) => setCashMajor(e.target.value)} />
              </label>
            )}
            {actionType === "spin_off" && (
              <div {...stylex.props(styles.two)}>
                <label {...stylex.props(styles.field)}>
                  <span {...stylex.props(styles.label)}>Target spin-off security</span>
                  <select {...stylex.props(styles.control)} aria-label="Target security" value={targetSecId} onChange={(e) => setTargetSecId(e.target.value)}>
                    {securities.map((s) => (
                      <option key={s.id} value={s.id}>{s.symbol} — {s.name}</option>
                    ))}
                  </select>
                </label>
                <label {...stylex.props(styles.field)}>
                  <span {...stylex.props(styles.label)}>Basis allocation (%)</span>
                  <input {...stylex.props(styles.control)} aria-label="Basis allocation pct" inputMode="decimal" value={allocPct} onChange={(e) => setAllocPct(e.target.value)} />
                </label>
              </div>
            )}
            {caMut.isError && <div {...stylex.props(styles.err)} role="alert">{(caMut.error as Error).message}</div>}
            <div {...stylex.props(styles.actions)}>
              <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>Cancel</button>
              <button type="submit" {...stylex.props(styles.primary)} disabled={!validCa || caMut.isPending}>
                {caMut.isPending ? "Applying…" : "Apply to FIFO lots"}
              </button>
            </div>
          </>
        )}
      </form>
    </div>
  );
}
