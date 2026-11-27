import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { Link } from "react-router-dom";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { Card, CardHeader, CardTitle, CardRow } from "../components/Card";
import { Pill } from "../components/Pill";
import { Box, ChevronLeft, ChevronRight, Documents as DocIcon, Finance as FinanceIcon, Lock, Plus, Search, Wrench, X } from "../components/icons";
import {
  createVendor,
  getVendorHistory,
  listVendors,
  type Vendor,
} from "../services/vendors";
import { fmtMoney } from "../data/money";
import { useAuth } from "../state/AuthContext";
import { Loading, EmptyState, ErrorState } from "../components/states";

function insuranceStatus(iso: string | null): { label: string; expired: boolean } | null {
  if (!iso) return null;
  const days = Math.ceil((Date.parse(iso) - Date.now()) / 86_400_000);
  if (Number.isNaN(days)) return null;
  return days < 0 ? { label: "Insurance expired", expired: true } : { label: `Insured · ${days}d`, expired: false };
}

const fmtDate = (iso: string | null) =>
  iso ? new Date(`${iso}T00:00:00`).toLocaleDateString("en-GB", { day: "numeric", month: "short", year: "numeric" }) : "—";

type HistoryTab = "maintenance" | "finance" | "documents" | "assets";
const PAGE_SIZE = 8;

const styles = stylex.create({
  page: { maxWidth: "1100px" },
  header: { display: "flex", alignItems: "flex-end", justifyContent: "space-between", marginBottom: "20px" },
  eyebrow: { fontSize: "11px", letterSpacing: "0.08em", textTransform: "uppercase", color: colors.ink3, marginBottom: "8px", fontWeight: 600 },
  title: { fontSize: "30px", fontWeight: 600, letterSpacing: "-0.02em", color: colors.ink },
  desc: { color: colors.ink3, marginTop: "6px", fontSize: "14px" },
  btn: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "8px 14px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px" },
  table: { width: "100%", borderCollapse: "collapse" },
  th: { textAlign: "left", fontSize: "11px", letterSpacing: "0.04em", textTransform: "uppercase", color: colors.ink3, padding: "12px 16px", borderBottom: `1px solid ${colors.line}` },
  td: { padding: "12px 16px", borderBottom: `1px solid ${colors.line}`, fontSize: "13.5px" },
  clickableRow: { cursor: "pointer", ":hover": { backgroundColor: colors.bgSunken } },
  selectedRow: { backgroundColor: colors.accentSoft },
  vendorBtn: { appearance: "none", border: 0, background: "transparent", padding: 0, font: "inherit", fontWeight: 500, color: colors.ink, cursor: "pointer", textAlign: "left" },
  bold: { fontWeight: 500 },
  cap: { textTransform: "capitalize" },
  overlay: { position: "fixed", inset: 0, backgroundColor: "rgba(0,0,0,0.4)", display: "grid", placeItems: "center", zIndex: 50 },
  modal: { width: "420px", backgroundColor: colors.bgElev, borderRadius: radius.lg, border: `1px solid ${colors.line}`, padding: "26px" },
  modalTitle: { fontSize: "18px", fontWeight: 600, marginBottom: "18px", color: colors.ink },
  field: { display: "block", marginBottom: "12px" },
  label: { display: "block", fontSize: "12px", color: colors.ink3, marginBottom: "5px" },
  control: { width: "100%", padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13.5px", boxSizing: "border-box" },
  actions: { display: "flex", justifyContent: "flex-end", gap: "10px", marginTop: "20px" },
  ghost: { padding: "8px 16px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "13px" },
  primary: { padding: "8px 16px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px" },
  // Connected history panel (#35)
  detailWrap: { marginTop: "22px" },
  detailToolbar: { display: "flex", alignItems: "center", justifyContent: "space-between", gap: "12px", padding: "14px 20px", borderBottom: `1px solid ${colors.line}`, flexWrap: "wrap" },
  tabs: { display: "flex", gap: "6px", flexWrap: "wrap" },
  tab: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "6px 12px", borderRadius: radius.pill, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink2, fontSize: "12.5px", fontWeight: 500, cursor: "pointer" },
  tabActive: { borderColor: colors.accent, backgroundColor: colors.accentSoft, color: colors.accent, fontWeight: 600 },
  searchWrap: { display: "inline-flex", alignItems: "center", gap: "7px", padding: "6px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink3 },
  searchInput: { border: 0, background: "transparent", color: colors.ink, fontSize: "12.5px", outline: "none", width: "180px" },
  closeBtn: { display: "inline-flex", alignItems: "center", gap: "4px", padding: "5px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink3, fontSize: "12px", cursor: "pointer" },
  grow: { flex: 1, minWidth: 0 },
  itemTitle: { fontWeight: 500, color: colors.ink, fontSize: "13.5px" },
  itemMeta: { fontSize: "12px", color: colors.ink3, marginTop: "2px" },
  rowRight: { display: "flex", alignItems: "center", gap: "8px", flexWrap: "wrap" },
  sourceLink: { color: colors.accent, fontSize: "12.5px", fontWeight: 500, textDecoration: "none" },
  emptyBox: { padding: "22px 20px", fontSize: "13px", color: colors.ink3 },
  restrictedBox: { display: "flex", alignItems: "center", gap: "8px", padding: "18px 20px", fontSize: "13px", color: colors.ink3, backgroundColor: colors.bgSunken },
  pager: { display: "flex", alignItems: "center", justifyContent: "space-between", padding: "12px 20px", borderTop: `1px solid ${colors.line}`, fontSize: "12px", color: colors.ink3 },
  pagerBtns: { display: "flex", gap: "6px" },
  pagerBtn: { display: "inline-flex", alignItems: "center", gap: "4px", padding: "5px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, fontSize: "12px", cursor: "pointer" },
});

function NewVendorModal({ token, onClose }: { token: string | null; onClose: () => void }) {
  const qc = useQueryClient();
  const [name, setName] = useState("");
  const [trade, setTrade] = useState("");
  const mutation = useMutation({
    mutationFn: () => createVendor({ name, type: "business", trade: trade || null, ndaUntil: null, insuranceUntil: null, rating: null }, token),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ["vendors"] }); onClose(); },
  });
  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" onClick={onClose}>
      <form
        {...stylex.props(styles.modal)}
        data-testid="new-vendor"
        onClick={(e) => e.stopPropagation()}
        onSubmit={(e) => {
          e.preventDefault();
          if (name.trim()) mutation.mutate();
        }}
      >
        <div {...stylex.props(styles.modalTitle)}>New vendor</div>
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.label)}>Name</span>
          <input
            {...stylex.props(styles.control)}
            aria-label="Name"
            value={name}
            onChange={(e) => setName(e.target.value)}
            placeholder="e.g. Thames Plumbing"
            autoFocus
          />
        </label>
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.label)}>Trade</span>
          <input
            {...stylex.props(styles.control)}
            aria-label="Trade"
            value={trade}
            onChange={(e) => setTrade(e.target.value)}
            placeholder="e.g. plumber"
          />
        </label>
        <div {...stylex.props(styles.actions)}>
          <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>
            Cancel
          </button>
          <button
            type="submit"
            {...stylex.props(styles.primary)}
            disabled={mutation.isPending || !name.trim()}
          >
            {mutation.isPending ? "Adding…" : "Add vendor"}
          </button>
        </div>
      </form>
    </div>
  );
}

function VendorHistoryDrawer({
  vendor,
  token,
  onClose,
}: {
  vendor: Vendor;
  token: string | null;
  onClose: () => void;
}) {
  const [tab, setTab] = useState<HistoryTab>("maintenance");
  const [search, setSearch] = useState("");
  const [offset, setOffset] = useState(0);

  const historyQ = useQuery({
    queryKey: ["vendor-history", vendor.id, search, offset, token],
    queryFn: () =>
      getVendorHistory(
        vendor.id,
        { kind: "all", q: search || undefined, limit: PAGE_SIZE, offset },
        token,
      ),
    retry: false,
  });

  const switchTab = (next: HistoryTab) => {
    setTab(next);
    setOffset(0);
  };

  const data = historyQ.data;
  const activeTotal =
    tab === "maintenance"
      ? (data?.maintenance.total ?? 0)
      : tab === "finance"
        ? (data?.finance.total ?? 0)
        : tab === "documents"
          ? (data?.documents.total ?? 0)
          : (data?.assetRoles.total ?? 0);

  return (
    <div {...stylex.props(styles.detailWrap)} data-testid="vendor-detail-drawer">
      <Card>
        <CardHeader>
          <div>
            <CardTitle>{vendor.name} · Connected history</CardTitle>
          </div>
          <button
            type="button"
            {...stylex.props(styles.closeBtn)}
            aria-label="Close vendor history"
            onClick={onClose}
          >
            <X size={13} /> Close
          </button>
        </CardHeader>

        <div {...stylex.props(styles.detailToolbar)}>
          <div {...stylex.props(styles.tabs)} role="tablist" aria-label="Vendor history sections">
            <button
              type="button"
              role="tab"
              aria-selected={tab === "maintenance"}
              {...stylex.props(styles.tab, tab === "maintenance" && styles.tabActive)}
              onClick={() => switchTab("maintenance")}
            >
              <Wrench size={13} /> Maintenance ({data?.maintenance.total ?? 0})
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === "finance"}
              {...stylex.props(styles.tab, tab === "finance" && styles.tabActive)}
              onClick={() => switchTab("finance")}
            >
              <FinanceIcon size={13} /> Bills &amp; Spend (
              {data?.finance.restricted && (data?.finance.total ?? 0) === 0
                ? "Restricted"
                : (data?.finance.total ?? 0)}
              )
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === "documents"}
              {...stylex.props(styles.tab, tab === "documents" && styles.tabActive)}
              onClick={() => switchTab("documents")}
            >
              <DocIcon size={13} /> Documents ({data?.documents.total ?? 0})
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === "assets"}
              {...stylex.props(styles.tab, tab === "assets" && styles.tabActive)}
              onClick={() => switchTab("assets")}
            >
              <Box size={13} /> Asset &amp; Supply Roles ({data?.assetRoles.total ?? 0})
            </button>
          </div>

          <label {...stylex.props(styles.searchWrap)}>
            <Search size={13} />
            <input
              {...stylex.props(styles.searchInput)}
              aria-label="Filter vendor history"
              placeholder="Filter history…"
              value={search}
              onChange={(e) => {
                setSearch(e.target.value);
                setOffset(0);
              }}
            />
          </label>
        </div>

        {historyQ.isPending ? (
          <div {...stylex.props(styles.emptyBox)}>Loading connected records…</div>
        ) : historyQ.isError || !data ? (
          <div {...stylex.props(styles.emptyBox)}>Connected history is currently unavailable.</div>
        ) : tab === "maintenance" ? (
          data.maintenance.restricted ? (
            <div {...stylex.props(styles.restrictedBox)} data-testid="vendor-section-restricted">
              <Lock size={14} /> Maintenance history is restricted for your role.
            </div>
          ) : data.maintenance.items.length === 0 ? (
            <div {...stylex.props(styles.emptyBox)}>No maintenance plans, service logs, or assigned defects found.</div>
          ) : (
            data.maintenance.items.map((m) => (
              <CardRow key={`${m.recordType}-${m.id}`} testId="vendor-maintenance-item">
                <div {...stylex.props(styles.grow)}>
                  <div {...stylex.props(styles.itemTitle)}>{m.title}</div>
                  <div {...stylex.props(styles.itemMeta)}>
                    {[m.recordType, m.propertyName, m.frequency, fmtDate(m.date), m.notes]
                      .filter((x) => x && x !== "—")
                      .join(" · ")}
                  </div>
                </div>
                <div {...stylex.props(styles.rowRight)}>
                  {m.costMinor != null && m.currency && (
                    <Pill>{fmtMoney(m.costMinor, m.currency)}</Pill>
                  )}
                  <Pill>{m.recordType}</Pill>
                  <Link to={m.route} {...stylex.props(styles.sourceLink)}>
                    Open →
                  </Link>
                </div>
              </CardRow>
            ))
          )
        ) : tab === "finance" ? (
          data.finance.restricted && data.finance.items.length === 0 ? (
            <div {...stylex.props(styles.restrictedBox)} data-testid="vendor-section-restricted">
              <Lock size={14} /> Bills &amp; expenses are restricted — Finance read permission required.
            </div>
          ) : data.finance.items.length === 0 ? (
            <div {...stylex.props(styles.emptyBox)}>No bills or expenses recorded for this vendor.</div>
          ) : (
            data.finance.items.map((f) => (
              <CardRow key={`${f.recordType}-${f.id}`} testId="vendor-finance-item">
                <div {...stylex.props(styles.grow)}>
                  <div {...stylex.props(styles.itemTitle)}>
                    {f.description ?? f.payee} · {fmtMoney(f.amountMinor, f.currency)}
                  </div>
                  <div {...stylex.props(styles.itemMeta)}>
                    {[f.recordType, f.propertyName, fmtDate(f.date)].filter((x) => x && x !== "—").join(" · ")}
                  </div>
                </div>
                <div {...stylex.props(styles.rowRight)}>
                  {f.varianceFlag && <Pill tone="warn">Variance</Pill>}
                  <Pill tone={f.status === "approved" || f.status === "active" ? "positive" : "default"}>
                    {f.status}
                  </Pill>
                  <Link to={f.route} {...stylex.props(styles.sourceLink)}>
                    View in Finance →
                  </Link>
                </div>
              </CardRow>
            ))
          )
        ) : tab === "documents" ? (
          data.documents.restricted ? (
            <div {...stylex.props(styles.restrictedBox)} data-testid="vendor-section-restricted">
              <Lock size={14} /> Documents are restricted for your role.
            </div>
          ) : data.documents.items.length === 0 ? (
            <div {...stylex.props(styles.emptyBox)}>No contracts, certificates, or invoices linked to this vendor.</div>
          ) : (
            data.documents.items.map((d) => (
              <CardRow key={d.id} testId="vendor-document-item">
                <div {...stylex.props(styles.grow)}>
                  <div {...stylex.props(styles.itemTitle)}>{d.name}</div>
                  <div {...stylex.props(styles.itemMeta)}>
                    {[d.category, d.role].filter(Boolean).join(" · ")}
                  </div>
                </div>
                <div {...stylex.props(styles.rowRight)}>
                  <Pill>{d.visibility}</Pill>
                  {d.url && (
                    <a
                      href={d.url}
                      target="_blank"
                      rel="noreferrer"
                      {...stylex.props(styles.sourceLink)}
                    >
                      Download
                    </a>
                  )}
                  <Link to={d.route} {...stylex.props(styles.sourceLink)}>
                    Documents →
                  </Link>
                </div>
              </CardRow>
            ))
          )
        ) : data.assetRoles.restricted && data.assetRoles.items.length === 0 ? (
          <div {...stylex.props(styles.restrictedBox)} data-testid="vendor-section-restricted">
            <Lock size={14} /> Registry &amp; supply records are restricted for your role.
          </div>
        ) : data.assetRoles.items.length === 0 ? (
          <div {...stylex.props(styles.emptyBox)}>No provenance roles, warranties, or supply items linked.</div>
        ) : (
          data.assetRoles.items.map((a) => (
            <CardRow key={`${a.kind}-${a.id}`} testId="vendor-asset-item">
              <div {...stylex.props(styles.grow)}>
                <div {...stylex.props(styles.itemTitle)}>{a.title}</div>
                <div {...stylex.props(styles.itemMeta)}>
                  {[a.role.replace("_", " "), a.propertyName, a.detail].filter(Boolean).join(" · ")}
                </div>
              </div>
              <div {...stylex.props(styles.rowRight)}>
                <Pill tone="accent">{a.role.replace("_", " ")}</Pill>
                <Link to={a.route} {...stylex.props(styles.sourceLink)}>
                  Open record →
                </Link>
              </div>
            </CardRow>
          ))
        )}

        {activeTotal > PAGE_SIZE && (
          <div {...stylex.props(styles.pager)} data-testid="vendor-history-pager">
            <span>
              Showing {offset + 1}–{Math.min(offset + PAGE_SIZE, activeTotal)} of {activeTotal}
            </span>
            <div {...stylex.props(styles.pagerBtns)}>
              <button
                type="button"
                {...stylex.props(styles.pagerBtn)}
                disabled={offset === 0}
                onClick={() => setOffset((o) => Math.max(0, o - PAGE_SIZE))}
              >
                <ChevronLeft size={12} /> Previous
              </button>
              <button
                type="button"
                {...stylex.props(styles.pagerBtn)}
                disabled={offset + PAGE_SIZE >= activeTotal}
                onClick={() => setOffset((o) => o + PAGE_SIZE)}
              >
                Next <ChevronRight size={12} />
              </button>
            </div>
          </div>
        )}
      </Card>
    </div>
  );
}

export function Vendors() {
  const { token, role } = useAuth();
  const [adding, setAdding] = useState(false);
  const [selectedVendor, setSelectedVendor] = useState<Vendor | null>(null);
  const vendorsQ = useQuery({ queryKey: ["vendors", token], queryFn: () => listVendors(token) });
  const canCreate = role !== "staff";

  return (
    <div {...stylex.props(styles.page)}>
      <header {...stylex.props(styles.header)}>
        <div>
          <div {...stylex.props(styles.eyebrow)}>Records · property-scoped</div>
          <h1 {...stylex.props(styles.title)}>Vendors</h1>
          <div {...stylex.props(styles.desc)}>
            The approved-supplier directory. Click any vendor to inspect linked maintenance, bills, documents, and asset provenance roles.
          </div>
        </div>
        {canCreate && (
          <button type="button" {...stylex.props(styles.btn)} onClick={() => setAdding(true)}>
            <Plus size={14} /> New vendor
          </button>
        )}
      </header>

      {adding && <NewVendorModal token={token} onClose={() => setAdding(false)} />}

      {vendorsQ.isPending ? (
        <Loading label="Loading vendors…" />
      ) : vendorsQ.isError ? (
        <ErrorState error={vendorsQ.error} />
      ) : vendorsQ.data.length === 0 ? (
        <EmptyState title="No vendors yet">Add an approved supplier to start the directory.</EmptyState>
      ) : (
        <>
          <Card>
            <table {...stylex.props(styles.table)}>
              <thead>
                <tr>
                  <th {...stylex.props(styles.th)}>Vendor</th>
                  <th {...stylex.props(styles.th)}>Trade</th>
                  <th {...stylex.props(styles.th)}>Type</th>
                  <th {...stylex.props(styles.th)}>Insurance</th>
                </tr>
              </thead>
              <tbody>
                {vendorsQ.data.map((v) => {
                  const ins = insuranceStatus(v.insuranceUntil);
                  const isSelected = selectedVendor?.id === v.id;
                  return (
                    <tr
                      key={v.id}
                      data-testid="vendor-row"
                      {...stylex.props(styles.clickableRow, isSelected && styles.selectedRow)}
                      onClick={() => setSelectedVendor((cur) => (cur?.id === v.id ? null : v))}
                    >
                      <td {...stylex.props(styles.td, styles.bold)}>
                        <button
                          type="button"
                          {...stylex.props(styles.vendorBtn)}
                          aria-expanded={isSelected}
                          onClick={(e) => {
                            e.stopPropagation();
                            setSelectedVendor((cur) => (cur?.id === v.id ? null : v));
                          }}
                        >
                          {v.name}
                        </button>
                      </td>
                      <td {...stylex.props(styles.td, styles.cap)}>{v.trade ?? "—"}</td>
                      <td {...stylex.props(styles.td, styles.cap)}>{v.type}</td>
                      <td {...stylex.props(styles.td)}>
                        {ins ? <Pill tone={ins.expired ? "danger" : "default"}>{ins.label}</Pill> : "—"}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </Card>

          {selectedVendor && (
            <VendorHistoryDrawer
              vendor={selectedVendor}
              token={token}
              onClose={() => setSelectedVendor(null)}
            />
          )}
        </>
      )}
    </div>
  );
}
