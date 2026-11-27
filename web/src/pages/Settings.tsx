import * as stylex from "@stylexjs/stylex";
import { useEffect, useMemo, useState, type ComponentType } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { Card, CardHeader, CardTitle } from "../components/Card";
import { Pill } from "../components/Pill";
import { Plus, Mail, Calendar, Documents, Star, Shield, Finance } from "../components/icons";
import { Loading, EmptyState, ErrorState } from "../components/states";
import { useAuth } from "../state/AuthContext";
import { getMe } from "../services/auth";
import { ColourPicker } from "../components/ColourPicker";
import { ThemePickerCard } from "../components/ThemePicker";
import { createRole, deletePermission, deleteRole, getPermissions, getRoles, setPermission, type RuleInput } from "../services/roles";
import { getSystemStatus, getTenantPreferences, updateTenantPreferences, type IntegrationItem } from "../services/system";
import { ApiError } from "../services/http";
import { RbacBuilder } from "../features/rbac/RbacBuilder";
import { PermissionsMatrix } from "../features/rbac/PermissionsMatrix";
import { AuditLog } from "../features/audit/AuditLog";
import { WorkspaceCard } from "../features/integrations/WorkspaceCard";
import { Link } from "react-router-dom";

// "" = no explicit rule (the role falls back to default-deny / the '*' wildcard).
const LEVELS = ["", "none", "read", "write", "admin"] as const;
const labelFor = (l: string) => (l === "" ? "—" : l);
const DISPLAY_CURRENCIES = ["native", "GBP", "SGD", "USD", "EUR"] as const;

const styles = stylex.create({
  header: { marginBottom: "20px" },
  eyebrow: { fontSize: "11px", letterSpacing: "0.08em", textTransform: "uppercase", color: colors.ink3, marginBottom: "8px", fontWeight: 600 },
  title: { fontSize: "30px", fontWeight: 600, letterSpacing: "-0.02em", color: colors.ink },
  desc: { color: colors.ink3, marginTop: "6px", fontSize: "14px", maxWidth: "640px" },
  matrixScroll: { overflowX: "auto" },
  table: { width: "100%", borderCollapse: "collapse", fontSize: "13px" },
  th: { textAlign: "left", padding: "10px 12px", borderBottom: `1px solid ${colors.line}`, color: colors.ink3, fontWeight: 600, fontSize: "12px", textTransform: "capitalize" },
  thRole: { textAlign: "center" },
  td: { padding: "8px 12px", borderBottom: `1px solid ${colors.line}`, verticalAlign: "middle" },
  tdCell: { textAlign: "center" },
  res: { fontWeight: 500, color: colors.ink },
  field: { fontSize: "11.5px", color: colors.ink3 },
  select: { padding: "5px 8px", borderRadius: "7px", border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, fontSize: "12.5px", cursor: "pointer", minWidth: "72px" },
  locked: { fontSize: "12px", color: colors.ink3, fontStyle: "italic" },
  addRow: { display: "flex", gap: "8px", alignItems: "flex-end", flexWrap: "wrap", padding: "16px 0 4px" },
  addRowInset: { paddingLeft: "16px", paddingRight: "16px" },

  fieldGroup: { display: "flex", flexDirection: "column", gap: "4px" },
  fieldLabel: { fontSize: "11px", color: colors.ink3 },
  input: { padding: "7px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13px", width: "160px" },
  btn: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "8px 14px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px", fontWeight: 500 },
  rolesCard: { marginBottom: "24px" },
  roleRow: { display: "flex", alignItems: "center", gap: "10px", padding: "10px 16px", borderTop: `1px solid ${colors.line}` },
  grow: { flex: 1 },
  roleName: { fontWeight: 600, fontSize: "13px", color: colors.ink },
  roleDesc: { fontSize: "12px", color: colors.ink3, marginTop: "2px" },
  sysPill: { marginLeft: "8px", fontSize: "10px", textTransform: "uppercase", letterSpacing: "0.06em", color: colors.ink3, border: `1px solid ${colors.line}`, borderRadius: radius.sm, padding: "1px 6px" },
  delBtn: { padding: "5px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.danger, cursor: "pointer", fontSize: "12.5px" },
  err: { fontSize: "12.5px", color: colors.danger, padding: "8px 16px" },
  modeBar: { display: "flex", gap: "4px", padding: "4px", borderRadius: radius.md, backgroundColor: colors.bgSunken, marginBottom: "20px", width: "fit-content" },
  modeTab: { appearance: "none", border: 0, background: "transparent", color: colors.ink3, padding: "7px 14px", borderRadius: radius.sm, fontSize: "13px", fontWeight: 500, cursor: "pointer" },
  modeTabActive: { backgroundColor: colors.bgElev, color: colors.ink },
  tabBar: { display: "flex", gap: "4px", borderBottom: `1px solid ${colors.line}`, marginBottom: "24px", flexWrap: "wrap" },
  tab: { appearance: "none", border: 0, background: "transparent", color: colors.ink3, padding: "10px 14px", borderBottom: "2px solid transparent", marginBottom: "-1px", fontSize: "13.5px", cursor: "pointer" },
  tabActive: { color: colors.ink, borderBottomColor: colors.accent, fontWeight: 500 },
  subHead: { marginBottom: "16px" },
  subTitle: { fontSize: "18px", fontWeight: 600, color: colors.ink },
  grid2: { display: "grid", gridTemplateColumns: "1fr 1fr", gap: "16px", alignItems: "start", "@media (max-width: 860px)": { gridTemplateColumns: "1fr" } },
  prefBlock: { marginBottom: "16px" },
  integrationsStack: { display: "flex", flexDirection: "column", gap: "16px" },
  pad: { padding: "22px 24px" },
  cardLabel: { fontSize: "11px", letterSpacing: "0.08em", textTransform: "uppercase", color: colors.ink3, fontWeight: 600, marginBottom: "16px" },
  sysRow: { display: "flex", alignItems: "center", gap: "12px", padding: "12px 14px", backgroundColor: colors.bgSunken, borderRadius: radius.md, marginBottom: "8px" },
  sysName: { flex: 1, minWidth: 0 },
  sysTitle: { fontSize: "13px", fontWeight: 500, color: colors.ink },
  sysStatus: { fontSize: "11.5px", color: colors.ink3, marginTop: "1px" },
  metaGrid: { display: "grid", gridTemplateColumns: "auto 1fr", rowGap: "12px", columnGap: "18px", alignItems: "baseline" },
  dt: { fontSize: "13px", color: colors.ink2 },
  dd: { fontSize: "13px", color: colors.ink, textAlign: "right", fontVariantNumeric: "tabular-nums" },
  prefFormRow: { display: "grid", gridTemplateColumns: "1fr 140px", gap: "12px", alignItems: "center", marginBottom: "10px" },
  prefInput: { padding: "6px 9px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13px", width: "100%", boxSizing: "border-box", textAlign: "right", fontVariantNumeric: "tabular-nums" },
  prefInputLeft: { textAlign: "left" },
  prefFooter: { display: "flex", alignItems: "center", justifyContent: "flex-end", gap: "10px", marginTop: "14px", paddingTop: "12px", borderTop: `1px solid ${colors.line}` },
  savedNote: { fontSize: "12.5px", color: colors.positive, fontWeight: 500 },
});

const ICON_FOR_KEY: Record<string, ComponentType<{ size?: number }>> = {
  gmail: Mail,
  calendar: Calendar,
  s3: Documents,
  banking: Finance,
  ses: Mail,
  cognito: Shield,
  onepassword: Star,
};

function pillForState(state: IntegrationItem["state"]) {
  if (state === "connected") return <Pill tone="positive">Connected</Pill>;
  if (state === "local") return <Pill tone="accent">Local</Pill>;
  return <Pill>Not set</Pill>;
}

const isRoot = (role: string, resource: string, field: string | null) =>
  role === "principal" && resource === "*" && field == null;

export function Settings() {
  const { token, can } = useAuth();
  const meQ = useQuery({ queryKey: ["me", token], queryFn: () => getMe(token) });
  const qc = useQueryClient();
  const isAdmin = can("*", "admin");
  const roles = useQuery({ queryKey: ["roles", token], queryFn: () => getRoles(token), enabled: isAdmin });
  const perms = useQuery({ queryKey: ["permissions", token], queryFn: () => getPermissions(token), enabled: isAdmin });

  const [tab, setTab] = useState<"integrations" | "permissions" | "preferences" | "audit">("permissions");
  const [mode, setMode] = useState<"builder" | "scope" | "matrix">("builder");
  const [draft, setDraft] = useState({ role: "", resource: "", field: "", level: "read" });
  const [newRole, setNewRole] = useState({ name: "", description: "" });

  const statusQ = useQuery({
    queryKey: ["system-status", token],
    queryFn: () => getSystemStatus(token),
    enabled: isAdmin && (tab === "integrations" || tab === "preferences"),
  });
  const prefsQ = useQuery({
    queryKey: ["tenant-preferences", token],
    queryFn: () => getTenantPreferences(token),
    enabled: isAdmin && tab === "preferences",
  });

  // Editable financial & vault preference state backed by PostgreSQL
  const [gbpMajor, setGbpMajor] = useState("1500");
  const [sgdMajor, setSgdMajor] = useState("2500");
  const [displayCurrency, setDisplayCurrency] = useState("native");
  const [variancePct, setVariancePct] = useState("15");
  const [reminderDays, setReminderDays] = useState("5");
  const [vaultNames, setVaultNames] = useState("");
  const [prefsSaved, setPrefsSaved] = useState(false);

  useEffect(() => {
    if (!prefsQ.data) return;
    setGbpMajor(String(Math.round(prefsQ.data.approvalThresholdGbpMinor / 100)));
    setSgdMajor(String(Math.round(prefsQ.data.approvalThresholdSgdMinor / 100)));
    setDisplayCurrency(prefsQ.data.displayCurrency);
    setVariancePct(String(prefsQ.data.varianceFlagPct));
    setReminderDays(String(prefsQ.data.billReminderDays));
    setVaultNames(prefsQ.data.onepasswordVaults.join(", "));
  }, [prefsQ.data]);

  const savePrefsMut = useMutation({
    mutationFn: () =>
      updateTenantPreferences(token, {
        approvalThresholdGbpMinor: Math.max(0, Math.round(Number(gbpMajor || "0") * 100)),
        approvalThresholdSgdMinor: Math.max(0, Math.round(Number(sgdMajor || "0") * 100)),
        displayCurrency,
        varianceFlagPct: Math.min(100, Math.max(1, Number.parseInt(variancePct || "15", 10) || 15)),
        billReminderDays: Math.min(60, Math.max(0, Number.parseInt(reminderDays || "5", 10) || 5)),
        onepasswordVaults: vaultNames
          .split(",")
          .map((s) => s.trim())
          .filter(Boolean),
      }),
    onSuccess: () => {
      setPrefsSaved(true);
      setTimeout(() => setPrefsSaved(false), 2000);
      qc.invalidateQueries({ queryKey: ["tenant-preferences"] });
      qc.invalidateQueries({ queryKey: ["system-status"] });
    },
  });

  const invalidate = () => qc.invalidateQueries({ queryKey: ["permissions"] });
  const invalidateRoles = () => {
    qc.invalidateQueries({ queryKey: ["roles"] });
    qc.invalidateQueries({ queryKey: ["permissions"] });
  };
  const setMut = useMutation({ mutationFn: (r: RuleInput) => setPermission(token, r), onSuccess: invalidate });
  const delMut = useMutation({
    mutationFn: (r: { role: string; resource: string; field: string | null }) => deletePermission(token, r.role, r.resource, r.field),
    onSuccess: invalidate,
  });
  const createMut = useMutation({
    mutationFn: () => createRole(token, newRole.name.trim(), newRole.description.trim() || null),
    onSuccess: () => { setNewRole({ name: "", description: "" }); invalidateRoles(); },
  });
  const deleteRoleMut = useMutation({ mutationFn: (name: string) => deleteRole(token, name), onSuccess: invalidateRoles });

  const rows = useMemo(() => {
    const seen = new Map<string, { resource: string; field: string | null }>();
    for (const r of perms.data ?? []) {
      const k = `${r.resource}|${r.field ?? ""}`;
      if (!seen.has(k)) seen.set(k, { resource: r.resource, field: r.field });
    }
    return [...seen.values()].sort((a, b) => a.resource.localeCompare(b.resource) || (a.field ?? "").localeCompare(b.field ?? ""));
  }, [perms.data]);

  const levelAt = (role: string, resource: string, field: string | null) =>
    perms.data?.find((r) => r.role === role && r.resource === resource && (r.field ?? "") === (field ?? ""))?.level ?? "";

  const onCell = (role: string, resource: string, field: string | null, value: string) => {
    if (value === "") delMut.mutate({ role, resource, field });
    else setMut.mutate({ role, resource, field, level: value });
  };

  const addDraft = () => {
    if (!draft.role || !draft.resource.trim()) return;
    setMut.mutate(
      { role: draft.role, resource: draft.resource.trim(), field: draft.field.trim() || null, level: draft.level },
      { onSuccess: () => { invalidate(); setDraft({ role: "", resource: "", field: "", level: "read" }); } },
    );
  };

  if (!isAdmin)
    return (
      <div>
        <header {...stylex.props(styles.header)}>
          <div {...stylex.props(styles.eyebrow)}>Finance &amp; system · access control</div>
          <h1 {...stylex.props(styles.title)}>Roles &amp; permissions</h1>
        </header>
        <EmptyState title="Administrators only">Only an administrator can manage roles and permissions.</EmptyState>
      </div>
    );

  return (
    <div>
      <header {...stylex.props(styles.header)}>
        <div {...stylex.props(styles.eyebrow)}>System · settings</div>
        <h1 {...stylex.props(styles.title)}>Settings</h1>
      </header>

      <div {...stylex.props(styles.tabBar)} role="tablist" aria-label="Settings sections">
        {([["integrations", "Integrations"], ["permissions", "Permissions"], ["preferences", "Preferences"], ["audit", "Audit log"]] as const).map(([k, label]) => (
          <button key={k} type="button" role="tab" aria-selected={tab === k} {...stylex.props(styles.tab, tab === k && styles.tabActive)} onClick={() => setTab(k)}>{label}</button>
        ))}
      </div>

      {tab === "integrations" && (
        <div {...stylex.props(styles.integrationsStack)}>
          <WorkspaceCard />
          {statusQ.isPending ? (
            <Loading label="Checking live integrations…" />
          ) : statusQ.isError ? (
            <ErrorState error={statusQ.error} />
          ) : (
            <div {...stylex.props(styles.grid2)}>
              <Card style={styles.pad}>
                <div {...stylex.props(styles.cardLabel)}>Live integration status</div>
                {statusQ.data.integrations.map((c) => {
                  const Ico = ICON_FOR_KEY[c.key] ?? Star;
                  return (
                    <div key={c.key} {...stylex.props(styles.sysRow)} data-testid="integration-row">
                      <Ico size={16} />
                      <div {...stylex.props(styles.sysName)}>
                        <div {...stylex.props(styles.sysTitle)}>{c.name}</div>
                        <div {...stylex.props(styles.sysStatus)}>{c.status}</div>
                      </div>
                      {pillForState(c.state)}
                    </div>
                  );
                })}
              </Card>
              <Card style={styles.pad}>
                <div {...stylex.props(styles.cardLabel)}>Workspace &amp; runtime</div>
                <dl {...stylex.props(styles.metaGrid)}>
                  <dt {...stylex.props(styles.dt)}>Workspace</dt>
                  <dd {...stylex.props(styles.dd)}>{statusQ.data.runtime.tenantName} ({statusQ.data.runtime.tenantSlug})</dd>
                  <dt {...stylex.props(styles.dt)}>Environment</dt>
                  <dd {...stylex.props(styles.dd)}>{statusQ.data.runtime.environment}</dd>
                  <dt {...stylex.props(styles.dt)}>Database</dt>
                  <dd {...stylex.props(styles.dd)}>{statusQ.data.runtime.postgresVersion}</dd>
                  <dt {...stylex.props(styles.dt)}>Schema</dt>
                  <dd {...stylex.props(styles.dd)}>{statusQ.data.runtime.schemaVersion}</dd>
                  <dt {...stylex.props(styles.dt)}>Object store</dt>
                  <dd {...stylex.props(styles.dd)}>{statusQ.data.runtime.s3Bucket} · {statusQ.data.runtime.s3Region}</dd>
                  <dt {...stylex.props(styles.dt)}>Authentication</dt>
                  <dd {...stylex.props(styles.dd)}>{statusQ.data.runtime.authMode}</dd>
                </dl>
              </Card>
            </div>
          )}
        </div>
      )}

      {tab === "preferences" && (
        <>
          <div {...stylex.props(styles.prefBlock)}>
            <Card style={styles.pad}>
              <div {...stylex.props(styles.cardLabel)}>Account &amp; multi-login sign-in</div>
              <div {...stylex.props(styles.sysRow)}>
                <Shield size={16} />
                <div {...stylex.props(styles.sysName)}>
                  <div {...stylex.props(styles.sysTitle)}>Connected sign-in methods (Google, Apple, OIDC / SAML)</div>
                  <div {...stylex.props(styles.sysStatus)}>
                    Associate multiple login providers with your account so you can sign in with any of them.
                  </div>
                </div>
                <Link to="/account" {...stylex.props(styles.btn)} data-testid="settings-open-account">
                  Manage logins
                </Link>
              </div>
            </Card>
          </div>
          <div {...stylex.props(styles.prefBlock)}>
            <ThemePickerCard />
          </div>
          {meQ.data && (
            <div {...stylex.props(styles.prefBlock)}>
              <ColourPicker name={meQ.data.name} current={meQ.data.colour} />
            </div>
          )}
          {prefsQ.isPending || statusQ.isPending ? (
            <Loading label="Loading workspace preferences…" />
          ) : prefsQ.isError ? (
            <ErrorState error={prefsQ.error} />
          ) : statusQ.isError ? (
            <ErrorState error={statusQ.error} />
          ) : (
            <div {...stylex.props(styles.grid2)}>
              <Card style={styles.pad}>
                <div {...stylex.props(styles.cardLabel)}>Financial &amp; vault policy</div>
                <div {...stylex.props(styles.prefFormRow)}>
                  <label htmlFor="pref-gbp" {...stylex.props(styles.dt)}>Approval threshold · UK</label>
                  <input id="pref-gbp" type="number" min={0} aria-label="Approval threshold UK in GBP" {...stylex.props(styles.prefInput)} value={gbpMajor} onChange={(e) => setGbpMajor(e.target.value)} />
                </div>
                <div {...stylex.props(styles.prefFormRow)}>
                  <label htmlFor="pref-sgd" {...stylex.props(styles.dt)}>Approval threshold · SG</label>
                  <input id="pref-sgd" type="number" min={0} aria-label="Approval threshold SG in SGD" {...stylex.props(styles.prefInput)} value={sgdMajor} onChange={(e) => setSgdMajor(e.target.value)} />
                </div>
                <div {...stylex.props(styles.prefFormRow)}>
                  <label htmlFor="pref-ccy" {...stylex.props(styles.dt)}>Display currency</label>
                  <select id="pref-ccy" {...stylex.props(styles.select)} value={displayCurrency} onChange={(e) => setDisplayCurrency(e.target.value)}>
                    {DISPLAY_CURRENCIES.map((c) => (
                      <option key={c} value={c}>{c === "native" ? "Native (no FX)" : c}</option>
                    ))}
                  </select>
                </div>
                <div {...stylex.props(styles.prefFormRow)}>
                  <label htmlFor="pref-var" {...stylex.props(styles.dt)}>Variance flag (±%)</label>
                  <input id="pref-var" type="number" min={1} max={100} {...stylex.props(styles.prefInput)} value={variancePct} onChange={(e) => setVariancePct(e.target.value)} />
                </div>
                <div {...stylex.props(styles.prefFormRow)}>
                  <label htmlFor="pref-rem" {...stylex.props(styles.dt)}>Bill lead reminders (days)</label>
                  <input id="pref-rem" type="number" min={0} max={60} {...stylex.props(styles.prefInput)} value={reminderDays} onChange={(e) => setReminderDays(e.target.value)} />
                </div>
                <div {...stylex.props(styles.fieldGroup)}>
                  <label htmlFor="pref-vaults" {...stylex.props(styles.dt)}>1Password vault references (comma-separated)</label>
                  <input
                    id="pref-vaults"
                    type="text"
                    {...stylex.props(styles.prefInput, styles.prefInputLeft)}
                    placeholder="e.g. Wardian, Singapore"
                    value={vaultNames}
                    onChange={(e) => setVaultNames(e.target.value)}
                  />
                </div>
                <div {...stylex.props(styles.prefFooter)}>
                  {prefsSaved && <span {...stylex.props(styles.savedNote)}>✓ Saved</span>}
                  <button
                    type="button"
                    {...stylex.props(styles.btn)}
                    disabled={savePrefsMut.isPending}
                    data-testid="save-tenant-prefs"
                    onClick={() => savePrefsMut.mutate()}
                  >
                    {savePrefsMut.isPending ? "Saving…" : "Save policy"}
                  </button>
                </div>
              </Card>

              <Card style={styles.pad}>
                <div {...stylex.props(styles.cardLabel)}>Security &amp; data posture</div>
                <dl {...stylex.props(styles.metaGrid)}>
                  <dt {...stylex.props(styles.dt)}>Authentication</dt>
                  <dd {...stylex.props(styles.dd)}>{statusQ.data.security.authMode}</dd>
                  <dt {...stylex.props(styles.dt)}>MFA policy</dt>
                  <dd {...stylex.props(styles.dd)}>{statusQ.data.security.mfaPolicy}</dd>
                  <dt {...stylex.props(styles.dt)}>Active workspace users</dt>
                  <dd {...stylex.props(styles.dd)}>{statusQ.data.security.activeUsers}</dd>
                  <dt {...stylex.props(styles.dt)}>Linked Cognito identities</dt>
                  <dd {...stylex.props(styles.dd)}>{statusQ.data.security.linkedIdentities}</dd>
                  <dt {...stylex.props(styles.dt)}>Append-only audit entries</dt>
                  <dd {...stylex.props(styles.dd)}>{statusQ.data.security.auditEntries.toLocaleString()}</dd>
                  <dt {...stylex.props(styles.dt)}>Immutable S3 originals</dt>
                  <dd {...stylex.props(styles.dd)}>{statusQ.data.security.immutableDocuments.toLocaleString()}</dd>
                </dl>
              </Card>
            </div>
          )}
        </>
      )}

      {tab === "audit" && <AuditLog />}

      {tab === "permissions" && (
        <div {...stylex.props(styles.subHead)}>
          <h2 {...stylex.props(styles.subTitle)}>Roles &amp; permissions</h2>
          <p {...stylex.props(styles.desc)}>
            Compose reusable <strong>permission sets</strong> from individual actions, build <strong>roles</strong> (with
            inheritance), nest <strong>teams</strong>, and assign people — then preview exactly what each person can do.
            The server enforces every grant; each change is audited.
          </p>
        </div>
      )}

      {tab === "permissions" && (
        <div {...stylex.props(styles.modeBar)} role="tablist" aria-label="Access control mode">
          <button type="button" role="tab" aria-selected={mode === "builder"} {...stylex.props(styles.modeTab, mode === "builder" && styles.modeTabActive)} onClick={() => setMode("builder")}>
            Builder
          </button>
          <button type="button" role="tab" aria-selected={mode === "scope"} {...stylex.props(styles.modeTab, mode === "scope" && styles.modeTabActive)} onClick={() => setMode("scope")}>
            Access &amp; property scope
          </button>
          <button type="button" role="tab" aria-selected={mode === "matrix"} {...stylex.props(styles.modeTab, mode === "matrix" && styles.modeTabActive)} onClick={() => setMode("matrix")}>
            Advanced matrix
          </button>
        </div>
      )}

      {tab === "permissions" && mode === "builder" && <RbacBuilder />}
      {tab === "permissions" && mode === "scope" && <PermissionsMatrix />}

      {tab === "permissions" && mode === "matrix" && (<>
      <Card style={styles.rolesCard}>
        <CardHeader><CardTitle>Roles</CardTitle></CardHeader>
        {roles.isPending ? <Loading /> : roles.isError ? <ErrorState error={roles.error} /> : (
          <div>
            {roles.data.map((r) => (
              <div key={r.name} {...stylex.props(styles.roleRow)}>
                <div {...stylex.props(styles.grow)}>
                  <span {...stylex.props(styles.roleName)}>{r.name}</span>
                  {r.isSystem && <span {...stylex.props(styles.sysPill)}>system</span>}
                  {r.description && <div {...stylex.props(styles.roleDesc)}>{r.description}</div>}
                </div>
                {!r.isSystem && (
                  <button
                    type="button"
                    {...stylex.props(styles.delBtn)}
                    aria-label={`Delete role ${r.name}`}
                    disabled={deleteRoleMut.isPending}
                    onClick={() => { if (window.confirm(`Delete the "${r.name}" role and its permissions?`)) deleteRoleMut.mutate(r.name); }}
                  >
                    Delete
                  </button>
                )}
              </div>
            ))}
            {deleteRoleMut.isError && (
              <div {...stylex.props(styles.err)} role="alert">
                {deleteRoleMut.error instanceof ApiError ? deleteRoleMut.error.detail : "Couldn't delete the role."}
              </div>
            )}
            <div {...stylex.props(styles.addRow, styles.addRowInset)}>
              <div {...stylex.props(styles.fieldGroup)}>
                <label {...stylex.props(styles.fieldLabel)} htmlFor="new-role-name">New role</label>
                <input id="new-role-name" {...stylex.props(styles.input)} placeholder="e.g. Chef" value={newRole.name} onChange={(e) => setNewRole({ ...newRole, name: e.target.value })} />
              </div>
              <div {...stylex.props(styles.fieldGroup)}>
                <label {...stylex.props(styles.fieldLabel)} htmlFor="new-role-desc">Description (optional)</label>
                <input id="new-role-desc" {...stylex.props(styles.input)} placeholder="what they can do" value={newRole.description} onChange={(e) => setNewRole({ ...newRole, description: e.target.value })} />
              </div>
              <button type="button" {...stylex.props(styles.btn)} disabled={!newRole.name.trim() || createMut.isPending} onClick={() => createMut.mutate()}>
                <Plus size={14} /> Add role
              </button>
            </div>
            {createMut.isError && (
              <div {...stylex.props(styles.err)} role="alert">
                {createMut.error instanceof ApiError ? createMut.error.detail : "Couldn't create the role."}
              </div>
            )}
          </div>
        )}
      </Card>

      <Card>
        <CardHeader><CardTitle>Permission matrix</CardTitle></CardHeader>
        {perms.isPending || roles.isPending ? <Loading />
          : perms.isError ? <ErrorState error={perms.error} />
          : roles.isError ? <ErrorState error={roles.error} />
          : (
            <div {...stylex.props(styles.matrixScroll)}>
            <table {...stylex.props(styles.table)}>
              <thead>
                <tr>
                  <th {...stylex.props(styles.th)} scope="col">Resource</th>
                  {roles.data.map((r) => (
                    <th key={r.name} {...stylex.props(styles.th, styles.thRole)} scope="col" title={r.description ?? undefined}>{r.name}</th>
                  ))}
                </tr>
              </thead>
              <tbody>
                {rows.map(({ resource, field }) => (
                  <tr key={`${resource}|${field ?? ""}`}>
                    <th {...stylex.props(styles.td)} scope="row">
                      <span {...stylex.props(styles.res)}>{resource}</span>
                      {field && <span {...stylex.props(styles.field)}> · {field}</span>}
                    </th>
                    {roles.data.map((role) => {
                      const v = levelAt(role.name, resource, field);
                      const locked = isRoot(role.name, resource, field);
                      return (
                        <td key={role.name} {...stylex.props(styles.td, styles.tdCell)}>
                          {locked ? (
                            <span {...stylex.props(styles.locked)} title="The root admin grant is protected">admin 🔒</span>
                          ) : (
                            <select
                              {...stylex.props(styles.select)}
                              aria-label={`${role.name} · ${resource}${field ? ` · ${field}` : ""}`}
                              value={v}
                              onChange={(e) => onCell(role.name, resource, field, e.target.value)}
                            >
                              {LEVELS.map((l) => <option key={l || "none-rule"} value={l}>{labelFor(l)}</option>)}
                            </select>
                          )}
                        </td>
                      );
                    })}
                  </tr>
                ))}
              </tbody>
            </table>
            </div>
          )}

        {roles.data && (
          <div {...stylex.props(styles.addRow)}>
            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.fieldLabel)} htmlFor="add-role">Role</label>
              <select id="add-role" {...stylex.props(styles.select)} value={draft.role} onChange={(e) => setDraft({ ...draft, role: e.target.value })}>
                <option value="">Choose…</option>
                {roles.data.map((r) => <option key={r.name} value={r.name}>{r.name}</option>)}
              </select>
            </div>
            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.fieldLabel)} htmlFor="add-resource">Resource</label>
              <input id="add-resource" {...stylex.props(styles.input)} placeholder="e.g. asset" value={draft.resource} onChange={(e) => setDraft({ ...draft, resource: e.target.value })} />
            </div>
            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.fieldLabel)} htmlFor="add-field">Field (optional)</label>
              <input id="add-field" {...stylex.props(styles.input)} placeholder="e.g. market_value" value={draft.field} onChange={(e) => setDraft({ ...draft, field: e.target.value })} />
            </div>
            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.fieldLabel)} htmlFor="add-level">Level</label>
              <select id="add-level" {...stylex.props(styles.select)} value={draft.level} onChange={(e) => setDraft({ ...draft, level: e.target.value })}>
                {["none", "read", "write", "admin"].map((l) => <option key={l} value={l}>{l}</option>)}
              </select>
            </div>
            <button type="button" {...stylex.props(styles.btn)} disabled={!draft.role || !draft.resource.trim() || setMut.isPending} onClick={addDraft}>
              <Plus size={14} /> Add rule
            </button>
          </div>
        )}
      </Card>
      </>)}
    </div>
  );
}
