import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { Link, useNavigate } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { useAuth } from "../state/AuthContext";
import { getSetupState, advanceSetup, STEP_ORDER, STEP_LABEL } from "../services/tenants";
import { createProperty, listProperties } from "../services/properties";
import {
  connectWorkspace,
  getWorkspaceStatus,
  provisionWorkspaceMailboxes,
} from "../services/workspace";
import { getMyIdentities } from "../services/identities";
import { listWorkspaceUsers } from "../services/workspaceUsers";
import { getTenantPreferences, updateTenantPreferences } from "../services/system";
import { Check } from "../components/icons";
import { KanzenCrestBadge } from "../components/KanzenCrestBadge";
import { BulkImportWizard } from "../features/onboarding/BulkImportWizard";
import { RestructurePanel } from "../features/onboarding/RestructurePanel";
import { SignInMethodsCard } from "../features/account/SignInMethodsCard";
import { WorkspaceInvitePanel } from "../features/account/WorkspaceInvitePanel";

const STEP_META: Record<string, { navTitle: string; navSub: string; eyebrow: string }> = {
  verify_email: {
    navTitle: "Account & Sign-In",
    navSub: "Email & OAuth providers",
    eyebrow: "Step 01 · Account & Multi-Login",
  },
  workspace: {
    navTitle: "Google Workspace",
    navSub: "Domain & mail sync",
    eyebrow: "Step 02 · Domain Integration",
  },
  first_property: {
    navTitle: "First Property",
    navSub: "Residence or family office",
    eyebrow: "Step 03 · Primary Location",
  },
  initial_people: {
    navTitle: "Invite Your Team",
    navSub: "Principals, managers & staff",
    eyebrow: "Step 04 · Workspace Members",
  },
  mailboxes: {
    navTitle: "Operational Mailboxes",
    navSub: "Deliveries, bills & vendors",
    eyebrow: "Step 05 · Structured Routing",
  },
  optional_integrations: {
    navTitle: "Currency & Feeds",
    navSub: "Reporting FX & banking",
    eyebrow: "Step 06 · Preferences",
  },
  tour: {
    navTitle: "Ready to Launch",
    navSub: "Summary & enter workspace",
    eyebrow: "Step 07 · Launch",
  },
};

const styles = stylex.create({
  // Full-viewport translucent dark-glass cinema for active onboarding
  fullOverlay: {
    position: "fixed",
    inset: 0,
    zIndex: 60,
    display: "grid",
    placeItems: "center",
    padding: "28px 32px",
    boxSizing: "border-box",
    backgroundColor: "rgba(4, 6, 10, 0.44)",
    backgroundImage:
      "radial-gradient(ellipse 75% 55% at 50% 0%, rgba(110, 125, 255, 0.14), rgba(4, 6, 10, 0.48))",
    backdropFilter: "blur(14px) saturate(140%)",
    overflowY: "auto",
    "@media (max-width: 920px)": {
      padding: "12px",
    },
  },
  glassModal: {
    width: "min(1240px, 100%)",
    height: "min(800px, calc(100vh - 56px))",
    display: "grid",
    gridTemplateColumns: "316px minmax(0, 1fr)",
    borderRadius: "30px",
    backgroundColor: "rgba(10, 12, 17, 0.72)",
    backdropFilter: "blur(44px) saturate(180%)",
    border: "1px solid rgba(255, 255, 255, 0.14)",
    boxShadow: "0 40px 120px rgba(0, 0, 0, 0.58), inset 0 1px 0 rgba(255, 255, 255, 0.14)",
    color: "#F5F5F7",
    overflow: "hidden",
    boxSizing: "border-box",
    "@media (max-width: 920px)": {
      gridTemplateColumns: "1fr",
      height: "auto",
      maxHeight: "none",
    },
  },
  // Left architectural rail
  rail: {
    padding: "38px 28px 30px",
    borderRight: "1px solid rgba(255, 255, 255, 0.09)",
    backgroundColor: "rgba(255, 255, 255, 0.02)",
    display: "flex",
    flexDirection: "column",
    gap: "22px",
    "@media (max-width: 920px)": {
      borderRight: 0,
      borderBottom: "1px solid rgba(255, 255, 255, 0.09)",
      padding: "24px 22px",
    },
  },
  railBrand: {
    display: "flex",
    alignItems: "center",
    gap: "12px",
  },
  railBrandText: {
    display: "flex",
    flexDirection: "column",
  },
  railBrandName: {
    fontSize: "17px",
    fontWeight: 600,
    letterSpacing: "-0.015em",
    color: "#F5F5F7",
  },
  railBrandSub: {
    fontSize: "12px",
    color: "#9EA7BA",
  },
  progressBox: {
    display: "flex",
    flexDirection: "column",
    gap: "8px",
  },
  progressMeta: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    fontSize: "12px",
    fontWeight: 500,
    color: "#BAC2D2",
  },
  progressTrack: {
    height: "5px",
    borderRadius: "999px",
    backgroundColor: "rgba(255, 255, 255, 0.1)",
    overflow: "hidden",
    display: "grid",
    gridTemplateColumns: "repeat(7, 1fr)",
    gap: "3px",
  },
  progressSeg: {
    height: "100%",
    borderRadius: "999px",
    backgroundColor: "transparent",
  },
  progressSegFilled: {
    backgroundColor: "#F5F5F7",
  },
  stepList: {
    display: "flex",
    flexDirection: "column",
    gap: "4px",
    flex: 1,
  },
  stepItem: {
    display: "flex",
    alignItems: "center",
    gap: "12px",
    width: "100%",
    padding: "10px 12px",
    borderRadius: "14px",
    border: "1px solid transparent",
    backgroundColor: "transparent",
    color: "#9EA7BA",
    textAlign: "left",
    cursor: "default",
  },
  stepItemClickable: {
    cursor: "pointer",
    ":hover": {
      backgroundColor: "rgba(255, 255, 255, 0.05)",
    },
  },
  stepItemActive: {
    backgroundColor: "rgba(255, 255, 255, 0.09)",
    borderColor: "rgba(255, 255, 255, 0.14)",
    color: "#F5F5F7",
  },
  stepItemDone: {
    color: "#D5DAE4",
  },
  stepBadge: {
    width: "26px",
    height: "26px",
    borderRadius: "999px",
    border: "1px solid rgba(255, 255, 255, 0.2)",
    display: "grid",
    placeItems: "center",
    fontSize: "11.5px",
    fontWeight: 600,
    flexShrink: 0,
    color: "#BAC2D2",
  },
  stepBadgeActive: {
    backgroundColor: "#F5F5F7",
    borderColor: "#F5F5F7",
    color: "#0B0D12",
  },
  stepBadgeDone: {
    backgroundColor: "rgba(52, 211, 153, 0.2)",
    borderColor: "rgba(52, 211, 153, 0.45)",
    color: "#A7F3D0",
  },
  stepTextCol: {
    display: "flex",
    flexDirection: "column",
    minWidth: 0,
  },
  stepTitle: {
    fontSize: "13.5px",
    fontWeight: 600,
    lineHeight: 1.25,
  },
  stepSub: {
    fontSize: "11.5px",
    color: "#8E96A8",
    marginTop: "2px",
  },
  railFooter: {
    paddingTop: "16px",
    borderTop: "1px solid rgba(255, 255, 255, 0.08)",
    display: "flex",
    flexDirection: "column",
    gap: "8px",
  },
  railToolsRow: {
    display: "flex",
    gap: "8px",
    flexWrap: "wrap",
  },
  railToolBtn: {
    padding: "6px 11px",
    borderRadius: "999px",
    border: "1px solid rgba(255, 255, 255, 0.12)",
    backgroundColor: "rgba(255, 255, 255, 0.04)",
    color: "#BAC2D2",
    fontSize: "11.5px",
    fontWeight: 500,
    cursor: "pointer",
    ":hover": {
      backgroundColor: "rgba(255, 255, 255, 0.1)",
      color: "#F5F5F7",
    },
  },
  exitBtn: {
    backgroundColor: "transparent",
    border: 0,
    padding: "4px 2px",
    color: "#9EA7BA",
    fontSize: "12px",
    textAlign: "left",
    cursor: "pointer",
    ":hover": {
      color: "#F5F5F7",
    },
  },

  // Right generous stage (scrollable body + pinned bottom footer)
  stage: {
    display: "flex",
    flexDirection: "column",
    minHeight: 0,
    height: "100%",
    overflow: "hidden",
    boxSizing: "border-box",
  },
  stageScroll: {
    flex: 1,
    minHeight: 0,
    overflowY: "auto",
    padding: "48px 68px 28px",
    boxSizing: "border-box",
    "@media (max-width: 920px)": {
      padding: "28px 24px 20px",
    },
  },
  stageTop: {
    maxWidth: "780px",
    width: "100%",
  },
  eyebrow: {
    fontSize: "11.5px",
    letterSpacing: "0.12em",
    textTransform: "uppercase",
    fontWeight: 600,
    color: "#9EA7BA",
    marginBottom: "10px",
  },
  h: {
    fontSize: "36px",
    lineHeight: 1.12,
    fontWeight: 600,
    color: "#F5F5F7",
    marginBottom: "12px",
    letterSpacing: "-0.028em",
  },
  p: {
    fontSize: "16px",
    color: "#B8C0D0",
    lineHeight: 1.58,
    marginBottom: "30px",
    maxWidth: "640px",
  },
  field: { marginBottom: "20px" },
  grid2: {
    display: "grid",
    gridTemplateColumns: "1fr 1fr",
    gap: "18px",
    "@media (max-width: 680px)": { gridTemplateColumns: "1fr" },
  },
  label: {
    display: "block",
    fontSize: "13.5px",
    color: "#D5DAE4",
    marginBottom: "8px",
    fontWeight: 500,
  },
  bigInput: {
    width: "100%",
    boxSizing: "border-box",
    height: "56px",
    padding: "0 18px",
    borderRadius: "14px",
    border: "1px solid rgba(255, 255, 255, 0.16)",
    backgroundColor: "rgba(20, 23, 31, 0.85)",
    color: "#F5F5F7",
    fontSize: "16.5px",
    outline: "none",
    ":focus": {
      borderColor: "rgba(255, 255, 255, 0.56)",
      boxShadow: "0 0 0 4px rgba(255, 255, 255, 0.08)",
    },
  },
  bigTextarea: {
    width: "100%",
    boxSizing: "border-box",
    padding: "16px 18px",
    borderRadius: "14px",
    border: "1px solid rgba(255, 255, 255, 0.16)",
    backgroundColor: "rgba(20, 23, 31, 0.85)",
    color: "#F5F5F7",
    fontSize: "13.5px",
    fontFamily: "monospace",
    minHeight: "112px",
    resize: "vertical",
    outline: "none",
    ":focus": {
      borderColor: "rgba(255, 255, 255, 0.56)",
      boxShadow: "0 0 0 4px rgba(255, 255, 255, 0.08)",
    },
  },
  actions: {
    flexShrink: 0,
    display: "flex",
    alignItems: "center",
    gap: "14px",
    padding: "20px 68px 34px",
    borderTop: "1px solid rgba(255, 255, 255, 0.09)",
    backgroundColor: "rgba(10, 12, 17, 0.45)",
    flexWrap: "wrap",
    "@media (max-width: 920px)": {
      padding: "18px 24px 24px",
    },
  },
  primary: {
    height: "52px",
    padding: "0 30px",
    borderRadius: "14px",
    border: 0,
    backgroundColor: "#F5F5F7",
    color: "#0B0D12",
    fontSize: "15.5px",
    fontWeight: 600,
    cursor: "pointer",
    ":hover": {
      backgroundColor: "#FFFFFF",
    },
    ":disabled": {
      opacity: 0.45,
      cursor: "not-allowed",
    },
  },
  secondaryGlassBtn: {
    height: "50px",
    padding: "0 22px",
    borderRadius: "14px",
    border: "1px solid rgba(255, 255, 255, 0.18)",
    backgroundColor: "rgba(255, 255, 255, 0.08)",
    color: "#F5F5F7",
    fontSize: "14.5px",
    fontWeight: 600,
    cursor: "pointer",
    ":disabled": { opacity: 0.45, cursor: "not-allowed" },
  },
  skip: {
    height: "52px",
    padding: "0 18px",
    borderRadius: "14px",
    backgroundColor: "transparent",
    border: "1px solid transparent",
    color: "#AEB6C8",
    fontSize: "14.5px",
    fontWeight: 500,
    cursor: "pointer",
    marginLeft: "auto",
    ":hover": {
      color: "#F5F5F7",
      backgroundColor: "rgba(255, 255, 255, 0.06)",
    },
  },
  glassNote: {
    fontSize: "14px",
    color: "#C8D0E0",
    backgroundColor: "rgba(255, 255, 255, 0.05)",
    border: "1px solid rgba(255, 255, 255, 0.11)",
    borderRadius: "16px",
    padding: "16px 20px",
    marginBottom: "18px",
    lineHeight: 1.5,
  },
  mailboxGrid: {
    display: "grid",
    gridTemplateColumns: "repeat(auto-fill, minmax(210px, 1fr))",
    gap: "10px",
    marginBottom: "20px",
  },
  mailboxChip: {
    padding: "13px 16px",
    borderRadius: "14px",
    border: "1px solid rgba(255, 255, 255, 0.13)",
    backgroundColor: "rgba(255, 255, 255, 0.055)",
    color: "#F5F5F7",
    fontSize: "13.5px",
    fontFamily: "monospace",
  },
  summaryGrid: {
    display: "grid",
    gridTemplateColumns: "1fr 1fr",
    gap: "14px",
    marginBottom: "20px",
    "@media (max-width: 680px)": { gridTemplateColumns: "1fr" },
  },
  summaryTile: {
    padding: "20px 22px",
    borderRadius: "18px",
    border: "1px solid rgba(255, 255, 255, 0.12)",
    backgroundColor: "rgba(255, 255, 255, 0.05)",
  },
  summaryNum: {
    fontSize: "26px",
    fontWeight: 600,
    color: "#F5F5F7",
    marginBottom: "4px",
    letterSpacing: "-0.02em",
  },
  summaryLbl: {
    fontSize: "13px",
    color: "#A7B0C2",
  },
  okNote: {
    marginTop: "12px",
    fontSize: "13.5px",
    color: "#A7F3D0",
    fontWeight: 500,
  },
  err: {
    marginTop: "14px",
    fontSize: "13.5px",
    color: "#FECACA",
    backgroundColor: "rgba(239, 68, 68, 0.18)",
    border: "1px solid rgba(239, 68, 68, 0.36)",
    borderRadius: "12px",
    padding: "11px 14px",
  },

  // Post-completion / CSV Import / Restructure workspace view
  postScreen: {
    display: "flex",
    flexDirection: "column",
    alignItems: "center",
    padding: "24px 20px 48px",
  },
  modeBar: { display: "flex", gap: "8px", marginBottom: "22px", flexWrap: "wrap" },
  modeBtn: {
    padding: "8px 16px",
    borderRadius: radius.pill,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink2,
    fontSize: "13px",
    fontWeight: 500,
    cursor: "pointer",
  },
  modeBtnActive: {
    borderColor: colors.accent,
    backgroundColor: colors.accentSoft,
    color: colors.accent,
    fontWeight: 600,
  },
  wideWrap: { width: "960px", maxWidth: "100%" },
  completedCard: {
    width: "680px",
    maxWidth: "100%",
    border: `1px solid ${colors.line}`,
    borderRadius: radius.lg,
    backgroundColor: colors.bgElev,
    padding: "32px",
    boxShadow: colors.shadow2,
    marginBottom: "24px",
    boxSizing: "border-box",
  },
  completedTitle: {
    fontSize: "24px",
    fontWeight: 700,
    color: colors.ink,
    marginBottom: "8px",
  },
  completedBody: {
    fontSize: "14px",
    color: colors.ink3,
    lineHeight: 1.55,
    marginBottom: "20px",
  },
  completedBtn: {
    padding: "11px 22px",
    borderRadius: radius.md,
    border: 0,
    backgroundColor: colors.accent,
    color: colors.accentInk,
    fontSize: "14px",
    fontWeight: 600,
    cursor: "pointer",
  },
  inlineLink: {
    color: colors.accent,
    fontWeight: 600,
    textDecoration: "none",
  },
});

const CANONICAL_MAILBOXES = ["deliveries", "accounts", "house", "vendors", "concierge"] as const;

/**
 * F46 / F01 / F24 / F32 / #30 — Full-Viewport Translucent Dark-Glass Onboarding Experience.
 * Uses the full screen with a low-opacity obsidian frosted-glass modal, clear 7-step left rail,
 * generous typography, and tall 56px tactile input controls.
 */
export function Onboard() {
  const { token, me } = useAuth();
  const qc = useQueryClient();
  const navigate = useNavigate();
  const { data, isLoading } = useQuery({
    queryKey: ["tenant-setup", token],
    queryFn: () => getSetupState(token),
  });

  const [mode, setMode] = useState<"setup" | "import" | "restructure">("setup");
  const [viewStepOverride, setViewStepOverride] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const backendStep = data?.currentStep ?? "verify_email";
  const activeStep = viewStepOverride ?? backendStep;
  const isSetupIncomplete = mode === "setup" && data != null && !data.completed;

  const wsQ = useQuery({
    queryKey: ["workspace", token],
    queryFn: () => getWorkspaceStatus(token),
    enabled: !!token && isSetupIncomplete && (activeStep === "workspace" || activeStep === "mailboxes" || activeStep === "tour"),
  });
  const propsQ = useQuery({
    queryKey: ["properties", token],
    queryFn: () => (typeof listProperties === "function" ? listProperties(token) : Promise.resolve([])),
    enabled: !!token && isSetupIncomplete && activeStep === "tour",
  });
  const membersQ = useQuery({
    queryKey: ["workspace-users", token],
    queryFn: () => listWorkspaceUsers(token),
    enabled: !!token && isSetupIncomplete && activeStep === "tour",
  });
  const idsQ = useQuery({
    queryKey: ["me-identities", token],
    queryFn: () => getMyIdentities(token),
    enabled: !!token && isSetupIncomplete && activeStep === "tour",
  });
  const prefsQ = useQuery({
    queryKey: ["tenant-preferences", token],
    queryFn: () => getTenantPreferences(token),
    enabled: !!token && isSetupIncomplete && activeStep === "optional_integrations",
  });

  // Property form state
  const [propName, setPropName] = useState("");
  const [propAddr, setPropAddr] = useState("");
  const [country, setCountry] = useState("uk");

  // Workspace form state
  const [wsDomain, setWsDomain] = useState("");
  const [wsSaEmail, setWsSaEmail] = useState("");
  const [wsJson, setWsJson] = useState("");
  const [wsNotice, setWsNotice] = useState<string | null>(null);

  // Mailboxes & currency state
  const [mbNotice, setMbNotice] = useState<string | null>(null);
  const [displayCurrency, setDisplayCurrency] = useState("native");

  if (isLoading) return <div {...stylex.props(styles.postScreen)} data-testid="onboard">Loading…</div>;

  const step = activeStep;
  const backendIdx = STEP_ORDER.indexOf(backendStep as (typeof STEP_ORDER)[number]);
  const idx = STEP_ORDER.indexOf(step as (typeof STEP_ORDER)[number]);
  const meta = STEP_META[step] ?? { navTitle: step, navSub: "", eyebrow: "Setup" };

  const refresh = () => qc.invalidateQueries({ queryKey: ["tenant-setup"] });
  const next = async (s: string, before?: () => Promise<void>) => {
    setBusy(true);
    setError(null);
    try {
      if (before) await before();
      setViewStepOverride(null);
      const st = await advanceSetup(s, token);
      await refresh();
      if (st.completed) navigate("/");
    } catch (e) {
      setError(e instanceof Error ? e.message : "Something went wrong.");
    } finally {
      setBusy(false);
    }
  };

  const CURRENCY: Record<string, string> = {
    uk: "GBP",
    sg: "SGD",
    us: "USD",
    eu: "EUR",
    ch: "CHF",
  };

  const canConnectWs =
    wsDomain.trim().length > 0 && wsSaEmail.includes("@") && wsJson.includes("private_key") && !busy;

  const handleConnectWorkspaceInline = async () => {
    setBusy(true);
    setError(null);
    try {
      await connectWorkspace(
        {
          domain: wsDomain.trim(),
          serviceAccountEmail: wsSaEmail.trim(),
          serviceAccountJson: wsJson,
        },
        token,
      );
      setWsJson("");
      setWsNotice(`Connected ${wsDomain.trim()} and sealed service-account credentials.`);
      await qc.invalidateQueries({ queryKey: ["workspace"] });
    } catch (e) {
      setError(e instanceof Error ? e.message : "Could not connect Google Workspace.");
    } finally {
      setBusy(false);
    }
  };

  const handleProvisionMailboxes = async () => {
    setBusy(true);
    setError(null);
    try {
      const res = await provisionWorkspaceMailboxes(token);
      setMbNotice(`Provisioned ${res.mailboxes.length} operational mailboxes.`);
      await qc.invalidateQueries({ queryKey: ["workspace"] });
    } catch (e) {
      setError(e instanceof Error ? e.message : "Connect Google Workspace first to auto-provision live aliases.");
    } finally {
      setBusy(false);
    }
  };

  // Non-wizard modes (Bulk CSV import / Asset restructure / Completed setup)
  if (mode !== "setup" || data?.completed) {
    return (
      <div {...stylex.props(styles.postScreen)} data-testid="onboard">
        <div {...stylex.props(styles.modeBar)} role="navigation" aria-label="Onboarding workflows">
          <button
            type="button"
            {...stylex.props(styles.modeBtn, mode === "setup" && styles.modeBtnActive)}
            onClick={() => setMode("setup")}
          >
            Household setup
          </button>
          <button
            type="button"
            {...stylex.props(styles.modeBtn, mode === "import" && styles.modeBtnActive)}
            onClick={() => setMode("import")}
            data-testid="tab-bulk-import"
          >
            Bulk CSV import
          </button>
          <button
            type="button"
            {...stylex.props(styles.modeBtn, mode === "restructure" && styles.modeBtnActive)}
            onClick={() => setMode("restructure")}
            data-testid="tab-restructure"
          >
            Asset restructure
          </button>
        </div>

        {mode === "import" && (
          <div {...stylex.props(styles.wideWrap)}>
            <BulkImportWizard />
          </div>
        )}

        {mode === "restructure" && (
          <div {...stylex.props(styles.wideWrap)}>
            <RestructurePanel />
          </div>
        )}

        {mode === "setup" && data?.completed && (
          <>
            <div {...stylex.props(styles.completedCard)}>
              <div {...stylex.props(styles.completedTitle)}>You're all set 🎉</div>
              <div {...stylex.props(styles.completedBody)}>
                Your household is ready. Manage connected logins anytime under{" "}
                <Link to="/account" {...stylex.props(styles.inlineLink)}>
                  Account &amp; sign-in
                </Link>
                , or stage records below with Bulk CSV import.
              </div>
              <button
                type="button"
                {...stylex.props(styles.completedBtn)}
                onClick={() => navigate("/")}
                data-testid="to-dashboard"
              >
                Go to dashboard
              </button>
            </div>
            <div {...stylex.props(styles.wideWrap)}>
              <BulkImportWizard />
            </div>
          </>
        )}
      </div>
    );
  }

  return (
    <div {...stylex.props(styles.fullOverlay)} data-testid="onboard">
      <div {...stylex.props(styles.glassModal)} role="dialog" aria-modal="true" aria-label="Set up your household">
        <aside {...stylex.props(styles.rail)} aria-label="Setup steps">
          <div {...stylex.props(styles.railBrand)}>
            <KanzenCrestBadge size={30} />
            <div {...stylex.props(styles.railBrandText)}>
              <span {...stylex.props(styles.railBrandName)}>Kanzen</span>
              <span {...stylex.props(styles.railBrandSub)}>Set up your household</span>
            </div>
          </div>

          <div {...stylex.props(styles.progressBox)} role="status" data-testid="setup-banner">
            <div {...stylex.props(styles.progressMeta)}>
              <span>Guided setup</span>
              <span>
                Step {idx + 1} of {STEP_ORDER.length}
              </span>
            </div>
            <div {...stylex.props(styles.progressTrack)}>
              {STEP_ORDER.map((s, i) => (
                <span
                  key={s}
                  {...stylex.props(styles.progressSeg, i <= backendIdx && styles.progressSegFilled)}
                />
              ))}
            </div>
          </div>

          <div {...stylex.props(styles.stepList)}>
            {STEP_ORDER.map((s, i) => {
              const isDone = i < backendIdx;
              const isNow = i === idx;
              const sm = STEP_META[s] ?? { navTitle: STEP_LABEL[s] ?? s, navSub: "" };
              return (
                <button
                  key={s}
                  type="button"
                  disabled={i > backendIdx}
                  onClick={() => {
                    if (i <= backendIdx) setViewStepOverride(s);
                  }}
                  {...stylex.props(
                    styles.stepItem,
                    i <= backendIdx && styles.stepItemClickable,
                    isDone && styles.stepItemDone,
                    isNow && styles.stepItemActive,
                  )}
                >
                  <span
                    {...stylex.props(
                      styles.stepBadge,
                      isDone && styles.stepBadgeDone,
                      isNow && styles.stepBadgeActive,
                    )}
                  >
                    {isDone ? <Check size={12} /> : i + 1}
                  </span>
                  <span {...stylex.props(styles.stepTextCol)}>
                    <span {...stylex.props(styles.stepTitle)}>{sm.navTitle}</span>
                    <span {...stylex.props(styles.stepSub)}>{sm.navSub}</span>
                  </span>
                </button>
              );
            })}
          </div>

          <div {...stylex.props(styles.railFooter)}>
            <div {...stylex.props(styles.railToolsRow)}>
              <button
                type="button"
                {...stylex.props(styles.railToolBtn)}
                onClick={() => setMode("import")}
                data-testid="tab-bulk-import"
              >
                Bulk CSV import
              </button>
              <button
                type="button"
                {...stylex.props(styles.railToolBtn)}
                onClick={() => setMode("restructure")}
                data-testid="tab-restructure"
              >
                Asset restructure
              </button>
            </div>
            <button type="button" {...stylex.props(styles.exitBtn)} onClick={() => navigate("/")}>
              Pause &amp; return to dashboard →
            </button>
          </div>
        </aside>

        <section {...stylex.props(styles.stage)}>
          <div {...stylex.props(styles.stageScroll)}>
          <div {...stylex.props(styles.stageTop)}>
            <div {...stylex.props(styles.eyebrow)}>{meta.eyebrow}</div>

            {step === "verify_email" && (
              <>
                <h1 {...stylex.props(styles.h)}>Verify your email</h1>
                <p {...stylex.props(styles.p)}>
                  Confirm your primary workspace address ({me?.email ?? "your email"}) and link Google, Apple, or
                  enterprise SSO right away — clicking a provider opens its account chooser directly.
                </p>
                <SignInMethodsCard variant="glass" />
              </>
            )}

            {step === "workspace" && (
              <>
                <h1 {...stylex.props(styles.h)}>Connect Google Workspace</h1>
                <p {...stylex.props(styles.p)}>
                  Kanzen reads forwarded household mail, syncs calendars, and provisions operational mailboxes through
                  your Workspace domain. Credentials are sealed at rest with AES-256-GCM.
                </p>

                {wsQ.data?.connected ? (
                  <div {...stylex.props(styles.glassNote)} data-testid="onboard-ws-connected">
                    Connected to <strong>{wsQ.data.domain}</strong> ✓
                  </div>
                ) : (
                  <>
                    <div {...stylex.props(styles.grid2)}>
                      <div {...stylex.props(styles.field)}>
                        <label htmlFor="ob-ws-domain" {...stylex.props(styles.label)}>
                          Workspace domain
                        </label>
                        <input
                          id="ob-ws-domain"
                          {...stylex.props(styles.bigInput)}
                          value={wsDomain}
                          onChange={(e) => setWsDomain(e.target.value)}
                          placeholder="carter-household.com"
                        />
                      </div>
                      <div {...stylex.props(styles.field)}>
                        <label htmlFor="ob-ws-email" {...stylex.props(styles.label)}>
                          Service-account email
                        </label>
                        <input
                          id="ob-ws-email"
                          {...stylex.props(styles.bigInput)}
                          value={wsSaEmail}
                          onChange={(e) => setWsSaEmail(e.target.value)}
                          placeholder="kanzen@project.iam.gserviceaccount.com"
                        />
                      </div>
                    </div>
                    <div {...stylex.props(styles.field)}>
                      <label htmlFor="ob-ws-json" {...stylex.props(styles.label)}>
                        Service-account JSON key (optional now — or connect later in Settings)
                      </label>
                      <textarea
                        id="ob-ws-json"
                        {...stylex.props(styles.bigTextarea)}
                        value={wsJson}
                        onChange={(e) => setWsJson(e.target.value)}
                        placeholder='{"type":"service_account","client_email":"…","private_key":"…"}'
                        spellCheck={false}
                      />
                    </div>
                    <button
                      type="button"
                      disabled={!canConnectWs}
                      {...stylex.props(styles.secondaryGlassBtn)}
                      onClick={() => void handleConnectWorkspaceInline()}
                    >
                      Connect Workspace now
                    </button>
                  </>
                )}
                {wsNotice && <div {...stylex.props(styles.okNote)}>{wsNotice}</div>}
              </>
            )}

            {step === "first_property" && (
              <>
                <h1 {...stylex.props(styles.h)}>Add your first property</h1>
                <p {...stylex.props(styles.p)}>
                  Everything in Kanzen lives somewhere — a primary residence, pied-à-terre, or family office. Add your
                  flagship property to anchor rooms, staff, and inventory.
                </p>
                <div {...stylex.props(styles.field)}>
                  <label htmlFor="pn" {...stylex.props(styles.label)}>
                    Property name
                  </label>
                  <input
                    id="pn"
                    {...stylex.props(styles.bigInput)}
                    value={propName}
                    onChange={(e) => setPropName(e.target.value)}
                    placeholder="Wardian — Apt 5206"
                  />
                </div>
                <div {...stylex.props(styles.grid2)}>
                  <div {...stylex.props(styles.field)}>
                    <label htmlFor="pa" {...stylex.props(styles.label)}>
                      Street address or city
                    </label>
                    <input
                      id="pa"
                      {...stylex.props(styles.bigInput)}
                      value={propAddr}
                      onChange={(e) => setPropAddr(e.target.value)}
                      placeholder="Marsh Wall, London E14"
                    />
                  </div>
                  <div {...stylex.props(styles.field)}>
                    <label htmlFor="pc" {...stylex.props(styles.label)}>
                      Jurisdiction &amp; base currency
                    </label>
                    <select
                      id="pc"
                      {...stylex.props(styles.bigInput)}
                      value={country}
                      onChange={(e) => setCountry(e.target.value)}
                    >
                      <option value="uk">United Kingdom (GBP)</option>
                      <option value="sg">Singapore (SGD)</option>
                      <option value="us">United States (USD)</option>
                      <option value="eu">European Union (EUR)</option>
                      <option value="ch">Switzerland (CHF)</option>
                    </select>
                  </div>
                </div>
              </>
            )}

            {step === "initial_people" && (
              <>
                <h1 {...stylex.props(styles.h)}>{STEP_LABEL[step]}</h1>
                <p {...stylex.props(styles.p)}>
                  Add principals, household managers, or staff as users of this workspace. Each invited person receives
                  a dedicated invitation link and can connect their own Google, Apple, or SSO logins anytime.
                </p>
                <WorkspaceInvitePanel variant="glass" />
              </>
            )}

            {step === "mailboxes" && (
              <>
                <h1 {...stylex.props(styles.h)}>{STEP_LABEL[step]}</h1>
                <p {...stylex.props(styles.p)}>
                  Kanzen routes household mail through five structured operational aliases so deliveries, bills, vendor
                  quotes, and concierge requests triage automatically.
                </p>

                <div {...stylex.props(styles.mailboxGrid)}>
                  {CANONICAL_MAILBOXES.map((mb) => {
                    const domain = wsQ.data?.domain ?? "your-domain.family";
                    return (
                      <div key={mb} {...stylex.props(styles.mailboxChip)}>
                        {mb}@{domain}
                      </div>
                    );
                  })}
                </div>

                {wsQ.data?.connected ? (
                  <button
                    type="button"
                    disabled={busy}
                    {...stylex.props(styles.secondaryGlassBtn)}
                    onClick={() => void handleProvisionMailboxes()}
                  >
                    Provision operational mailboxes
                  </button>
                ) : (
                  <div {...stylex.props(styles.glassNote)}>
                    Once Google Workspace is connected in Settings → Integrations, one click provisions all five aliases
                    on your domain.
                  </div>
                )}

                {mbNotice && <div {...stylex.props(styles.okNote)}>{mbNotice}</div>}
              </>
            )}

            {step === "optional_integrations" && (
              <>
                <h1 {...stylex.props(styles.h)}>{STEP_LABEL[step]}</h1>
                <p {...stylex.props(styles.p)}>
                  Choose your default reporting currency for multi-jurisdiction rollups. Read-only bank feeds and market
                  quote providers can be connected anytime from Finance and Wealth.
                </p>

                <div {...stylex.props(styles.field)}>
                  <label htmlFor="ob-disp-ccy" {...stylex.props(styles.label)}>
                    Default workspace display currency
                  </label>
                  <select
                    id="ob-disp-ccy"
                    {...stylex.props(styles.bigInput)}
                    value={displayCurrency}
                    onChange={(e) => setDisplayCurrency(e.target.value)}
                  >
                    <option value="native">Native per property / entity (no FX conversion)</option>
                    <option value="GBP">British Pound (GBP)</option>
                    <option value="SGD">Singapore Dollar (SGD)</option>
                    <option value="USD">US Dollar (USD)</option>
                    <option value="EUR">Euro (EUR)</option>
                  </select>
                </div>
              </>
            )}

            {step === "tour" && (
              <>
                <h1 {...stylex.props(styles.h)}>You're ready 🎉</h1>
                <p {...stylex.props(styles.p)}>
                  Your workspace is configured. Every invited member can sign in with one click and manage their own
                  connected logins under Account &amp; sign-in.
                </p>

                <div {...stylex.props(styles.summaryGrid)}>
                  <div {...stylex.props(styles.summaryTile)}>
                    <div {...stylex.props(styles.summaryNum)}>{idsQ.data?.identities.length ?? 1}</div>
                    <div {...stylex.props(styles.summaryLbl)}>Sign-in methods linked to your account</div>
                  </div>
                  <div {...stylex.props(styles.summaryTile)}>
                    <div {...stylex.props(styles.summaryNum)}>{propsQ.data?.length ?? 0}</div>
                    <div {...stylex.props(styles.summaryLbl)}>Properties in this workspace</div>
                  </div>
                  <div {...stylex.props(styles.summaryTile)}>
                    <div {...stylex.props(styles.summaryNum)}>{membersQ.data?.length ?? 1}</div>
                    <div {...stylex.props(styles.summaryLbl)}>Active &amp; invited workspace members</div>
                  </div>
                  <div {...stylex.props(styles.summaryTile)}>
                    <div {...stylex.props(styles.summaryNum)}>
                      {wsQ.data?.connected ? wsQ.data.domain : "Ready when needed"}
                    </div>
                    <div {...stylex.props(styles.summaryLbl)}>Google Workspace integration</div>
                  </div>
                </div>
              </>
            )}

            {error && (
              <div {...stylex.props(styles.err)} role="alert">
                {error}
              </div>
            )}
          </div>
          </div>

          <div {...stylex.props(styles.actions)}>
            {step === "verify_email" && (
              <button
                type="button"
                disabled={busy}
                {...stylex.props(styles.primary)}
                onClick={() => void next("verify_email")}
                data-testid="step-primary"
              >
                I've verified my email
              </button>
            )}

            {step === "workspace" && (
              <>
                <button
                  type="button"
                  disabled={busy}
                  {...stylex.props(styles.primary)}
                  onClick={() => void next("workspace")}
                  data-testid="step-primary"
                >
                  {wsQ.data?.connected ? "Continue" : "Connect later"}
                </button>
                <button
                  type="button"
                  {...stylex.props(styles.skip)}
                  onClick={() => void next("workspace")}
                  data-testid="step-skip"
                >
                  Skip for now
                </button>
              </>
            )}

            {step === "first_property" && (
              <>
                <button
                  type="button"
                  disabled={busy || propName.trim().length < 2}
                  {...stylex.props(styles.primary)}
                  data-testid="step-primary"
                  onClick={() =>
                    void next("first_property", async () => {
                      await createProperty(
                        {
                          name: propName.trim(),
                          address: propAddr.trim() || null,
                          jurisdiction: country,
                          propType: "residential",
                          ownership: "owned",
                          currency: CURRENCY[country] ?? "GBP",
                        },
                        token,
                      );
                      await qc.invalidateQueries({ queryKey: ["properties"] });
                    })
                  }
                >
                  Save &amp; continue
                </button>
                <button
                  type="button"
                  {...stylex.props(styles.skip)}
                  onClick={() => void next("first_property")}
                  data-testid="step-skip"
                >
                  Skip for now
                </button>
              </>
            )}

            {(step === "initial_people" || step === "mailboxes") && (
              <>
                <button
                  type="button"
                  disabled={busy}
                  {...stylex.props(styles.primary)}
                  onClick={() => void next(step)}
                  data-testid="step-primary"
                >
                  Continue
                </button>
                <button
                  type="button"
                  {...stylex.props(styles.skip)}
                  onClick={() => void next(step)}
                  data-testid="step-skip"
                >
                  Skip for now
                </button>
              </>
            )}

            {step === "optional_integrations" && (
              <>
                <button
                  type="button"
                  disabled={busy}
                  {...stylex.props(styles.primary)}
                  onClick={() =>
                    void next("optional_integrations", async () => {
                      if (prefsQ.data && displayCurrency !== prefsQ.data.displayCurrency) {
                        await updateTenantPreferences(token, {
                          ...prefsQ.data,
                          displayCurrency,
                        });
                        await qc.invalidateQueries({ queryKey: ["tenant-preferences"] });
                      }
                    })
                  }
                  data-testid="step-primary"
                >
                  Continue
                </button>
                <button
                  type="button"
                  {...stylex.props(styles.skip)}
                  onClick={() => void next("optional_integrations")}
                  data-testid="step-skip"
                >
                  Skip for now
                </button>
              </>
            )}

            {step === "tour" && (
              <button
                type="button"
                disabled={busy}
                {...stylex.props(styles.primary)}
                onClick={() => void next("tour")}
                data-testid="step-primary"
              >
                Finish setup
              </button>
            )}
          </div>
        </section>
      </div>
    </div>
  );
}
