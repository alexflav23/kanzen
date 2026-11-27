import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { Card, CardHeader, CardTitle, CardRow } from "../components/Card";
import { Pill } from "../components/Pill";
import { Plus, Box, ChevronRight, Trash } from "../components/icons";
import { useAuth } from "../state/AuthContext";
import { Loading, EmptyState, ErrorState } from "../components/states";
import * as collectionsService from "../services/collections";
import { createCollection, getMembers, listCollections, type Collection } from "../services/collections";
import * as groupsService from "../services/groups";
import * as assetsService from "../services/assets";
import { fmtMoney } from "../data/money";

const CURRENCIES = ["GBP", "USD", "EUR", "SGD", "CHF", "JPY", "AED"];

function hasFn(mod: unknown, key: string): boolean {
  try {
    return typeof (mod as Record<string, unknown>)[key] === "function";
  } catch {
    return false;
  }
}

const styles = stylex.create({
  header: { display: "flex", alignItems: "flex-end", justifyContent: "space-between", marginBottom: "18px", gap: "16px", flexWrap: "wrap" },
  eyebrow: { fontSize: "11px", letterSpacing: "0.08em", textTransform: "uppercase", color: colors.ink3, marginBottom: "8px", fontWeight: 600 },
  title: { fontSize: "30px", fontWeight: 600, letterSpacing: "-0.02em", color: colors.ink },
  desc: { color: colors.ink3, marginTop: "6px", fontSize: "14px", maxWidth: "620px" },
  tabs: { display: "flex", gap: "4px", borderBottom: `1px solid ${colors.line}`, marginBottom: "20px" },
  tab: { padding: "10px 14px", border: 0, background: "transparent", cursor: "pointer", fontSize: "13.5px", color: colors.ink3, borderBottom: "2px solid transparent", marginBottom: "-1px" },
  tabActive: { color: colors.ink, borderBottomColor: colors.accent, fontWeight: 500 },
  grow: { flex: 1, minWidth: 0 },
  cname: { fontSize: "15px", fontWeight: 600, color: colors.ink },
  cdesc: { fontSize: "12.5px", color: colors.ink3, marginTop: "2px" },
  breakdownRow: { display: "flex", alignItems: "center", gap: "6px", flexWrap: "wrap", marginTop: "6px" },
  fxMeta: { fontSize: "11px", color: colors.ink3 },
  totalBox: { textAlign: "right", marginRight: "8px" },
  totalVal: { fontSize: "14px", fontWeight: 600, color: colors.ink, fontVariantNumeric: "tabular-nums" },
  icon: { width: "36px", height: "36px", borderRadius: "10px", backgroundColor: colors.bgSunken, display: "grid", placeItems: "center", color: colors.ink2, flexShrink: 0 },
  chev: { display: "inline-flex", color: colors.ink3 },
  chevOpen: { transform: "rotate(90deg)" },
  memberBar: { display: "flex", alignItems: "center", justifyContent: "space-between", gap: "10px", padding: "8px 18px 8px 64px", borderBottom: `1px solid ${colors.line}`, backgroundColor: colors.bgSunken, flexWrap: "wrap" },
  member: { display: "flex", alignItems: "center", gap: "10px", padding: "8px 18px 8px 64px", borderBottom: `1px solid ${colors.line}`, fontSize: "13.5px", color: colors.ink2 },
  memberAmt: { marginLeft: "auto", fontVariantNumeric: "tabular-nums", fontSize: "12.5px", color: colors.ink3 },
  inlineRow: { display: "inline-flex", alignItems: "center", gap: "8px", flexWrap: "wrap" },
  miniSelect: { padding: "4px 8px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink, fontSize: "12px" },
  miniBtn: { display: "inline-flex", alignItems: "center", gap: "4px", padding: "4px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "12px" },
  iconDanger: { display: "inline-grid", placeItems: "center", width: "24px", height: "24px", borderRadius: radius.sm, border: 0, backgroundColor: "transparent", color: colors.ink3, cursor: "pointer" },
  btn: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "8px 14px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px", flexShrink: 0 },
  overlay: { position: "fixed", inset: 0, backgroundColor: "rgba(0,0,0,0.4)", display: "grid", placeItems: "center", zIndex: 50 },
  modal: { width: "420px", backgroundColor: colors.bgElev, borderRadius: radius.lg, border: `1px solid ${colors.line}`, padding: "26px" },
  modalTitle: { fontSize: "18px", fontWeight: 600, marginBottom: "18px", color: colors.ink },
  field: { display: "block", marginBottom: "12px" },
  label: { display: "block", fontSize: "12px", color: colors.ink3, marginBottom: "5px" },
  control: { width: "100%", padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13.5px", boxSizing: "border-box" },
  actions: { display: "flex", justifyContent: "flex-end", gap: "10px", marginTop: "20px" },
  ghost: { padding: "8px 16px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "13px" },
  primary: { padding: "8px 16px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px" },
});

function CollectionMembers({ token, collection }: { token: string | null; collection: Collection }) {
  const qc = useQueryClient();
  const q = useQuery({ queryKey: ["collection-members", collection.id, token], queryFn: () => getMembers(token, collection.id) });
  const canUpdateCcy = hasFn(collectionsService, "updateCollection");
  const canRemove = hasFn(collectionsService, "removeMember");

  const ccyMut = useMutation({
    mutationFn: (ccy: string) =>
      collectionsService.updateCollection(token, collection.id, {
        name: collection.name,
        description: collection.description,
        displayCurrency: ccy || null,
      }),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["collections"] }),
  });

  const removeMut = useMutation({
    mutationFn: (assetId: string) => collectionsService.removeMember(token, collection.id, assetId),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["collection-members", collection.id] });
      qc.invalidateQueries({ queryKey: ["collections"] });
    },
  });

  return (
    <>
      {canUpdateCcy && (
        <div {...stylex.props(styles.memberBar)}>
          <span {...stylex.props(styles.fxMeta)}>
            Display currency: <strong>{collection.displayCurrency ?? "GBP"}</strong>
            {collection.fxAsOf ? ` · FX rate as of ${collection.fxAsOf}` : ""}
          </span>
          <label {...stylex.props(styles.inlineRow)}>
            <span {...stylex.props(styles.fxMeta)}>Currency override</span>
            <select
              {...stylex.props(styles.miniSelect)}
              aria-label={`Display currency for ${collection.name}`}
              value={collection.displayCurrencyOverride ?? ""}
              onChange={(e) => ccyMut.mutate(e.target.value)}
            >
              <option value="">Household default</option>
              {CURRENCIES.map((c) => (
                <option key={c} value={c}>{c}</option>
              ))}
            </select>
          </label>
        </div>
      )}
      {q.isPending ? (
        <div {...stylex.props(styles.member)}>Loading…</div>
      ) : q.isError ? (
        <div {...stylex.props(styles.member)}><ErrorState error={q.error} /></div>
      ) : q.data.length === 0 ? (
        <div {...stylex.props(styles.member)}>No assets in this collection yet.</div>
      ) : (
        q.data.map((m) => (
          <div key={m.assetId} {...stylex.props(styles.member)} data-testid="collection-member">
            <Box size={14} />
            <span>{m.title}</span>
            {m.amountMinor != null && m.currency && (
              <span {...stylex.props(styles.memberAmt)}>{fmtMoney(m.amountMinor, m.currency)}</span>
            )}
            {canRemove && (
              <button
                type="button"
                {...stylex.props(styles.iconDanger)}
                aria-label={`Remove ${m.title} from ${collection.name}`}
                onClick={() => removeMut.mutate(m.assetId)}
              >
                <Trash size={12} />
              </button>
            )}
          </div>
        ))
      )}
    </>
  );
}

function GroupMembersPanel({ token, groupId, groupName }: { token: string | null; groupId: string; groupName: string }) {
  const qc = useQueryClient();
  const [pickAssetId, setPickAssetId] = useState("");
  const membersQ = useQuery({
    queryKey: ["asset-group-members", groupId, token],
    queryFn: () => groupsService.getGroupMembers(token, groupId),
    enabled: hasFn(groupsService, "getGroupMembers"),
  });
  const assetsQ = useQuery({
    queryKey: ["assets-for-group", token],
    queryFn: () => assetsService.listAssets(token, {}),
    enabled: hasFn(assetsService, "listAssets"),
  });

  const addMut = useMutation({
    mutationFn: (assetId: string) => groupsService.addToGroup(token, assetId, groupId),
    onSuccess: () => {
      setPickAssetId("");
      qc.invalidateQueries({ queryKey: ["asset-group-members", groupId] });
      qc.invalidateQueries({ queryKey: ["asset-groups"] });
    },
  });
  const remMut = useMutation({
    mutationFn: (assetId: string) => groupsService.removeFromGroup(token, assetId, groupId),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["asset-group-members", groupId] });
      qc.invalidateQueries({ queryKey: ["asset-groups"] });
    },
  });

  const existingIds = new Set((membersQ.data ?? []).map((m) => m.assetId));
  const choices = (assetsQ.data ?? []).filter((a) => !existingIds.has(a.id));

  return (
    <>
      <div {...stylex.props(styles.memberBar)}>
        <span {...stylex.props(styles.fxMeta)}>Peer assets in {groupName}</span>
        {choices.length > 0 && (
          <span {...stylex.props(styles.inlineRow)}>
            <select
              {...stylex.props(styles.miniSelect)}
              aria-label={`Add asset to ${groupName}`}
              value={pickAssetId}
              onChange={(e) => setPickAssetId(e.target.value)}
            >
              <option value="">Select asset…</option>
              {choices.map((a) => (
                <option key={a.id} value={a.id}>{a.title}</option>
              ))}
            </select>
            <button
              type="button"
              {...stylex.props(styles.miniBtn)}
              disabled={!pickAssetId || addMut.isPending}
              onClick={() => { if (pickAssetId) addMut.mutate(pickAssetId); }}
            >
              Add to group
            </button>
          </span>
        )}
      </div>
      {membersQ.isPending ? (
        <div {...stylex.props(styles.member)}>Loading…</div>
      ) : membersQ.isError ? (
        <div {...stylex.props(styles.member)}><ErrorState error={membersQ.error} /></div>
      ) : (membersQ.data ?? []).length === 0 ? (
        <div {...stylex.props(styles.member)}>No peer assets in this group yet.</div>
      ) : (
        (membersQ.data ?? []).map((m) => (
          <div key={m.assetId} {...stylex.props(styles.member)} data-testid="asset-group-member">
            <Box size={14} />
            <span {...stylex.props(styles.grow)}>{m.title}</span>
            <button
              type="button"
              {...stylex.props(styles.iconDanger)}
              aria-label={`Remove ${m.title} from ${groupName}`}
              onClick={() => remMut.mutate(m.assetId)}
            >
              <Trash size={12} />
            </button>
          </div>
        ))
      )}
    </>
  );
}

function NewCollectionModal({ token, onClose }: { token: string | null; onClose: () => void }) {
  const qc = useQueryClient();
  const [name, setName] = useState("");
  const [description, setDescription] = useState("");
  const [displayCurrency, setDisplayCurrency] = useState("");
  const mutation = useMutation({
    mutationFn: () =>
      displayCurrency
        ? createCollection(token, name.trim(), description.trim() || null, displayCurrency)
        : createCollection(token, name.trim(), description.trim() || null),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ["collections"] }); onClose(); },
  });
  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" onClick={onClose}>
      <form {...stylex.props(styles.modal)} data-testid="new-collection" onClick={(e) => e.stopPropagation()}
            onSubmit={(e) => { e.preventDefault(); if (name.trim()) mutation.mutate(); }}>
        <div {...stylex.props(styles.modalTitle)}>New collection</div>
        <label {...stylex.props(styles.field)}><span {...stylex.props(styles.label)}>Name</span>
          <input {...stylex.props(styles.control)} aria-label="Name" value={name} onChange={(e) => setName(e.target.value)} placeholder="e.g. Fine art" autoFocus /></label>
        <label {...stylex.props(styles.field)}><span {...stylex.props(styles.label)}>Description (optional)</span>
          <input {...stylex.props(styles.control)} aria-label="Description" value={description} onChange={(e) => setDescription(e.target.value)} /></label>
        <label {...stylex.props(styles.field)}><span {...stylex.props(styles.label)}>Display currency (optional)</span>
          <select {...stylex.props(styles.control)} aria-label="Display currency" value={displayCurrency} onChange={(e) => setDisplayCurrency(e.target.value)}>
            <option value="">Household default</option>
            {CURRENCIES.map((c) => <option key={c} value={c}>{c}</option>)}
          </select></label>
        <div {...stylex.props(styles.actions)}>
          <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>Cancel</button>
          <button type="submit" {...stylex.props(styles.primary)} disabled={mutation.isPending || !name.trim()}>
            {mutation.isPending ? "Creating…" : "Create"}
          </button>
        </div>
      </form>
    </div>
  );
}

function NewGroupModal({ token, onClose }: { token: string | null; onClose: () => void }) {
  const qc = useQueryClient();
  const [name, setName] = useState("");
  const [kind, setKind] = useState("set");
  const [notes, setNotes] = useState("");
  const mutation = useMutation({
    mutationFn: () => groupsService.createGroup(token, { name: name.trim(), kind, notes: notes.trim() || null }),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ["asset-groups"] }); onClose(); },
  });
  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" onClick={onClose}>
      <form {...stylex.props(styles.modal)} data-testid="new-asset-group" onClick={(e) => e.stopPropagation()}
            onSubmit={(e) => { e.preventDefault(); if (name.trim()) mutation.mutate(); }}>
        <div {...stylex.props(styles.modalTitle)}>New asset group</div>
        <label {...stylex.props(styles.field)}><span {...stylex.props(styles.label)}>Group name</span>
          <input {...stylex.props(styles.control)} aria-label="Group name" value={name} onChange={(e) => setName(e.target.value)} placeholder="e.g. Dining chairs order" autoFocus /></label>
        <label {...stylex.props(styles.field)}><span {...stylex.props(styles.label)}>Kind</span>
          <select {...stylex.props(styles.control)} aria-label="Group kind" value={kind} onChange={(e) => setKind(e.target.value)}>
            {groupsService.GROUP_KINDS.map((k) => <option key={k} value={k}>{k}</option>)}
          </select></label>
        <label {...stylex.props(styles.field)}><span {...stylex.props(styles.label)}>Notes (optional)</span>
          <input {...stylex.props(styles.control)} aria-label="Group notes" value={notes} onChange={(e) => setNotes(e.target.value)} /></label>
        <div {...stylex.props(styles.actions)}>
          <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>Cancel</button>
          <button type="submit" {...stylex.props(styles.primary)} disabled={mutation.isPending || !name.trim()}>
            {mutation.isPending ? "Creating…" : "Create group"}
          </button>
        </div>
      </form>
    </div>
  );
}

/** F04 / Issue #28 — Asset Collections (with FX-converted multi-currency totals & native breakdown)
  * plus peer Asset Groups browse & member management. */
export function Collections() {
  const { token } = useAuth();
  const [tab, setTab] = useState<"collections" | "groups">("collections");
  const [open, setOpen] = useState<string | null>(null);
  const [openGroup, setOpenGroup] = useState<string | null>(null);
  const [adding, setAdding] = useState(false);
  const [addingGroup, setAddingGroup] = useState(false);

  const collections = useQuery({
    queryKey: ["collections", token],
    queryFn: () => listCollections(token),
  });
  const groupsQ = useQuery({
    queryKey: ["asset-groups", token],
    queryFn: () => groupsService.listGroups(token),
    enabled: tab === "groups" && hasFn(groupsService, "listGroups"),
  });

  return (
    <div>
      <header {...stylex.props(styles.header)}>
        <div>
          <div {...stylex.props(styles.eyebrow)}>Inventory · Collections &amp; Groups</div>
          <h1 {...stylex.props(styles.title)}>Collections</h1>
          <div {...stylex.props(styles.desc)}>
            Named groupings of registry assets with FX-converted multi-currency totals, alongside structural peer asset groups.
          </div>
        </div>
        {tab === "collections" ? (
          <button type="button" onClick={() => setAdding(true)} {...stylex.props(styles.btn)}>
            <Plus size={14} /> New collection
          </button>
        ) : (
          <button type="button" onClick={() => setAddingGroup(true)} {...stylex.props(styles.btn)} data-testid="new-group-btn">
            <Plus size={14} /> New asset group
          </button>
        )}
      </header>

      <div {...stylex.props(styles.tabs)} role="tablist" aria-label="Grouping surfaces">
        <button
          type="button"
          role="tab"
          aria-selected={tab === "collections"}
          {...stylex.props(styles.tab, tab === "collections" && styles.tabActive)}
          onClick={() => setTab("collections")}
        >
          Collections
        </button>
        <button
          type="button"
          role="tab"
          aria-selected={tab === "groups"}
          data-testid="tab-asset-groups"
          {...stylex.props(styles.tab, tab === "groups" && styles.tabActive)}
          onClick={() => setTab("groups")}
        >
          Asset groups
        </button>
      </div>

      {adding && <NewCollectionModal token={token} onClose={() => setAdding(false)} />}
      {addingGroup && <NewGroupModal token={token} onClose={() => setAddingGroup(false)} />}

      {tab === "collections" ? (
        <Card>
          <CardHeader><CardTitle>Collections · {collections.data?.length ?? 0}</CardTitle></CardHeader>
          {collections.isPending ? (
            <Loading />
          ) : collections.isError ? (
            <ErrorState error={collections.error} />
          ) : collections.data.length === 0 ? (
            <EmptyState title="No collections yet">Create a collection to group related assets.</EmptyState>
          ) : (
            collections.data.map((c) => {
              const breakdown = c.nativeBreakdown ?? [];
              const unconv = c.unconvertibleCount ?? 0;
              return (
                <div key={c.id}>
                  <CardRow onClick={() => setOpen(open === c.id ? null : c.id)} testId="collection-row">
                    <div {...stylex.props(styles.icon)}><Box size={16} /></div>
                    <div {...stylex.props(styles.grow)}>
                      <div {...stylex.props(styles.cname)}>{c.name}</div>
                      {c.description && <div {...stylex.props(styles.cdesc)}>{c.description}</div>}
                      {breakdown.length > 0 && (
                        <div {...stylex.props(styles.breakdownRow)} data-testid="collection-breakdown">
                          {breakdown.map((b) => (
                            <Pill key={b.currency} tone="default">
                              {b.currency} {fmtMoney(b.totalMinor, b.currency)} ({b.assetCount})
                            </Pill>
                          ))}
                          {unconv > 0 && (
                            <Pill tone="warn">
                              <span data-testid="collection-unconvertible">{unconv} missing FX</span>
                            </Pill>
                          )}
                        </div>
                      )}
                    </div>
                    {c.convertedTotalMinor != null && c.displayCurrency && (
                      <div {...stylex.props(styles.totalBox)} data-testid="collection-total">
                        <div {...stylex.props(styles.totalVal)}>
                          {fmtMoney(c.convertedTotalMinor, c.displayCurrency)}
                        </div>
                        <div {...stylex.props(styles.fxMeta)}>{c.displayCurrency}</div>
                      </div>
                    )}
                    <Pill>{c.memberCount} {c.memberCount === 1 ? "asset" : "assets"}</Pill>
                    <span {...stylex.props(styles.chev, open === c.id && styles.chevOpen)}><ChevronRight size={16} /></span>
                  </CardRow>
                  {open === c.id && <CollectionMembers token={token} collection={c} />}
                </div>
              );
            })
          )}
        </Card>
      ) : (
        <Card>
          <CardHeader><CardTitle>Asset groups · {groupsQ.data?.length ?? 0}</CardTitle></CardHeader>
          {groupsQ.isPending ? (
            <Loading />
          ) : groupsQ.isError ? (
            <ErrorState error={groupsQ.error} />
          ) : (groupsQ.data ?? []).length === 0 ? (
            <EmptyState title="No asset groups yet">Create a peer group (order, set, rig) to link related items.</EmptyState>
          ) : (
            (groupsQ.data ?? []).map((g) => (
              <div key={g.id}>
                <CardRow onClick={() => setOpenGroup(openGroup === g.id ? null : g.id)} testId="asset-group-row">
                  <div {...stylex.props(styles.icon)}><Box size={16} /></div>
                  <div {...stylex.props(styles.grow)}>
                    <div {...stylex.props(styles.cname)}>{g.name}</div>
                    {g.notes && <div {...stylex.props(styles.cdesc)}>{g.notes}</div>}
                  </div>
                  <Pill tone="accent">{g.kind}</Pill>
                  <Pill>{g.memberCount} {g.memberCount === 1 ? "asset" : "assets"}</Pill>
                  <span {...stylex.props(styles.chev, openGroup === g.id && styles.chevOpen)}><ChevronRight size={16} /></span>
                </CardRow>
                {openGroup === g.id && <GroupMembersPanel token={token} groupId={g.id} groupName={g.name} />}
              </div>
            ))
          )}
        </Card>
      )}
    </div>
  );
}
