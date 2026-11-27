import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { Card, CardHeader, CardTitle } from "../components/Card";
import { Pill } from "../components/Pill";
import { Plus } from "../components/icons";
import * as wealthApi from "../services/wealth";
import { createEntity, listEntities, updateEntity, type BeneficialOwnershipEntry, type Entity } from "../services/wealth";
import { listCurrencies } from "../services/fx";
import { useAuth } from "../state/AuthContext";
import { Loading, EmptyState, ErrorState } from "../components/states";

const KINDS = ["individual", "trust", "company", "spv", "foundation", "partnership"];

const styles = stylex.create({
  page: { maxWidth: "920px" },
  back: { display: "inline-flex", alignItems: "center", gap: "6px", border: 0, background: "transparent", color: colors.ink3, cursor: "pointer", fontSize: "13px", marginBottom: "16px" },
  header: { display: "flex", alignItems: "flex-end", justifyContent: "space-between", marginBottom: "20px" },
  eyebrow: { fontSize: "11px", letterSpacing: "0.08em", textTransform: "uppercase", color: colors.ink3, fontWeight: 600, marginBottom: "8px" },
  title: { fontSize: "30px", fontWeight: 600, letterSpacing: "-0.02em", color: colors.ink },
  desc: { color: colors.ink3, marginTop: "6px", fontSize: "14px" },
  btn: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "8px 14px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px", fontWeight: 500 },
  row: { display: "flex", alignItems: "center", gap: "12px", padding: "13px 18px", borderBottom: `1px solid ${colors.line}` },
  indent: (d: number) => ({ paddingLeft: `${18 + d * 26}px` }),
  branch: { color: colors.ink4, fontSize: "12px", flexShrink: 0 },
  grow: { flex: 1, minWidth: 0 },
  name: { fontWeight: 500, color: colors.ink },
  meta: { fontSize: "12.5px", color: colors.ink3, marginTop: "2px", textTransform: "capitalize" },
  edit: { padding: "5px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "12.5px" },
  overlay: { position: "fixed", inset: 0, backgroundColor: "rgba(0,0,0,0.4)", display: "grid", placeItems: "center", zIndex: 50 },
  modal: { width: "460px", backgroundColor: colors.bgElev, borderRadius: radius.lg, border: `1px solid ${colors.line}`, padding: "26px" },
  modalTitle: { fontSize: "18px", fontWeight: 600, marginBottom: "18px", color: colors.ink },
  field: { display: "block", marginBottom: "14px" },
  two: { display: "grid", gridTemplateColumns: "1fr 1fr", gap: "12px" },
  label: { display: "block", fontSize: "12px", color: colors.ink3, marginBottom: "6px" },
  control: { width: "100%", padding: "9px 11px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13.5px", boxSizing: "border-box" },
  hint: { fontSize: "11.5px", color: colors.ink4, marginTop: "5px" },
  errText: { color: colors.danger, fontSize: "12.5px", marginBottom: "8px" },
  actions: { display: "flex", justifyContent: "flex-end", gap: "10px", marginTop: "20px" },
  ghost: { padding: "8px 14px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "13px" },
  spacer: { height: "20px" },
  lockForm: { display: "flex", alignItems: "flex-end", gap: "10px", padding: "14px 18px", borderBottom: `1px solid ${colors.line}`, flexWrap: "wrap" },
  inlineInput: { padding: "7px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13px" },
});

function exportBeneficialCsv(rows: BeneficialOwnershipEntry[]) {
  const csvRows = [
    ["Ultimate Owner", "Owner Kind", "Target Entity", "Target Kind", "Jurisdiction", "Effective Ownership %", "Ownership Path"],
    ...rows.map((r) => [
      r.ultimateOwnerName,
      r.ultimateOwnerKind,
      r.targetEntityName,
      r.targetEntityKind,
      r.targetJurisdiction ?? "",
      r.effectiveOwnershipPct.toFixed(2),
      r.pathDescription,
    ]),
  ];
  const csv = csvRows.map((r) => r.map((c) => `"${String(c).replace(/"/g, '""')}"`).join(",")).join("\n");
  const url = URL.createObjectURL(new Blob([csv], { type: "text/csv;charset=utf-8" }));
  const a = document.createElement("a");
  a.href = url;
  a.download = "kanzen-beneficial-ownership.csv";
  document.body.appendChild(a);
  a.click();
  a.remove();
  URL.revokeObjectURL(url);
}

function EntityModal({
  entity,
  entities,
  token,
  onClose,
}: {
  entity?: Entity;
  entities: Entity[];
  token: string | null;
  onClose: () => void;
}) {
  const qc = useQueryClient();
  const editing = entity != null;
  const currenciesQ = useQuery({
    queryKey: ["currencies", token],
    queryFn: () => listCurrencies(token),
    enabled: !editing,
  });
  const [name, setName] = useState(entity?.name ?? "");
  const [kind, setKind] = useState(entity?.kind ?? "individual");
  const [jurisdiction, setJurisdiction] = useState(entity?.jurisdiction ?? "");
  const [baseCurrency, setBaseCurrency] = useState(entity?.baseCurrency ?? "GBP");
  const [parentEntityId, setParentEntityId] = useState(entity?.parentEntityId ?? "");
  const [ownershipPct, setOwnershipPct] = useState(String(entity?.ownershipPct ?? 100));

  const save = useMutation({
    mutationFn: () => {
      const j = jurisdiction.trim() || null;
      const parent = parentEntityId || null;
      const pct = parent ? parseFloat(ownershipPct) || 100 : undefined;
      return editing
        ? updateEntity(entity.id, { name: name.trim(), kind, jurisdiction: j, parentEntityId: parent, ...(pct !== undefined ? { ownershipPct: pct } : {}) }, token)
        : createEntity({ name: name.trim(), kind, jurisdiction: j, baseCurrency, parentEntityId: parent, ...(pct !== undefined ? { ownershipPct: pct } : {}) }, token);
    },
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["wealth"] });
      onClose();
    },
  });

  const parentChoices = entities.filter((e) => e.id !== entity?.id);

  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" onClick={onClose}>
      <form
        {...stylex.props(styles.modal)}
        data-testid="entity-modal"
        onClick={(e) => e.stopPropagation()}
        onSubmit={(e) => {
          e.preventDefault();
          if (name.trim()) save.mutate();
        }}
      >
        <div {...stylex.props(styles.modalTitle)}>{editing ? "Edit entity" : "New entity"}</div>
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.label)}>Name</span>
          <input
            {...stylex.props(styles.control)}
            aria-label="Name"
            value={name}
            onChange={(e) => setName(e.target.value)}
            placeholder="e.g. Wardian Family Trust"
            autoFocus
          />
        </label>
        <div {...stylex.props(styles.two)}>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>Kind</span>
            <select
              {...stylex.props(styles.control)}
              aria-label="Kind"
              value={kind}
              onChange={(e) => setKind(e.target.value)}
            >
              {KINDS.map((k) => (
                <option key={k} value={k}>
                  {k}
                </option>
              ))}
            </select>
          </label>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>Jurisdiction</span>
            <input
              {...stylex.props(styles.control)}
              aria-label="Jurisdiction"
              value={jurisdiction}
              onChange={(e) => setJurisdiction(e.target.value)}
              placeholder="e.g. UK"
            />
          </label>
        </div>
        <div {...stylex.props(styles.two)}>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>Base currency</span>
            {editing ? (
              <input
                {...stylex.props(styles.control)}
                aria-label="Base currency"
                value={baseCurrency}
                disabled
                readOnly
              />
            ) : (
              <select
                {...stylex.props(styles.control)}
                aria-label="Base currency"
                value={baseCurrency}
                onChange={(e) => setBaseCurrency(e.target.value)}
              >
                {(currenciesQ.data ?? [{ code: "GBP", symbol: "£", decimals: 2 }]).map((c) => (
                  <option key={c.code} value={c.code}>
                    {c.code}
                  </option>
                ))}
              </select>
            )}
            {editing && <div {...stylex.props(styles.hint)}>Base currency is fixed once a book exists.</div>}
          </label>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>Owned by (parent)</span>
            <select
              {...stylex.props(styles.control)}
              aria-label="Parent entity"
              value={parentEntityId}
              onChange={(e) => setParentEntityId(e.target.value)}
            >
              <option value="">— none (top-level)</option>
              {parentChoices.map((e) => (
                <option key={e.id} value={e.id}>
                  {e.name}
                </option>
              ))}
            </select>
          </label>
        </div>
        {parentEntityId && (
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>Ownership percentage (%)</span>
            <input
              {...stylex.props(styles.control)}
              aria-label="Ownership percentage"
              inputMode="decimal"
              value={ownershipPct}
              onChange={(e) => setOwnershipPct(e.target.value)}
              placeholder="100"
            />
          </label>
        )}
        {save.isError && (
          <div {...stylex.props(styles.errText)} role="alert">
            {(save.error as Error).message}
          </div>
        )}
        <div {...stylex.props(styles.actions)}>
          <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>
            Cancel
          </button>
          <button type="submit" {...stylex.props(styles.btn)} disabled={!name.trim() || save.isPending}>
            {save.isPending ? "Saving…" : editing ? "Save" : "Add entity"}
          </button>
        </div>
      </form>
    </div>
  );
}

/** F42 + M4 (#21) — entity hierarchy, authoritative ownership %, transitive beneficial ownership export,
  * and Principal-only Accounting Period Close / Lock controls. */
export function Entities() {
  const { token } = useAuth();
  const navigate = useNavigate();
  const qc = useQueryClient();

  const entitiesQ = useQuery({ queryKey: ["wealth", "entities", token], queryFn: () => listEntities(token) });
  const hasBeneficial = typeof wealthApi.getBeneficialOwnership === "function";
  const beneficialQ = useQuery({
    queryKey: ["wealth", "beneficial-ownership", token],
    queryFn: () => wealthApi.getBeneficialOwnership(token),
    enabled: hasBeneficial,
    retry: false,
  });

  const hasLocks = typeof wealthApi.listPeriodLocks === "function";
  const locksQ = useQuery({
    queryKey: ["wealth", "period-locks", token],
    queryFn: () => wealthApi.listPeriodLocks(token, null),
    enabled: hasLocks,
    retry: false,
  });

  const [adding, setAdding] = useState(false);
  const [editing, setEditing] = useState<Entity | null>(null);
  const [lockEntityId, setLockEntityId] = useState("");
  const [lockDate, setLockDate] = useState("");
  const [unlockingId, setUnlockingId] = useState<string | null>(null);
  const [unlockReason, setUnlockReason] = useState("");

  const lockMut = useMutation({
    mutationFn: () =>
      wealthApi.lockPeriod({ entityId: lockEntityId || null, periodEndDate: lockDate, notes: null }, token),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["wealth", "period-locks"] });
      setLockDate("");
    },
  });

  const unlockMut = useMutation({
    mutationFn: (id: string) => wealthApi.unlockPeriod(id, unlockReason.trim(), token),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["wealth", "period-locks"] });
      setUnlockingId(null);
      setUnlockReason("");
    },
  });

  const back = (
    <button type="button" onClick={() => navigate("/wealth")} {...stylex.props(styles.back)}>
      ← Wealth
    </button>
  );
  const all = entitiesQ.data ?? [];
  const byParent = new Map<string | null, Entity[]>();
  for (const e of all) {
    const k = e.parentEntityId ?? null;
    byParent.set(k, [...(byParent.get(k) ?? []), e]);
  }

  const renderNodes = (parentId: string | null, depth: number): React.ReactNode[] =>
    (byParent.get(parentId) ?? []).flatMap((e) => [
      <div key={e.id} {...stylex.props(styles.row, styles.indent(depth))} data-testid="entity-row">
        {depth > 0 && <span {...stylex.props(styles.branch)}>└</span>}
        <div {...stylex.props(styles.grow)}>
          <div {...stylex.props(styles.name)}>{e.name}</div>
          <div {...stylex.props(styles.meta)}>
            {[e.kind, e.jurisdiction?.toUpperCase()].filter(Boolean).join(" · ")}
          </div>
        </div>
        {e.parentEntityId && e.ownershipPct != null && <Pill tone="accent">{e.ownershipPct}% owned</Pill>}
        <Pill>{e.baseCurrency}</Pill>
        <button
          type="button"
          {...stylex.props(styles.edit)}
          aria-label={`Edit ${e.name}`}
          onClick={() => setEditing(e)}
        >
          Edit
        </button>
      </div>,
      ...renderNodes(e.id, depth + 1),
    ]);

  const beneficial = beneficialQ.data ?? [];
  const locks = locksQ.data ?? [];

  return (
    <div {...stylex.props(styles.page)}>
      {back}
      <div {...stylex.props(styles.header)}>
        <div>
          <div {...stylex.props(styles.eyebrow)}>Private Wealth · Principal-private</div>
          <h1 {...stylex.props(styles.title)}>Entities</h1>
          <div {...stylex.props(styles.desc)}>
            Legal &amp; family entities, authoritative ownership %, and accounting period locks.
          </div>
        </div>
        <button type="button" {...stylex.props(styles.btn)} onClick={() => setAdding(true)}>
          <Plus size={14} /> New entity
        </button>
      </div>

      <Card>
        <CardHeader>
          <CardTitle>Ownership · {all.length}</CardTitle>
        </CardHeader>
        {entitiesQ.isPending ? (
          <Loading label="Loading entities…" />
        ) : entitiesQ.isError ? (
          <ErrorState error={entitiesQ.error} />
        ) : all.length === 0 ? (
          <EmptyState title="No entities">Create a legal or family entity to hold the books.</EmptyState>
        ) : (
          renderNodes(null, 0)
        )}
      </Card>

      {beneficial.length > 0 && (
        <>
          <div {...stylex.props(styles.spacer)} />
          <Card>
            <CardHeader>
              <CardTitle>Beneficial ownership summary</CardTitle>
              <button
                type="button"
                {...stylex.props(styles.edit)}
                data-testid="export-beneficial-csv"
                onClick={() => exportBeneficialCsv(beneficial)}
              >
                Export CSV
              </button>
            </CardHeader>
            {beneficial.map((b) => (
              <div key={`${b.ultimateOwnerId}-${b.targetEntityId}`} {...stylex.props(styles.row)} data-testid="beneficial-row">
                <div {...stylex.props(styles.grow)}>
                  <div {...stylex.props(styles.name)}>{b.targetEntityName}</div>
                  <div {...stylex.props(styles.meta)}>{b.pathDescription}</div>
                </div>
                <Pill tone="accent">{b.effectiveOwnershipPct.toFixed(2)}% effective</Pill>
              </div>
            ))}
          </Card>
        </>
      )}

      {hasLocks && (
        <>
          <div {...stylex.props(styles.spacer)} />
          <Card>
            <CardHeader>
              <CardTitle>Accounting period close &amp; lock</CardTitle>
            </CardHeader>
            <form
              {...stylex.props(styles.lockForm)}
              data-testid="period-lock-form"
              onSubmit={(e) => {
                e.preventDefault();
                if (lockDate) lockMut.mutate();
              }}
            >
              <label>
                <span {...stylex.props(styles.label)}>Scope</span>
                <select
                  {...stylex.props(styles.inlineInput)}
                  aria-label="Period lock entity"
                  value={lockEntityId}
                  onChange={(e) => setLockEntityId(e.target.value)}
                >
                  <option value="">All entities (household-wide)</option>
                  {all.map((e) => (
                    <option key={e.id} value={e.id}>
                      {e.name}
                    </option>
                  ))}
                </select>
              </label>
              <label>
                <span {...stylex.props(styles.label)}>Lock through date</span>
                <input
                  {...stylex.props(styles.inlineInput)}
                  aria-label="Period end date"
                  type="date"
                  value={lockDate}
                  onChange={(e) => setLockDate(e.target.value)}
                />
              </label>
              <button type="submit" {...stylex.props(styles.btn)} disabled={!lockDate || lockMut.isPending}>
                {lockMut.isPending ? "Locking…" : "Lock period"}
              </button>
            </form>
            {locks.map((lk) => {
              const entName = lk.entityId ? (all.find((e) => e.id === lk.entityId)?.name ?? "Entity") : "Household-wide";
              return (
                <div key={lk.id} {...stylex.props(styles.row)} data-testid="period-lock-row">
                  <div {...stylex.props(styles.grow)}>
                    <div {...stylex.props(styles.name)}>
                      {entName} · through {lk.periodEndDate}
                    </div>
                    {lk.unlockReason && <div {...stylex.props(styles.meta)}>Unlocked: {lk.unlockReason}</div>}
                  </div>
                  <Pill tone={lk.status === "locked" ? "warn" : "default"}>{lk.status}</Pill>
                  {lk.status === "locked" && (
                    <button
                      type="button"
                      {...stylex.props(styles.edit)}
                      onClick={() => setUnlockingId(unlockingId === lk.id ? null : lk.id)}
                    >
                      Unlock
                    </button>
                  )}
                </div>
              );
            })}
            {unlockingId && (
              <form
                {...stylex.props(styles.lockForm)}
                data-testid="period-unlock-form"
                onSubmit={(e) => {
                  e.preventDefault();
                  if (unlockReason.trim()) unlockMut.mutate(unlockingId);
                }}
              >
                <input
                  {...stylex.props(styles.inlineInput)}
                  aria-label="Unlock audit reason"
                  placeholder="Audit reason to reopen period"
                  value={unlockReason}
                  onChange={(e) => setUnlockReason(e.target.value)}
                />
                <button
                  type="submit"
                  {...stylex.props(styles.btn)}
                  disabled={!unlockReason.trim() || unlockMut.isPending}
                >
                  Confirm unlock
                </button>
              </form>
            )}
          </Card>
        </>
      )}

      {adding && <EntityModal entities={all} token={token} onClose={() => setAdding(false)} />}
      {editing && <EntityModal entity={editing} entities={all} token={token} onClose={() => setEditing(null)} />}
    </div>
  );
}
