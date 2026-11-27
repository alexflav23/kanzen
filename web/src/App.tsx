import * as stylex from "@stylexjs/stylex";
import { BrowserRouter, Link, Route, Routes, useLocation } from "react-router-dom";
import { lazy, Suspense, useEffect, useState, type ComponentType } from "react";
import { useIsFetching, useQuery } from "@tanstack/react-query";
import { colors, radius } from "./styles/tokens.stylex";
// Route-level code-splitting (perf): each page is its own chunk, so the initial bundle is small and first paint is
// fast — the build's >500kB single-chunk warning is resolved. A named export becomes the chunk's default.
//
// Self-healing across redeploys: a new build content-hashes the chunk filenames, so a tab that was open *before* a
// deploy holds references to chunks that no longer exist → the dynamic import 404s. We catch that once and reload the
// page (which fetches the fresh index.html + chunks). A sessionStorage guard prevents a reload loop if it's a genuine
// network failure rather than a stale reference.
const CHUNK_GUARD = "kanzen.chunk-reloaded";
const reloadOnStaleChunk = (err: unknown): never => {
  // A failed dynamic import after a redeploy = a stale chunk reference; reload once to fetch the fresh build.
  if (typeof window !== "undefined" && !sessionStorage.getItem(CHUNK_GUARD)) {
    sessionStorage.setItem(CHUNK_GUARD, "1");
    window.location.reload();
  }
  throw err; // returns `never`, so the lazy type stays the specific page component (no widening)
};
const named = <T extends Record<string, ComponentType<object>>>(p: Promise<T>, k: keyof T) =>
  p.then((m) => ({ default: m[k] })).catch(reloadOnStaleChunk);
// Clear the one-shot guard once the app has successfully loaded (so the next real deploy can self-heal again).
if (typeof window !== "undefined") window.addEventListener("load", () => sessionStorage.removeItem(CHUNK_GUARD));
const Dashboard = lazy(() => named(import("./pages/Dashboard"), "Dashboard"));
const Inventory = lazy(() => named(import("./pages/Inventory"), "Inventory"));
const Collections = lazy(() => named(import("./pages/Collections"), "Collections"));
const AssetDetail = lazy(() => named(import("./pages/AssetDetail"), "AssetDetail"));
const Finance = lazy(() => named(import("./pages/Finance"), "Finance"));
const Properties = lazy(() => named(import("./pages/Properties"), "Properties"));
const PropertyBible = lazy(() => named(import("./pages/PropertyBible"), "PropertyBible"));
const People = lazy(() => named(import("./pages/People"), "People"));
const PersonDetail = lazy(() => named(import("./pages/PersonDetail"), "PersonDetail"));
const Documents = lazy(() => named(import("./pages/Documents"), "Documents"));
const Vendors = lazy(() => named(import("./pages/Vendors"), "Vendors"));
const Tasks = lazy(() => named(import("./pages/Tasks"), "Tasks"));
const Lists = lazy(() => named(import("./pages/Lists"), "Lists"));
const Maintenance = lazy(() => named(import("./pages/Maintenance"), "Maintenance"));
const Products = lazy(() => named(import("./pages/Products"), "Products"));
const Wealth = lazy(() => named(import("./pages/Wealth"), "Wealth"));
const Entities = lazy(() => named(import("./pages/Entities"), "Entities"));
const Ledger = lazy(() => named(import("./pages/Ledger"), "Ledger"));
const Inbox = lazy(() => named(import("./pages/Inbox"), "Inbox"));
const Calendar = lazy(() => named(import("./pages/Calendar"), "Calendar"));
const Insights = lazy(() => named(import("./pages/Insights"), "Insights"));
const Backup = lazy(() => named(import("./pages/Backup"), "Backup"));
const Notifications = lazy(() => named(import("./pages/Notifications"), "Notifications"));
const Settings = lazy(() => named(import("./pages/Settings"), "Settings"));
const Customization = lazy(() => named(import("./pages/Customization"), "Customization"));
const Directory = lazy(() => named(import("./pages/Directory"), "Directory"));
const Onboard = lazy(() => named(import("./pages/Onboard"), "Onboard"));
const Verify = lazy(() => named(import("./pages/Verify"), "Verify"));
const Account = lazy(() => named(import("./pages/Account"), "Account"));
const AcceptInvite = lazy(() => named(import("./pages/AcceptInvite"), "AcceptInvite"));
const AuthCallback = lazy(() => named(import("./auth/AuthCallback"), "AuthCallback"));
const Chat = lazy(() => named(import("./pages/Chat"), "Chat"));
import { CommandPalette } from "./components/CommandPalette";
import { NotificationsBell } from "./components/NotificationsBell";
import { BootSplash } from "./components/BootSplash";
import { KanzenCrestBadge } from "./components/KanzenCrestBadge";
import { ThemeQuickBar } from "./components/ThemePicker";
import { AvatarSlot } from "./components/AvatarSlot";
import { useTheme } from "./theme/ThemeContext";
import * as I from "./components/icons";
import { useAuth } from "./state/AuthContext";
import { DevLogin } from "./auth/DevLogin";
import { cognitoSignOut } from "./services/cognito";
import { setMyPhoto } from "./services/auth";
import { listUsers } from "./services/rbac";

// F00 app shell — grouped left navigation (SPEC §5; design: input/app.jsx) + routed content.
type NavItem = { label: string; route: string; icon: ComponentType<{ size?: number }>; external?: boolean };
const NAV: { group: string | null; items: NavItem[] }[] = [
  { group: null, items: [
    { label: "Dashboard", route: "/", icon: I.Grid },
    { label: "Inbox", route: "/inbox", icon: I.Inbox },
    { label: "Chat", route: "/chat", icon: I.Mail },
    { label: "Notifications", route: "/notifications", icon: I.Bell },
  ] },
  { group: "INVENTORY", items: [
    { label: "Inventory", route: "/inventory", icon: I.Box },
    { label: "Collections", route: "/collections", icon: I.Layers },
    { label: "Insights", route: "/insights", icon: I.PieChart },
  ] },
  { group: "OPERATIONS", items: [
    { label: "Properties", route: "/properties", icon: I.Home },
    { label: "Tasks", route: "/tasks", icon: I.Tasks, external: true },
    { label: "Calendar", route: "/calendar", icon: I.Calendar, external: true },
    { label: "Lists", route: "/lists", icon: I.Receipt },
    { label: "Supplies", route: "/supplies", icon: I.Refresh },
    { label: "Maintenance", route: "/maintenance", icon: I.Wrench },
  ] },
  { group: "RECORDS", items: [
    { label: "People", route: "/people", icon: I.People },
    { label: "Vendors", route: "/vendors", icon: I.Vendors },
    { label: "Vehicles", route: "/vehicles", icon: I.Vehicle },
    { label: "Documents", route: "/documents", icon: I.Documents, external: true },
  ] },
  { group: "FINANCE & SYSTEM", items: [
    { label: "Finance", route: "/finance", icon: I.Finance },
    { label: "Wealth", route: "/wealth", icon: I.Trending },
    { label: "Directory", route: "/directory", icon: I.Directory },
    { label: "Backup", route: "/backup", icon: I.Database },
    { label: "Customization", route: "/customization", icon: I.Layers },
    { label: "Settings", route: "/settings", icon: I.Settings },
  ] },
];

// F02 — the resource each nav item requires; the nav recalibrates to the principal's permissions.
const NAV_RESOURCE: Record<string, string> = {
  Inventory: "asset", Collections: "asset", Vehicles: "asset", Insights: "asset",
  Finance: "bill", Wealth: "wealth", Backup: "backup", Customization: "custom_field",
  Supplies: "product",
};

const styles = stylex.create({
  app: {
    display: "grid",
    gridTemplateColumns: "248px 1fr",
    gridTemplateRows: "100vh",
    backgroundColor: colors.bg,
    color: colors.ink,
    "@media (max-width: 820px)": {
      gridTemplateColumns: "1fr",
    },
  },
  appMobileStage: {
    minHeight: "100vh",
    display: "grid",
    placeItems: "center",
    backgroundColor: colors.bgSunken,
    padding: "20px 12px",
    boxSizing: "border-box",
  },
  appMobileFrame: {
    width: "390px",
    maxWidth: "100%",
    height: "min(844px, calc(100vh - 40px))",
    borderRadius: "28px",
    border: `2px solid ${colors.lineStrong}`,
    boxShadow: colors.shadowPop,
    backgroundColor: colors.bg,
    color: colors.ink,
    overflow: "hidden",
    position: "relative",
    display: "flex",
    flexDirection: "column",
  },
  // sidebar
  sidebar: {
    borderRight: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    padding: "22px 14px",
    display: "flex",
    flexDirection: "column",
    gap: "16px",
    height: "100vh",
    position: "sticky",
    top: 0,
    overflowY: "auto",
    "@media (max-width: 820px)": {
      display: "none",
    },
  },
  sidebarDrawer: {
    display: "flex",
    position: "absolute",
    top: 0,
    bottom: 0,
    left: 0,
    width: "248px",
    height: "100%",
    zIndex: 40,
    boxShadow: colors.shadowPop,
    "@media (max-width: 820px)": {
      display: "flex",
      position: "fixed",
    },
  },
  sidebarHiddenInPreview: {
    display: "none",
  },
  drawerScrim: {
    position: "absolute",
    inset: 0,
    backgroundColor: colors.scrim,
    zIndex: 35,
  },
  mobileMenuBtn: {
    display: "none",
    width: "34px",
    height: "34px",
    borderRadius: "8px",
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink2,
    cursor: "pointer",
    placeItems: "center",
    flexShrink: 0,
    "@media (max-width: 820px)": {
      display: "inline-grid",
    },
  },
  mobileMenuBtnVisible: {
    display: "inline-grid",
  },
  previewBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "6px",
    height: "30px",
    padding: "0 10px",
    borderRadius: radius.pill,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink3,
    fontSize: "11.5px",
    fontWeight: 500,
    cursor: "pointer",
  },
  previewBtnActive: {
    borderColor: colors.accent,
    backgroundColor: colors.accentSoft,
    color: colors.accent,
  },
  brand: { display: "flex", alignItems: "center", gap: "10px", padding: "4px 8px 2px" },
  mark: { width: "26px", height: "26px", borderRadius: "7px", backgroundColor: colors.ink, color: colors.bg, display: "grid", placeItems: "center", fontWeight: 700, fontSize: "13px" },
  brandName: { fontWeight: 600, fontSize: "15px", letterSpacing: "-0.01em" },
  section: { display: "flex", flexDirection: "column", gap: "2px" },
  group: { padding: "8px 10px 4px", fontSize: "10.5px", letterSpacing: "0.1em", textTransform: "uppercase", fontWeight: 600, color: colors.ink3 },
  item: { display: "flex", alignItems: "center", gap: "10px", padding: "7px 10px", borderRadius: "8px", fontSize: "13.5px", color: colors.ink2, textDecoration: "none" },
  itemActive: { backgroundColor: colors.bgElev, color: colors.ink, boxShadow: colors.shadow1 },
  icon: { color: colors.ink3, flexShrink: 0, display: "inline-flex" },
  ext: { marginLeft: "auto", color: colors.ink4, display: "inline-flex" },
  spacer: { flex: 1 },
  // account card
  account: { backgroundColor: colors.bgElev, borderRadius: radius.md, padding: "10px 12px", border: `1px solid ${colors.line}`, display: "flex", alignItems: "center", gap: "10px", minWidth: 0 },
  avatar: { width: "28px", height: "28px", borderRadius: "999px", backgroundColor: colors.accent, color: colors.accentInk, display: "grid", placeItems: "center", fontSize: "11px", fontWeight: 600, flexShrink: 0 },
  who: { flex: 1, minWidth: 0, overflow: "hidden", textDecoration: "none", color: "inherit" },
  whoName: { fontSize: "13px", fontWeight: 500, color: colors.ink, overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" },
  whoRole: { fontSize: "11px", color: colors.ink3, textTransform: "capitalize", overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" },
  iconBtn: { width: "30px", height: "30px", display: "inline-grid", placeItems: "center", borderRadius: radius.pill, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", flexShrink: 0, ":hover": { borderColor: colors.lineStrong, color: colors.ink } },
  signout: { padding: "5px 10px", borderRadius: "7px", border: `1px solid ${colors.line}`, backgroundColor: colors.bg, cursor: "pointer", fontSize: "12px", color: colors.ink2, flexShrink: 0, whiteSpace: "nowrap" },
  impersonate: { display: "flex", flexDirection: "column", gap: "6px" },
  impersonateLabel: { fontSize: "10.5px", letterSpacing: "0.08em", textTransform: "uppercase", color: colors.ink3, fontWeight: 600 },
  impersonateSelect: { width: "100%", padding: "6px 8px", borderRadius: "7px", border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, fontSize: "12.5px", cursor: "pointer" },
  // main
  main: { display: "flex", flexDirection: "column", height: "100vh", overflow: "hidden", minWidth: 0 },
  mainPreview: { height: "100%", flex: 1 },
  topbar: { height: "56px", display: "flex", alignItems: "center", gap: "12px", padding: "0 28px", borderBottom: `1px solid ${colors.line}`, backgroundColor: colors.bgOverlay, position: "sticky", top: 0, zIndex: 10, backdropFilter: "saturate(180%) blur(20px)", "@media (max-width: 820px)": { padding: "0 14px", gap: "8px" } },
  topbarPreview: { padding: "0 14px", gap: "8px" },
  search: { display: "flex", alignItems: "center", gap: "8px", height: "34px", padding: "0 12px", borderRadius: "10px", backgroundColor: colors.bgSunken, color: colors.ink3, fontSize: "13px", width: "320px", maxWidth: "100%", cursor: "text", border: `1px solid transparent`, textAlign: "left", "@media (max-width: 820px)": { flex: 1, width: "auto" } },
  searchPreview: { flex: 1, width: "auto" },
  kbd: { marginLeft: "auto", fontSize: "11px", color: colors.ink3, backgroundColor: colors.bgElev, border: `1px solid ${colors.line}`, borderRadius: "4px", padding: "1px 5px" },
  topRight: { marginLeft: "auto", display: "flex", alignItems: "center", gap: "10px" },
  demoChip: {
    display: "inline-flex",
    alignItems: "center",
    gap: "8px",
    padding: "4px 10px",
    borderRadius: radius.pill,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    fontSize: "11.5px",
    color: colors.ink3,
  },
  demoDot: {
    width: "6px",
    height: "6px",
    borderRadius: "999px",
    backgroundColor: colors.accent,
  },
  demoAction: {
    border: 0,
    background: "transparent",
    color: colors.accent,
    fontWeight: 600,
    fontSize: "11.5px",
    cursor: "pointer",
    padding: 0,
  },
  content: { overflowY: "auto", flex: 1 },
  page: { maxWidth: "1280px", margin: "0 auto", padding: "40px 40px 80px", "@media (max-width: 820px)": { padding: "20px 16px 56px" } },
  pagePreview: { padding: "20px 16px 56px" },
  // impersonation banner
  banner: { display: "flex", alignItems: "center", gap: "12px", padding: "10px 16px", backgroundColor: colors.warnSoft, color: colors.warn, fontSize: "13px", borderRadius: radius.sm, marginBottom: "20px", fontWeight: 500 },
  routeFallback: { minHeight: "60vh" }, // a quiet placeholder while a route chunk loads (no flash of spinner)
  bannerGrow: { flex: 1 },
  bannerBtn: { padding: "5px 12px", borderRadius: "7px", border: `1px solid ${colors.warn}`, backgroundColor: "transparent", color: colors.warn, cursor: "pointer", fontSize: "12.5px", fontWeight: 600 },
});

const openPalette = () => window.dispatchEvent(new KeyboardEvent("keydown", { key: "k", metaKey: true }));

export function App() {
  const { token, meLoading } = useAuth();
  const fetching = useIsFetching();
  // Hold the cold-boot gate until /api/me + initial homepage/route queries finish settling.
  const bootReady = !token || (!meLoading && fetching === 0);
  // F46 — the email-verification magic-link must resolve even before sign-in (it's clicked from an email in a fresh
  // browser): the token is the capability, so /verify is public.
  const pathname = typeof window !== "undefined" ? window.location.pathname : "/";
  const onVerify = pathname === "/verify";
  const onAuthCallback = pathname === "/auth/callback";
  const onAcceptInvite = pathname === "/accept-invite";
  const fallback = <div {...stylex.props(styles.routeFallback)} aria-busy="true" />;
  return (
    <>
      {onVerify ? <BrowserRouter key="verify"><Suspense fallback={fallback}><Verify /></Suspense></BrowserRouter>
        : onAuthCallback ? <BrowserRouter key="callback"><Suspense fallback={fallback}><AuthCallback /></Suspense></BrowserRouter>
        : onAcceptInvite ? <BrowserRouter key="invite"><Suspense fallback={fallback}><AcceptInvite /></Suspense></BrowserRouter>
        : token ? <BrowserRouter key="shell"><Shell /></BrowserRouter>
        : <DevLogin />}
      <BootSplash appReady={bootReady} />
    </>
  );
}

function Shell() {
  const { token, persona, signOut, can, meLoading, me, role, impersonating, impersonate, stopImpersonating, refreshMe } = useAuth();
  const { theme, toggle } = useTheme();
  const { pathname } = useLocation();
  const [mobilePreview, setMobilePreview] = useState<boolean>(() => localStorage.getItem("kanzen.mobilePreview") === "1");
  const [drawerOpen, setDrawerOpen] = useState(false);

  useEffect(() => {
    setDrawerOpen(false);
  }, [pathname]);

  const toggleMobilePreview = () => {
    setMobilePreview((prev) => {
      const next = !prev;
      if (next) localStorage.setItem("kanzen.mobilePreview", "1");
      else localStorage.removeItem("kanzen.mobilePreview");
      setDrawerOpen(false);
      return next;
    });
  };

  const canImpersonate = !impersonating && can("*", "admin");
  const workspaceUsersQ = useQuery({
    queryKey: ["rbac-users", token],
    queryFn: () => listUsers(token),
    enabled: !!token && canImpersonate,
  });
  const otherUsers = (workspaceUsersQ.data ?? []).filter((u) => u.email !== me?.email);
  const isDemoHousehold = Boolean((me?.email ?? persona?.email ?? "").endsWith("@kanzen.local"));

  const handleSignOut = () => {
    cognitoSignOut();
    signOut();
  };

  const startRealWorkspace = () => {
    sessionStorage.setItem("kanzen.authMode", "signup");
    handleSignOut();
  };
  const visible = (label: string) => {
    if (label === "Settings") return !meLoading && can("*", "admin");
    const resource = NAV_RESOURCE[label];
    return !resource || (!meLoading && can(resource));
  };
  const shellBody = (
      <div
        {...stylex.props(mobilePreview ? styles.appMobileFrame : styles.app)}
        data-testid={mobilePreview ? "mobile-preview-frame" : "app-shell"}
      >
        {drawerOpen && (
          <div {...stylex.props(styles.drawerScrim)} onClick={() => setDrawerOpen(false)} data-testid="mobile-nav-scrim" />
        )}
        <nav
          {...stylex.props(
            styles.sidebar,
            mobilePreview && !drawerOpen && styles.sidebarHiddenInPreview,
            drawerOpen && styles.sidebarDrawer,
          )}
          aria-label="Primary"
        >
          <div {...stylex.props(styles.brand)}>
            <KanzenCrestBadge size={26} />
            <span {...stylex.props(styles.brandName)}>Kanzen</span>
          </div>

          {NAV.map((section) => {
            const items = section.items.filter((it) => visible(it.label));
            if (items.length === 0) return null;
            return (
              <div key={section.group ?? "top"} {...stylex.props(styles.section)}>
                {section.group && <div {...stylex.props(styles.group)}>{section.group}</div>}
                {items.map((it) => {
                  const active = it.route === "/" ? pathname === "/" : pathname.startsWith(it.route);
                  const Icon = it.icon;
                  return (
                    <Link key={it.label} to={it.route} aria-current={active ? "page" : undefined} {...stylex.props(styles.item, active && styles.itemActive)}>
                      <span {...stylex.props(styles.icon)}><Icon size={16} /></span>
                      <span>{it.label}</span>
                      {it.external && <span {...stylex.props(styles.ext)}><I.External size={12} /></span>}
                    </Link>
                  );
                })}
              </div>
            );
          })}

          <span {...stylex.props(styles.spacer)} />

          <div {...stylex.props(styles.account)}>
            <AvatarSlot
              name={me?.name ?? persona?.name ?? "Signed in"}
              photoUrl={me?.photoUrl}
              colour={me?.colour}
              size={28}
              label="Update your profile photo"
              testId="sidebar-avatar"
              onUploaded={async (docId) => {
                await setMyPhoto(token, docId);
                await refreshMe();
              }}
            />
            <Link
              to="/account"
              {...stylex.props(styles.who)}
              data-testid="sidebar-account-link"
              title="Account & sign-in methods"
            >
              <div {...stylex.props(styles.whoName)}>{me?.name || persona?.name || "Signed in"}</div>
              <div {...stylex.props(styles.whoRole)}>{role ?? persona?.role}</div>
            </Link>
            <button type="button" onClick={handleSignOut} {...stylex.props(styles.signout)}>Sign out</button>
          </div>

          <ThemeQuickBar />

          {canImpersonate && (
            <div {...stylex.props(styles.impersonate)} data-testid="impersonate">
              <div {...stylex.props(styles.impersonateLabel)}>View as</div>
              <select
                {...stylex.props(styles.impersonateSelect)}
                aria-label="Impersonate a user"
                value=""
                disabled={otherUsers.length === 0}
                onChange={(e) => { if (e.target.value) void impersonate(e.target.value); }}
              >
                <option value="">{otherUsers.length > 0 ? "Impersonate…" : "No other members yet"}</option>
                {otherUsers.map((u) => (
                  <option key={u.id} value={u.email}>{u.displayName} ({u.role})</option>
                ))}
              </select>
            </div>
          )}
        </nav>

        <main {...stylex.props(styles.main, mobilePreview && styles.mainPreview)}>
          <div {...stylex.props(styles.topbar, mobilePreview && styles.topbarPreview)}>
            <button
              type="button"
              {...stylex.props(styles.mobileMenuBtn, mobilePreview && styles.mobileMenuBtnVisible)}
              aria-label="Toggle navigation menu"
              aria-expanded={drawerOpen}
              data-testid="mobile-nav-toggle"
              onClick={() => setDrawerOpen((o) => !o)}
            >
              <I.Layers size={15} />
            </button>
            <button type="button" {...stylex.props(styles.search, mobilePreview && styles.searchPreview)} onClick={openPalette} aria-label="Search Kanzen">
              <I.Search size={14} /> <span>Search Kanzen…</span>{!mobilePreview && <span {...stylex.props(styles.kbd)}>⌘K</span>}
            </button>
            <span {...stylex.props(styles.topRight)}>
              {isDemoHousehold && !mobilePreview && (
                <span {...stylex.props(styles.demoChip)} data-testid="demo-session-chip">
                  <span {...stylex.props(styles.demoDot)} />
                  <span>Demo household</span>
                  <span>·</span>
                  <button type="button" {...stylex.props(styles.demoAction)} onClick={startRealWorkspace}>
                    Create real workspace
                  </button>
                </span>
              )}
              <button
                type="button"
                {...stylex.props(styles.previewBtn, mobilePreview && styles.previewBtnActive)}
                aria-pressed={mobilePreview}
                aria-label="Toggle mobile preview"
                data-testid="mobile-preview-toggle"
                onClick={toggleMobilePreview}
                title={mobilePreview ? "Exit mobile preview" : "Preview mobile viewport (390px)"}
              >
                <span>{mobilePreview ? "Desktop view" : "Mobile"}</span>
              </button>
              <button
                type="button"
                onClick={toggle}
                {...stylex.props(styles.iconBtn)}
                data-testid="theme-toggle"
                aria-label="Cycle theme (Kanzen, Light, Dark)"
                title={`Theme: ${theme} (⌘D)`}
              >
                {theme === "kanzen" ? <I.Star size={14} /> : theme === "light" ? <I.Sun size={14} /> : <I.Moon size={14} />}
              </button>
              <NotificationsBell />
            </span>
          </div>

          <div {...stylex.props(styles.content)}>
            <div {...stylex.props(styles.page, mobilePreview && styles.pagePreview)}>
              {impersonating && (
                <div {...stylex.props(styles.banner)} role="status" data-testid="impersonation-banner">
                  <span {...stylex.props(styles.bannerGrow)}>Viewing as <strong>{me?.email}</strong> ({role}) — admin impersonation</span>
                  <button type="button" onClick={stopImpersonating} {...stylex.props(styles.bannerBtn)} data-testid="stop-impersonating">Stop</button>
                </div>
              )}
              <Suspense fallback={<div {...stylex.props(styles.routeFallback)} aria-busy="true" />}>
              <Routes>
                <Route path="/" element={<Dashboard />} />
                <Route path="/onboard" element={<Onboard />} />
                <Route path="/inbox" element={<Inbox />} />
                <Route path="/chat" element={<Chat />} />
                <Route path="/notifications" element={<Notifications />} />
                <Route path="/inventory" element={<Inventory />} />
                <Route path="/collections" element={<Collections />} />
                <Route path="/vehicles" element={<Inventory vertical="vehicle" label="Vehicles" />} />
                <Route path="/inventory/:id" element={<AssetDetail />} />
                <Route path="/insights" element={<Insights />} />
                <Route path="/finance" element={<Finance />} />
                <Route path="/wealth" element={<Wealth />} />
                <Route path="/wealth/entities" element={<Entities />} />
                <Route path="/wealth/ledger" element={<Ledger />} />
                <Route path="/backup" element={<Backup />} />
                <Route path="/properties" element={<Properties />} />
                <Route path="/properties/:id" element={<PropertyBible />} />
                <Route path="/people" element={<People />} />
                <Route path="/people/:id" element={<PersonDetail />} />
                <Route path="/documents" element={<Documents />} />
                <Route path="/vendors" element={<Vendors />} />
                <Route path="/tasks" element={<Tasks />} />
                <Route path="/lists" element={<Lists />} />
                <Route path="/maintenance" element={<Maintenance />} />
                <Route path="/supplies" element={<Products />} />
                <Route path="/calendar" element={<Calendar />} />
                <Route path="/customization" element={<Customization />} />
                <Route path="/directory" element={<Directory />} />
                <Route path="/account" element={<Account />} />
                <Route path="/settings" element={<Settings />} />
                <Route path="*" element={<p>Coming soon.</p>} />
              </Routes>
              </Suspense>
            </div>
          </div>
        </main>
      </div>
  );

  return (
    <>
      <div {...stylex.props(mobilePreview && styles.appMobileStage)}>
        {shellBody}
      </div>
      <CommandPalette />
    </>
  );
}
