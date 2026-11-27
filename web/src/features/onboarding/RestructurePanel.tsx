import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Card, CardHeader, CardTitle } from "../../components/Card";
import { Pill } from "../../components/Pill";
import { useAuth } from "../../state/AuthContext";
import { listAssets } from "../../services/assets";
import { listGroups } from "../../services/groups";
import {
  regroupAssets,
  convertAsset,
  reallocateAssets,
  listRestructureOps,
  reverseRestructure,
} from "../../services/restructure";

const styles = stylex.create({
  card: { marginBottom: "20px" },
  tabs: { display: "flex", gap: "8px", marginBottom: "14px", flexWrap: "wrap" },
  tab: { padding: "6px 12px", borderRadius: radius.pill, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, fontSize: "12.5px", cursor: "pointer", fontWeight: 500 },
  tabActive: { borderColor: colors.accent, backgroundColor: colors.accentSoft, color: colors.accent, fontWeight: 600 },
  grid: { display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(200px, 1fr))", gap: "12px", marginBottom: "12px" },
  fieldGroup: { display: "flex", flexDirection: "column", gap: "4px" },
  label: { fontSize: "12px", color: colors.ink3, fontWeight: 500 },
  input: { padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13px" },
  select: { padding: "8px 9px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, fontSize: "13px", cursor: "pointer" },
  btn: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "8px 14px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px", fontWeight: 600 },
  btnSecondary: { padding: "5px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "12px" },
  disabled: { opacity: 0.5, cursor: "not-allowed" },
  checkRow: { display: "flex", alignItems: "center", gap: "8px", fontSize: "13px", color: colors.ink2, marginBottom: "12px" },
  assetChecklist: { display: "flex", flexWrap: "wrap", gap: "8px", marginBottom: "12px" },
  assetCheckItem: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "5px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgSunken, fontSize: "12.5px", color: colors.ink },
  allocRow: { display: "flex", alignItems: "center", gap: "10px", padding: "8px 0", borderTop: `1px solid ${colors.line}`, flexWrap: "wrap" },
  grow: { flex: 1, minWidth: 0 },
  conservedOk: { fontSize: "12.5px", color: colors.positive, fontWeight: 600, marginBottom: "10px" },
  conservedBad: { fontSize: "12.5px", color: colors.danger, fontWeight: 600, marginBottom: "10px" },
  notice: { marginTop: "10px", fontSize: "12.5px", color: colors.positive },
  err: { marginTop: "10px", fontSize: "12.5px", color: colors.danger },
  opRow: { display: "flex", alignItems: "center", gap: "10px", padding: "8px 4px", borderTop: `1px solid ${colors.line}`, flexWrap: "wrap" },
});

export function RestructurePanel() {
  const { token } = useAuth();
  const qc = useQueryClient();
  const [opTab, setOpTab] = useState<"regroup" | "convert" | "reallocate">("regroup");
  const [feedback, setFeedback] = useState<string | null>(null);

  const assetsQ = useQuery({ queryKey: ["assets-restructure", token], queryFn: () => listAssets(token) });
  const groupsQ = useQuery({ queryKey: ["groups-restructure", token], queryFn: () => listGroups(token) });
  const opsQ = useQuery({ queryKey: ["restructure-ops", token], queryFn: () => listRestructureOps(token) });

  const assets = assetsQ.data ?? [];
  const groups = groupsQ.data ?? [];

  // Regroup state
  const [regroupIds, setRegroupIds] = useState<string[]>([]);
  const [targetGroupId, setTargetGroupId] = useState<string>("");
  const [parentAssetId, setParentAssetId] = useState<string>("");
  const [regroupNote, setRegroupNote] = useState<string>("");
  const [regroupConfirmed, setRegroupConfirmed] = useState(false);

  // Convert state
  const [convertId, setConvertId] = useState<string>("");
  const [convertMode, setConvertMode] = useState<string>("grouped_quantity");
  const [convertQty, setConvertQty] = useState<number>(2);
  const [convertVertical, setConvertVertical] = useState<string>("");
  const [convertConfirmed, setConvertConfirmed] = useState(false);

  // Reallocate state
  const [reallocIds, setReallocIds] = useState<string[]>([]);
  const [reallocMode, setReallocMode] = useState<"proportional" | "explicit">("explicit");
  const [explicitMinor, setExplicitMinor] = useState<Record<string, string>>({});
  const [weights, setWeights] = useState<Record<string, string>>({});
  const [reallocConfirmed, setReallocConfirmed] = useState(false);

  const invAll = () => {
    qc.invalidateQueries({ queryKey: ["assets-restructure"] });
    qc.invalidateQueries({ queryKey: ["restructure-ops"] });
  };

  const regroupMut = useMutation({
    mutationFn: () =>
      regroupAssets(token, {
        assetIds: regroupIds,
        targetGroupId: targetGroupId || null,
        parentAssetId: parentAssetId || null,
        confirmed: true,
        note: regroupNote.trim() || null,
      }),
    onSuccess: (res) => {
      setFeedback(`Regrouped ${res.assetIds.length} asset(s) (op ${res.opId.slice(0, 8)}).`);
      setRegroupConfirmed(false);
      invAll();
    },
  });

  const effectiveConvertId = convertId || assets[0]?.id || "";
  const selectedConvertAsset = assets.find((a) => a.id === effectiveConvertId) ?? null;

  const convertMut = useMutation({
    mutationFn: () =>
      convertAsset(token, {
        assetId: effectiveConvertId,
        targetTrackingMode: convertMode,
        targetQuantity: convertMode === "unique" ? 1 : convertQty,
        targetVertical: convertVertical.trim() || null,
        confirmed: true,
      }),
    onSuccess: (res) => {
      setFeedback(
        `Converted asset to ${res.trackingMode} (qty ${res.quantity}), preserving cost ${res.preservedCostMinor ?? 0} ${res.preservedCurrency ?? ""}.`,
      );
      setConvertConfirmed(false);
      invAll();
    },
  });

  const selectedReallocAssets = assets.filter((a) => reallocIds.includes(a.id));
  const beforeTotalMinor = selectedReallocAssets.reduce((sum, a) => sum + (a.acquisitionCostMinor ?? 0), 0);
  const afterTotalMinor =
    reallocMode === "proportional"
      ? beforeTotalMinor
      : selectedReallocAssets.reduce((sum, a) => sum + (Number(explicitMinor[a.id] ?? 0) || 0), 0);
  const basisConserved = reallocIds.length >= 2 && beforeTotalMinor === afterTotalMinor;

  const reallocMut = useMutation({
    mutationFn: () =>
      reallocateAssets(token, {
        mode: reallocMode,
        confirmed: true,
        allocations: selectedReallocAssets.map((a) =>
          reallocMode === "proportional"
            ? { assetId: a.id, weight: Number(weights[a.id] ?? 1) || 1 }
            : { assetId: a.id, costMinor: Number(explicitMinor[a.id] ?? 0) || 0 },
        ),
      }),
    onSuccess: (res) => {
      setFeedback(`Reallocated ${res.totalMinor} ${res.currency ?? ""} minor units across ${res.allocations.length} assets.`);
      setReallocConfirmed(false);
      invAll();
    },
  });

  const undoMut = useMutation({
    mutationFn: (opId: string) => reverseRestructure(token, opId),
    onSuccess: (res) => {
      setFeedback(`Reversed ${res.kind} operation.`);
      invAll();
    },
  });

  const toggleId = (list: string[], setList: (next: string[]) => void, id: string) => {
    setList(list.includes(id) ? list.filter((x) => x !== id) : [...list, id]);
  };

  const errObj =
    (regroupMut.error as Error | null) ??
    (convertMut.error as Error | null) ??
    (reallocMut.error as Error | null) ??
    (undoMut.error as Error | null);

  return (
    <div data-testid="restructure-panel">
      <Card style={styles.card}>
        <CardHeader>
          <CardTitle>Non-destructive asset restructure</CardTitle>
        </CardHeader>

        <div {...stylex.props(styles.tabs)} role="tablist">
          <button
            type="button"
            role="tab"
            aria-selected={opTab === "regroup"}
            {...stylex.props(styles.tab, opTab === "regroup" && styles.tabActive)}
            onClick={() => setOpTab("regroup")}
          >
            Regroup
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={opTab === "convert"}
            {...stylex.props(styles.tab, opTab === "convert" && styles.tabActive)}
            onClick={() => setOpTab("convert")}
          >
            Convert tracking
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={opTab === "reallocate"}
            {...stylex.props(styles.tab, opTab === "reallocate" && styles.tabActive)}
            onClick={() => setOpTab("reallocate")}
          >
            Reallocate cost basis
          </button>
        </div>

        {opTab === "regroup" && (
          <div data-testid="restructure-regroup-form">
            <div {...stylex.props(styles.label)}>Select assets to regroup</div>
            <div {...stylex.props(styles.assetChecklist)}>
              {assets.map((a) => (
                <label key={a.id} {...stylex.props(styles.assetCheckItem)}>
                  <input
                    type="checkbox"
                    checked={regroupIds.includes(a.id)}
                    onChange={() => toggleId(regroupIds, setRegroupIds, a.id)}
                  />
                  {a.title}
                </label>
              ))}
            </div>
            <div {...stylex.props(styles.grid)}>
              <div {...stylex.props(styles.fieldGroup)}>
                <label {...stylex.props(styles.label)} htmlFor="rg-group">
                  Target asset group
                </label>
                <select
                  id="rg-group"
                  {...stylex.props(styles.select)}
                  value={targetGroupId}
                  onChange={(e) => setTargetGroupId(e.target.value)}
                >
                  <option value="">— none —</option>
                  {groups.map((g) => (
                    <option key={g.id} value={g.id}>
                      {g.name} ({g.kind})
                    </option>
                  ))}
                </select>
              </div>
              <div {...stylex.props(styles.fieldGroup)}>
                <label {...stylex.props(styles.label)} htmlFor="rg-parent">
                  Parent asset (structured set)
                </label>
                <select
                  id="rg-parent"
                  {...stylex.props(styles.select)}
                  value={parentAssetId}
                  onChange={(e) => setParentAssetId(e.target.value)}
                >
                  <option value="">— keep current —</option>
                  {assets
                    .filter((a) => !regroupIds.includes(a.id))
                    .map((a) => (
                      <option key={a.id} value={a.id}>
                        {a.title}
                      </option>
                    ))}
                </select>
              </div>
              <div {...stylex.props(styles.fieldGroup)}>
                <label {...stylex.props(styles.label)} htmlFor="rg-note">
                  Lineage note
                </label>
                <input
                  id="rg-note"
                  {...stylex.props(styles.input)}
                  value={regroupNote}
                  onChange={(e) => setRegroupNote(e.target.value)}
                  placeholder="Optional provenance note"
                />
              </div>
            </div>
            <label {...stylex.props(styles.checkRow)}>
              <input
                type="checkbox"
                checked={regroupConfirmed}
                onChange={(e) => setRegroupConfirmed(e.target.checked)}
              />
              Confirm non-destructive regroup with lineage recording
            </label>
            <button
              type="button"
              {...stylex.props(
                styles.btn,
                (regroupIds.length === 0 || (!targetGroupId && !parentAssetId) || !regroupConfirmed) && styles.disabled,
              )}
              disabled={regroupIds.length === 0 || (!targetGroupId && !parentAssetId) || !regroupConfirmed}
              onClick={() => regroupMut.mutate()}
              data-testid="submit-regroup-btn"
            >
              Execute regroup
            </button>
          </div>
        )}

        {opTab === "convert" && (
          <div data-testid="restructure-convert-form">
            <div {...stylex.props(styles.grid)}>
              <div {...stylex.props(styles.fieldGroup)}>
                <label {...stylex.props(styles.label)} htmlFor="cv-asset">
                  Asset to convert
                </label>
                <select
                  id="cv-asset"
                  {...stylex.props(styles.select)}
                  value={effectiveConvertId}
                  onChange={(e) => setConvertId(e.target.value)}
                >
                  {assets.map((a) => (
                    <option key={a.id} value={a.id}>
                      {a.title} ({a.trackingMode} · qty {a.quantity})
                    </option>
                  ))}
                </select>
              </div>
              <div {...stylex.props(styles.fieldGroup)}>
                <label {...stylex.props(styles.label)} htmlFor="cv-mode">
                  Target tracking mode
                </label>
                <select
                  id="cv-mode"
                  {...stylex.props(styles.select)}
                  value={convertMode}
                  onChange={(e) => setConvertMode(e.target.value)}
                >
                  <option value="unique">unique</option>
                  <option value="grouped_quantity">grouped_quantity</option>
                  <option value="structured_set">structured_set</option>
                </select>
              </div>
              {convertMode !== "unique" && (
                <div {...stylex.props(styles.fieldGroup)}>
                  <label {...stylex.props(styles.label)} htmlFor="cv-qty">
                    Quantity
                  </label>
                  <input
                    id="cv-qty"
                    type="number"
                    min={1}
                    {...stylex.props(styles.input)}
                    value={convertQty}
                    onChange={(e) => setConvertQty(Number(e.target.value) || 1)}
                  />
                </div>
              )}
              <div {...stylex.props(styles.fieldGroup)}>
                <label {...stylex.props(styles.label)} htmlFor="cv-vert">
                  Reclassify vertical (optional)
                </label>
                <input
                  id="cv-vert"
                  {...stylex.props(styles.input)}
                  value={convertVertical}
                  onChange={(e) => setConvertVertical(e.target.value)}
                  placeholder="e.g. watch, art"
                />
              </div>
            </div>
            {selectedConvertAsset && (
              <div {...stylex.props(styles.conservedOk)}>
                Preserved acquisition basis: {selectedConvertAsset.acquisitionCostMinor ?? 0}{" "}
                {selectedConvertAsset.acquisitionCurrency ?? "minor units"}
              </div>
            )}
            <label {...stylex.props(styles.checkRow)}>
              <input
                type="checkbox"
                checked={convertConfirmed}
                onChange={(e) => setConvertConfirmed(e.target.checked)}
              />
              Confirm conversion (cost &amp; currency provenance preserved)
            </label>
            <button
              type="button"
              {...stylex.props(styles.btn, (!effectiveConvertId || !convertConfirmed) && styles.disabled)}
              disabled={!effectiveConvertId || !convertConfirmed}
              onClick={() => convertMut.mutate()}
              data-testid="submit-convert-btn"
            >
              Execute convert
            </button>
          </div>
        )}

        {opTab === "reallocate" && (
          <div data-testid="restructure-reallocate-form">
            <div {...stylex.props(styles.label)}>Select 2+ peer/child assets to reallocate cost basis</div>
            <div {...stylex.props(styles.assetChecklist)}>
              {assets.map((a) => (
                <label key={a.id} {...stylex.props(styles.assetCheckItem)}>
                  <input
                    type="checkbox"
                    checked={reallocIds.includes(a.id)}
                    onChange={() => {
                      const next = reallocIds.includes(a.id)
                        ? reallocIds.filter((x) => x !== a.id)
                        : [...reallocIds, a.id];
                      setReallocIds(next);
                      if (explicitMinor[a.id] === undefined) {
                        setExplicitMinor({ ...explicitMinor, [a.id]: String(a.acquisitionCostMinor ?? 0) });
                      }
                    }}
                  />
                  {a.title} ({a.acquisitionCostMinor ?? 0} {a.acquisitionCurrency ?? ""})
                </label>
              ))}
            </div>

            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.label)} htmlFor="ra-mode">
                Allocation mode
              </label>
              <select
                id="ra-mode"
                {...stylex.props(styles.select)}
                value={reallocMode}
                onChange={(e) => setReallocMode(e.target.value as "proportional" | "explicit")}
              >
                <option value="explicit">Explicit minor units (must sum to exact total)</option>
                <option value="proportional">Proportional weights (exact remainder conservation)</option>
              </select>
            </div>

            {selectedReallocAssets.map((a) => (
              <div key={a.id} {...stylex.props(styles.allocRow)}>
                <span {...stylex.props(styles.grow)}>
                  <strong>{a.title}</strong> (before: {a.acquisitionCostMinor ?? 0})
                </span>
                {reallocMode === "explicit" ? (
                  <input
                    aria-label={`After minor units for ${a.title}`}
                    type="number"
                    min={0}
                    {...stylex.props(styles.input)}
                    value={explicitMinor[a.id] ?? String(a.acquisitionCostMinor ?? 0)}
                    onChange={(e) => setExplicitMinor({ ...explicitMinor, [a.id]: e.target.value })}
                  />
                ) : (
                  <input
                    aria-label={`Weight for ${a.title}`}
                    type="number"
                    min={1}
                    {...stylex.props(styles.input)}
                    value={weights[a.id] ?? "1"}
                    onChange={(e) => setWeights({ ...weights, [a.id]: e.target.value })}
                  />
                )}
              </div>
            ))}

            {selectedReallocAssets.length >= 2 && (
              <div
                {...stylex.props(basisConserved ? styles.conservedOk : styles.conservedBad)}
                data-testid="basis-conservation-indicator"
              >
                Sum before: {beforeTotalMinor} minor · Sum after: {afterTotalMinor} minor{" "}
                {basisConserved ? "(Conserved ✓)" : "(Mismatch — total minor units must match)"}
              </div>
            )}

            <label {...stylex.props(styles.checkRow)}>
              <input
                type="checkbox"
                checked={reallocConfirmed}
                onChange={(e) => setReallocConfirmed(e.target.checked)}
              />
              Confirm minor-unit basis reallocation
            </label>
            <button
              type="button"
              {...stylex.props(styles.btn, (!basisConserved || !reallocConfirmed) && styles.disabled)}
              disabled={!basisConserved || !reallocConfirmed}
              onClick={() => reallocMut.mutate()}
              data-testid="submit-reallocate-btn"
            >
              Execute reallocation
            </button>
          </div>
        )}

        {feedback && <div {...stylex.props(styles.notice)}>{feedback}</div>}
        {errObj && (
          <div {...stylex.props(styles.err)} role="alert">
            {errObj.message}
          </div>
        )}
      </Card>

      {opsQ.data && opsQ.data.length > 0 && (
        <Card style={styles.card}>
          <CardHeader>
            <CardTitle>Restructure lineage &amp; undo</CardTitle>
          </CardHeader>
          {opsQ.data.map((op) => (
            <div key={op.id} {...stylex.props(styles.opRow)} data-testid="restructure-op-row">
              <span {...stylex.props(styles.grow)}>
                <strong>{op.kind}</strong> · {op.performedAt.slice(0, 19)}{" "}
                {op.reversedBy ? <Pill tone="warn">reversed</Pill> : <Pill>active</Pill>}
              </span>
              {op.reversible && !op.reversedBy && !op.kind.startsWith("reverse_") && (
                <button
                  type="button"
                  {...stylex.props(styles.btnSecondary)}
                  onClick={() => undoMut.mutate(op.id)}
                  data-testid={`undo-op-${op.id}`}
                >
                  Undo
                </button>
              )}
            </div>
          ))}
        </Card>
      )}
    </div>
  );
}
