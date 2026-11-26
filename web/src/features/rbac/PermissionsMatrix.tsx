import * as stylex from "@stylexjs/stylex";
import { Fragment, useMemo, useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Card } from "../../components/Card";
import { Check, Globe, Lock, Pin, Sparkle } from "../../components/icons";
import { Loading, ErrorState } from "../../components/states";
import { useAuth } from "../../state/AuthContext";
import { getPermissions, getRoles, setPermission, type RoleDef, type Rule } from "../../services/roles";
import { listProperties, type Property } from "../../services/properties";
import { listPeople } from "../../services/people";

type AccessLevel = "none" | "read" | "write" | "admin";
const CYCLE: AccessLevel[] = ["none", "read", "write", "admin"];

type ModuleRow = {
  key: string;
  name: string;
  group: string;
  resource: string;
  field: string | null;
  restricted?: boolean;
};

/** Canonical grouped modules (design: `input/data.jsx` + `input/views/stubs.jsx`) mapped to live backend resources. */
const MODULES: ModuleRow[] = [
  { key: "dashboard", name: "Dashboard", group: "Overview", resource: "dashboard", field: null },
  { key: "triage", name: "Triage (agent)", group: "Overview", resource: "agent", field: null },
  { key: "properties", name: "Properties · Bibles", group: "Operations", resource: "property", field: null },
  { key: "tasks", name: "Tasks", group: "Operations", resource: "task", field: null },
  { key: "calendar", name: "Calendar", group: "Operations", resource: "calendar", field: null },
  { key: "maintenance", name: "Maintenance plans", group: "Operations", resource: "maintenance", field: null },
  { key: "lists", name: "Lists · grocery", group: "Operations", resource: "list", field: null },
  { key: "supplies", name: "Supplies · stock", group: "Operations", resource: "product", field: null },
  { key: "people", name: "People · HR", group: "Records", resource: "person", field: null },
  { key: "vendors", name: "Vendors", group: "Records", resource: "vendor", field: null },
  { key: "documents", name: "Documents · index", group: "Records", resource: "document", field: null },
  { key: "assets", name: "Inventory & vehicles", group: "Inventory", resource: "asset", field: null },
  { key: "asset_events", name: "Lifecycle events", group: "Inventory", resource: "asset_event", field: null },
  { key: "valuations", name: "Asset valuations", group: "Inventory", resource: "asset", field: "market_value", restricted: true },
  { key: "finance_bills", name: "Bills & pay queue", group: "Finance", resource: "bill", field: null },
  { key: "finance_expenses", name: "Expenses & budgets", group: "Finance", resource: "expense", field: null },
  { key: "ledger", name: "General ledger", group: "Finance", resource: "ledger", field: null, restricted: true },
  { key: "wealth", name: "Private wealth", group: "Finance", resource: "wealth", field: null, restricted: true },
  { key: "backup", name: "Backup & restore", group: "System", resource: "backup", field: null, restricted: true },
];

const ROLE_TINTS: Record<string, "accent" | "warn" | "info" | "positive"> = {
  principal: "accent",
  manager: "warn",
  property_scoped_manager: "info",
  staff: "positive",
};

const styles = stylex.create({
  stack: { display: "flex", flexDirection: "column", gap: "20px" },
  legendCard: { padding: "24px 26px" },
  titleRow: { display: "flex", alignItems: "center", gap: "8px", marginBottom: "8px" },
  lockAccent: { color: colors.accent, display: "inline-flex" },
  h2: { fontSize: "18px", fontWeight: 600, letterSpacing: "-0.015em", color: colors.ink },
  lead: { color: colors.ink3, fontSize: "13.5px", lineHeight: 1.55, maxWidth: "720px", marginBottom: "18px" },
  legendRow: { display: "flex", alignItems: "center", gap: "14px", flexWrap: "wrap" },
  legendScopeRow: {
    display: "flex",
    alignItems: "center",
    gap: "16px",
    flexWrap: "wrap",
    marginTop: "12px",
    paddingTop: "12px",
    borderTop: `1px solid ${colors.line}`,
  },
  legendItem: { display: "flex", alignItems: "center", gap: "8px" },
  small: { fontSize: "12px", color: colors.ink3 },
  spacer: { flex: 1 },
  // level badges
  lvlBase: {
    padding: "4px 12px",
    borderRadius: "6px",
    fontSize: "11.5px",
    fontWeight: 600,
    minWidth: "62px",
    cursor: "pointer",
    textAlign: "center",
    borderWidth: "1px",
    borderStyle: "solid",
    transition: "all .15s ease",
  },
  lvlLegend: { padding: "3px 10px", minWidth: "auto", cursor: "default" },
  lvlNone: { backgroundColor: colors.bgSunken, color: colors.ink4, borderColor: colors.line },
  lvlRead: { backgroundColor: colors.bgSunken, color: colors.ink2, borderColor: colors.lineStrong },
  lvlWrite: { backgroundColor: colors.accentSoft, color: colors.accent, borderColor: "transparent" },
  lvlAdmin: { backgroundColor: colors.ink, color: colors.bg, borderColor: "transparent" },
  lvlLocked: { cursor: "default", opacity: 0.9 },
  // scope chips
  scopeChip: {
    display: "inline-flex",
    alignItems: "center",
    gap: "4px",
    backgroundColor: "transparent",
    color: colors.ink3,
    padding: "2px 7px",
    borderRadius: "5px",
    fontSize: "10.5px",
    fontWeight: 500,
    borderWidth: "1px",
    borderStyle: "solid",
    borderColor: colors.line,
    cursor: "pointer",
    whiteSpace: "nowrap",
    transition: "all .15s ease",
  },
  scopeChipScoped: { color: colors.ink2, fontWeight: 600, borderColor: colors.lineStrong },
  scopeChipStatic: { cursor: "default" },
  // table card
  matrixCard: { padding: 0, overflow: "hidden" },
  scroll: { overflowX: "auto" },
  table: { width: "100%", borderCollapse: "collapse", minWidth: "820px" },
  thModule: {
    textAlign: "left",
    padding: "16px 20px",
    position: "sticky",
    left: 0,
    backgroundColor: colors.bgElev,
    borderBottom: `1px solid ${colors.line}`,
    fontSize: "11px",
    fontWeight: 600,
    color: colors.ink4,
    letterSpacing: "0.06em",
    textTransform: "uppercase",
    zIndex: 2,
    minWidth: "240px",
  },
  thRole: {
    padding: "14px 12px",
    borderBottom: `1px solid ${colors.line}`,
    minWidth: "140px",
    textAlign: "left",
  },
  roleHead: { display: "flex", alignItems: "center", gap: "8px" },
  roleAvatar: {
    width: "24px",
    height: "24px",
    borderRadius: "999px",
    display: "grid",
    placeItems: "center",
    fontSize: "10px",
    fontWeight: 600,
    flexShrink: 0,
    backgroundColor: colors.accent,
    color: colors.accentInk,
  },
  roleAvatarWarn: { backgroundColor: colors.warn, color: "#fff" },
  roleAvatarInfo: { backgroundColor: colors.info, color: "#fff" },
  roleAvatarPos: { backgroundColor: colors.positive, color: "#fff" },
  roleTitle: { fontSize: "12.5px", fontWeight: 600, color: colors.ink, textTransform: "capitalize" },
  rolePerson: { fontSize: "10.5px", color: colors.ink4 },
  groupHeaderTd: {
    padding: "16px 20px 6px",
    fontSize: "10.5px",
    fontWeight: 600,
    letterSpacing: "0.08em",
    textTransform: "uppercase",
    color: colors.ink4,
    backgroundColor: colors.bg,
  },
  tdModule: {
    padding: "10px 20px",
    position: "sticky",
    left: 0,
    backgroundColor: colors.bgElev,
    borderBottom: `1px solid ${colors.line}`,
    zIndex: 1,
  },
  modRow: { display: "flex", alignItems: "center", gap: "8px" },
  modName: { fontSize: "13px", fontWeight: 500, color: colors.ink },
  modLock: { color: colors.ink4, display: "inline-flex" },
  tdCell: { padding: "9px 12px", borderBottom: `1px solid ${colors.line}`, verticalAlign: "top" },
  cellCol: { display: "flex", flexDirection: "column", gap: "5px", alignItems: "flex-start" },
  // save bar
  footerCard: { padding: "14px 18px" },
  footerRow: { display: "flex", alignItems: "center", gap: "12px", flexWrap: "wrap" },
  sparkle: { color: colors.ink3, display: "inline-flex", flexShrink: 0 },
  footerCopy: { fontSize: "13px", color: colors.ink2 },
  btnGhost: {
    padding: "6px 12px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink2,
    cursor: "pointer",
    fontSize: "12.5px",
  },
  btnSave: {
    display: "inline-flex",
    alignItems: "center",
    gap: "6px",
    padding: "6px 13px",
    borderRadius: radius.sm,
    border: 0,
    backgroundColor: colors.accent,
    color: colors.accentInk,
    cursor: "pointer",
    fontSize: "12.5px",
    fontWeight: 500,
  },
});

const LEVEL_META: Record<AccessLevel, { label: string; desc: string }> = {
  none: { label: "—", desc: "No visibility" },
  read: { label: "Read", desc: "View only" },
  write: { label: "Write", desc: "Create + edit" },
  admin: { label: "Admin", desc: "Full · incl. delete" },
};

const levelStyleOf = (l: AccessLevel) =>
  l === "admin" ? styles.lvlAdmin : l === "write" ? styles.lvlWrite : l === "read" ? styles.lvlRead : styles.lvlNone;

const sameSet = (a: string[] | null, b: string[] | null): boolean => {
  const na = a && a.length > 0 ? [...a].sort().join(",") : "";
  const nb = b && b.length > 0 ? [...b].sort().join(",") : "";
  return na === nb;
};

/** Resolve effective `(level, propertyIds)` for `(role, resource, field)` matching backend `Authorizer` specificity. */
function resolveEffective(rules: Rule[], role: string, resource: string, field: string | null): { level: AccessLevel; propertyIds: string[] | null } {
  const exact = rules.find((r) => r.role === role && r.resource === resource && (r.field ?? null) === field);
  const resRule = field != null ? rules.find((r) => r.role === role && r.resource === resource && r.field == null) : undefined;
  const star = rules.find((r) => r.role === role && r.resource === "*" && r.field == null);
  const hit = exact ?? resRule ?? star;
  const lvl = (hit?.level as AccessLevel | undefined) ?? "none";
  const validLvl: AccessLevel = CYCLE.includes(lvl) ? lvl : "none";
  const pids = hit?.propertyIds && hit.propertyIds.length > 0 ? hit.propertyIds : null;
  return { level: validLvl, propertyIds: pids };
}

function roleHolderLabel(role: RoleDef, peopleNamesByRole: Map<string, string[]>): { subtitle: string; initials: string } {
  const defaults: Record<string, string> = {
    principal: "Flavian",
    manager: "Lorna",
    property_scoped_manager: "Scoped lead",
    staff: "Marcia · Siti",
  };
  const fromRoster = peopleNamesByRole.get(role.name.toLowerCase());
  const subtitle = (fromRoster && fromRoster.length > 0 ? fromRoster.join(" · ") : defaults[role.name]) ?? role.description ?? "Custom role";
  const first = subtitle.split(" · ")[0] ?? role.name;
  const initials = first.split(/\s+/).map((w) => w[0]?.toUpperCase() ?? "").join("").slice(0, 2) || role.name.slice(0, 2).toUpperCase();
  return { subtitle, initials };
}

/**
 * Interactive grouped permissions & per-grant property-scope matrix (design: `Kanzen.zip` `PermissionsMatrix`).
 * Click any access pill to cycle `— / Read / Write / Admin`; click the scope chip beneath an active grant to cycle
 * `All` vs individual properties (`Wardian`, `Singapore`, …), then save staged changes to `PUT /api/admin/permissions`.
 */
export function PermissionsMatrix() {
  const { token } = useAuth();
  const qc = useQueryClient();
  const rolesQ = useQuery({ queryKey: ["roles", token], queryFn: () => getRoles(token) });
  const permsQ = useQuery({ queryKey: ["permissions", token], queryFn: () => getPermissions(token) });
  const propsQ = useQuery({ queryKey: ["properties", token], queryFn: () => listProperties(token) });
  const peopleQ = useQuery({ queryKey: ["people", token], queryFn: () => listPeople(token), retry: false });

  const [levelEdits, setLevelEdits] = useState<Record<string, AccessLevel>>({});
  const [scopeEdits, setScopeEdits] = useState<Record<string, string[] | null>>({});

  const properties: Property[] = propsQ.data ?? [];
  const rules: Rule[] = permsQ.data ?? [];
  const roles: RoleDef[] = rolesQ.data ?? [];

  const peopleByRole = useMemo(() => {
    const m = new Map<string, string[]>();
    for (const p of peopleQ.data ?? []) {
      if (p.role) {
        const k = p.role.toLowerCase();
        m.set(k, [...(m.get(k) ?? []), p.name.split(" ")[0]]);
      }
    }
    return m;
  }, [peopleQ.data]);

  const groups = useMemo(() => {
    const out: [string, ModuleRow[]][] = [];
    for (const mod of MODULES) {
      const g = out.find(([name]) => name === mod.group);
      if (g) g[1].push(mod);
      else out.push([mod.group, [mod]]);
    }
    return out;
  }, []);

  const cellKey = (modKey: string, roleName: string) => `${modKey}::${roleName}`;

  const getLevel = (mod: ModuleRow, roleName: string): AccessLevel => {
    const k = cellKey(mod.key, roleName);
    return levelEdits[k] ?? resolveEffective(rules, roleName, mod.resource, mod.field).level;
  };

  const getScope = (mod: ModuleRow, roleName: string): string[] | null => {
    const k = cellKey(mod.key, roleName);
    if (k in scopeEdits) return scopeEdits[k];
    const eff = resolveEffective(rules, roleName, mod.resource, mod.field).propertyIds;
    if (!eff || (properties.length > 0 && eff.length >= properties.length)) return null;
    return eff;
  };

  const cycleLevel = (mod: ModuleRow, roleName: string) => {
    if (roleName === "principal") return; // root admin role stays protected from accidental lockout
    const k = cellKey(mod.key, roleName);
    const cur = getLevel(mod, roleName);
    const next = CYCLE[(CYCLE.indexOf(cur) + 1) % CYCLE.length];
    const base = resolveEffective(rules, roleName, mod.resource, mod.field).level;
    const updated = { ...levelEdits };
    if (next === base) delete updated[k];
    else updated[k] = next;
    setLevelEdits(updated);
  };

  const scopeOptions: (string[] | null)[] = useMemo(
    () => [null, ...properties.map((p) => [p.id])],
    [properties],
  );

  const cycleScope = (mod: ModuleRow, roleName: string) => {
    if (roleName === "principal" || scopeOptions.length <= 1) return;
    const k = cellKey(mod.key, roleName);
    const cur = getScope(mod, roleName);
    const idx = scopeOptions.findIndex((opt) => sameSet(opt, cur));
    const next = scopeOptions[(idx + 1) % scopeOptions.length];
    const base = resolveEffective(rules, roleName, mod.resource, mod.field).propertyIds;
    const updated = { ...scopeEdits };
    if (sameSet(next, base)) delete updated[k];
    else updated[k] = next;
    setScopeEdits(updated);
  };

  const scopeLabel = (scope: string[] | null): string => {
    if (!scope || scope.length === 0 || (properties.length > 0 && scope.length >= properties.length)) return "All";
    return scope.map((id) => properties.find((p) => p.id === id)?.name ?? id.slice(0, 6)).join(" + ");
  };

  const dirtyKeys = useMemo(
    () => Array.from(new Set([...Object.keys(levelEdits), ...Object.keys(scopeEdits)])),
    [levelEdits, scopeEdits],
  );
  const changeCount = dirtyKeys.length;

  const saveMut = useMutation({
    mutationFn: async () => {
      for (const k of dirtyKeys) {
        const [modKey, roleName] = k.split("::");
        const mod = MODULES.find((m) => m.key === modKey);
        if (!mod || !roleName) continue;
        const level = getLevel(mod, roleName);
        const scope = level === "none" ? null : getScope(mod, roleName);
        await setPermission(token, {
          role: roleName,
          resource: mod.resource,
          field: mod.field,
          level,
          propertyIds: scope,
        });
      }
    },
    onSuccess: () => {
      setLevelEdits({});
      setScopeEdits({});
      qc.invalidateQueries({ queryKey: ["permissions"] });
      qc.invalidateQueries({ queryKey: ["me"] });
    },
  });

  if (rolesQ.isPending || permsQ.isPending) return <Loading />;
  if (rolesQ.isError) return <ErrorState error={rolesQ.error} />;
  if (permsQ.isError) return <ErrorState error={permsQ.error} />;

  const examplePropName = properties[0]?.name ?? "Wardian";

  return (
    <div {...stylex.props(styles.stack)} data-testid="access-scope-matrix">
      <Card style={styles.legendCard}>
        <div {...stylex.props(styles.titleRow)}>
          <span {...stylex.props(styles.lockAccent)}><Lock size={16} /></span>
          <div {...stylex.props(styles.h2)}>Access &amp; property scope</div>
        </div>
        <div {...stylex.props(styles.lead)}>
          Permissions are enforced server-side on every request. Access and property scope are set together on every grant — a role can hold full access in one property and none in another, instead of carrying one blanket scope. Click a level to cycle access; click the chip beneath it to choose which properties that grant covers.
        </div>
        <div {...stylex.props(styles.legendRow)}>
          {CYCLE.map((lvl) => (
            <div key={lvl} {...stylex.props(styles.legendItem)}>
              <span {...stylex.props(styles.lvlBase, styles.lvlLegend, levelStyleOf(lvl))}>{LEVEL_META[lvl].label}</span>
              <span {...stylex.props(styles.small)}>{LEVEL_META[lvl].desc}</span>
            </div>
          ))}
          <span {...stylex.props(styles.spacer)} />
          <span {...stylex.props(styles.small)}>Click a level to cycle access</span>
        </div>
        <div {...stylex.props(styles.legendScopeRow)}>
          <div {...stylex.props(styles.legendItem)}>
            <span {...stylex.props(styles.scopeChip, styles.scopeChipStatic)}><Globe size={10} />All</span>
            <span {...stylex.props(styles.small)}>Grant applies to every property</span>
          </div>
          <div {...stylex.props(styles.legendItem)}>
            <span {...stylex.props(styles.scopeChip, styles.scopeChipScoped, styles.scopeChipStatic)}><Pin size={10} />{examplePropName}</span>
            <span {...stylex.props(styles.small)}>Scoped to a single property</span>
          </div>
          <span {...stylex.props(styles.spacer)} />
          <span {...stylex.props(styles.small)}>Click a scope chip to cycle</span>
        </div>
      </Card>

      <Card style={styles.matrixCard}>
        <div {...stylex.props(styles.scroll)}>
          <table {...stylex.props(styles.table)}>
            <thead>
              <tr>
                <th {...stylex.props(styles.thModule)} scope="col">Module</th>
                {roles.map((r) => {
                  const holder = roleHolderLabel(r, peopleByRole);
                  const tint = ROLE_TINTS[r.name];
                  return (
                    <th key={r.name} {...stylex.props(styles.thRole)} scope="col">
                      <div {...stylex.props(styles.roleHead)}>
                        <span
                          {...stylex.props(
                            styles.roleAvatar,
                            tint === "warn" && styles.roleAvatarWarn,
                            tint === "info" && styles.roleAvatarInfo,
                            tint === "positive" && styles.roleAvatarPos,
                          )}
                        >
                          {holder.initials}
                        </span>
                        <div>
                          <div {...stylex.props(styles.roleTitle)}>{r.name.replace(/_/g, " ")}</div>
                          <div {...stylex.props(styles.rolePerson)}>{holder.subtitle}</div>
                        </div>
                      </div>
                    </th>
                  );
                })}
              </tr>
            </thead>
            <tbody>
              {groups.map(([group, mods]) => (
                <Fragment key={group}>
                  <tr>
                    <td colSpan={roles.length + 1} {...stylex.props(styles.groupHeaderTd)}>{group}</td>
                  </tr>
                  {mods.map((mod) => (
                    <tr key={mod.key}>
                      <td {...stylex.props(styles.tdModule)}>
                        <div {...stylex.props(styles.modRow)}>
                          <span {...stylex.props(styles.modName)}>{mod.name}</span>
                          {mod.restricted && <span {...stylex.props(styles.modLock)} title="Principal-restricted"><Lock size={11} /></span>}
                        </div>
                      </td>
                      {roles.map((r) => {
                        const lvl = getLevel(mod, r.name);
                        const scope = getScope(mod, r.name);
                        const isAll = !scope || scope.length === 0;
                        const locked = r.name === "principal";
                        return (
                          <td key={r.name} {...stylex.props(styles.tdCell)}>
                            <div {...stylex.props(styles.cellCol)}>
                              <button
                                type="button"
                                disabled={locked}
                                aria-label={`Access for ${r.name} on ${mod.name}`}
                                title={locked ? "Principal root access is protected" : "Click to cycle access level"}
                                onClick={() => cycleLevel(mod, r.name)}
                                {...stylex.props(styles.lvlBase, levelStyleOf(lvl), locked && styles.lvlLocked)}
                              >
                                {LEVEL_META[lvl].label}
                              </button>
                              {lvl !== "none" && (
                                <button
                                  type="button"
                                  disabled={locked || properties.length === 0}
                                  aria-label={`Scope for ${r.name} on ${mod.name}`}
                                  title={`Scope: ${isAll ? "All properties" : scopeLabel(scope)} · click to cycle`}
                                  onClick={() => cycleScope(mod, r.name)}
                                  {...stylex.props(styles.scopeChip, !isAll && styles.scopeChipScoped, locked && styles.scopeChipStatic)}
                                >
                                  {isAll ? <Globe size={10} /> : <Pin size={10} />}
                                  {scopeLabel(scope)}
                                </button>
                              )}
                            </div>
                          </td>
                        );
                      })}
                    </tr>
                  ))}
                </Fragment>
              ))}
            </tbody>
          </table>
        </div>
      </Card>

      <Card style={styles.footerCard}>
        <div {...stylex.props(styles.footerRow)}>
          <span {...stylex.props(styles.sparkle)}><Sparkle size={16} /></span>
          <div {...stylex.props(styles.footerCopy)}>
            Scope lives on the grant, not the role. A staff member can hold <strong>write</strong> on one property&apos;s Lists and no access to another&apos;s — set independently on every row.
          </div>
          <span {...stylex.props(styles.spacer)} />
          {changeCount > 0 && (
            <>
              <span {...stylex.props(styles.small)} data-testid="unsaved-perms">
                {changeCount} unsaved change{changeCount === 1 ? "" : "s"}
              </span>
              <button
                type="button"
                {...stylex.props(styles.btnGhost)}
                onClick={() => { setLevelEdits({}); setScopeEdits({}); }}
              >
                Reset
              </button>
              <button
                type="button"
                {...stylex.props(styles.btnSave)}
                disabled={saveMut.isPending}
                onClick={() => saveMut.mutate()}
              >
                <Check size={13} />{saveMut.isPending ? "Saving…" : "Save"}
              </button>
            </>
          )}
        </div>
      </Card>
    </div>
  );
}
