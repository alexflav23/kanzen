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
import { Pill } from "../components/Pill";
import { BulkImportWizard } from "../features/onboarding/BulkImportWizard";
import { RestructurePanel } from "../features/onboarding/RestructurePanel";
import { SignInMethodsCard } from "../features/account/SignInMethodsCard";
import { WorkspaceInvitePanel } from "../features/account/WorkspaceInvitePanel";

const styles = stylex.create({
  screen: {
    minHeight: "calc(100vh - 0px)",
    display: "flex",
    flexDirection: "column",
    alignItems: "center",
    padding: "24px 20px 48px",
  },
  bannerWrap: {
    width: "680px",
    maxWidth: "100%",
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    gap: "12px",
    padding: "12px 16px",
    marginBottom: "18px",
    borderRadius: radius.md,
    border: `1px solid ${colors.accent}`,
    backgroundColor: colors.accentSoft,
    color: colors.ink,
    fontSize: "13px",
    fontWeight: 500,
    boxSizing: "border-box",
  },
  modeBar: { display: "flex", gap: "8px", marginBottom: "20px", flexWrap: "wrap" },
  modeBtn: {
    padding: "7px 14px",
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
  wideWrap: { width: "920px", maxWidth: "100%" },
  card: {
    width: "680px",
    maxWidth: "100%",
    border: `1px solid ${colors.line}`,
    borderRadius: radius.lg,
    backgroundColor: colors.bgElev,
    padding: "32px 32px 28px",
    boxShadow: colors.shadow2,
    marginBottom: "24px",
    boxSizing: "border-box",
  },
  brand: {
    display: "flex",
    alignItems: "center",
    gap: "10px",
    fontWeight: 600,
    fontSize: "16px",
    marginBottom: "20px",
  },
  mark: {
    width: "28px",
    height: "28px",
    borderRadius: "8px",
    backgroundColor: colors.ink,
    color: colors.bgElev,
    display: "grid",
    placeItems: "center",
    fontSize: "15px",
  },
  strip: { display: "flex", alignItems: "center", gap: "6px", marginBottom: "26px", flexWrap: "wrap" },
  pip: {
    display: "flex",
    alignItems: "center",
    gap: "7px",
    fontSize: "12px",
    color: colors.ink3,
    padding: "5px 10px",
    borderRadius: "999px",
    border: `1px solid ${colors.line}`,
    backgroundColor: "transparent",
  },
  pipClickable: { cursor: "pointer" },
  pipDone: { color: colors.accent, borderColor: colors.accent, backgroundColor: colors.accentSoft },
  pipNow: { color: colors.ink, borderColor: colors.ink3, fontWeight: 600 },
  tick: {
    width: "16px",
    height: "16px",
    borderRadius: "999px",
    backgroundColor: colors.accent,
    color: colors.accentInk,
    display: "grid",
    placeItems: "center",
  },
  num: {
    width: "16px",
    height: "16px",
    borderRadius: "999px",
    border: `1px solid currentColor`,
    display: "grid",
    placeItems: "center",
    fontSize: "10px",
    fontWeight: 700,
  },
  h: {
    fontSize: "22px",
    fontWeight: 700,
    color: colors.ink,
    marginBottom: "6px",
    letterSpacing: "-0.01em",
  },
  p: { fontSize: "14px", color: colors.ink3, lineHeight: 1.5, marginBottom: "18px" },
  field: { marginBottom: "14px" },
  grid2: {
    display: "grid",
    gridTemplateColumns: "1fr 1fr",
    gap: "12px",
    "@media (max-width: 640px)": { gridTemplateColumns: "1fr" },
  },
  label: { display: "block", fontSize: "12px", color: colors.ink3, marginBottom: "5px", fontWeight: 500 },
  input: {
    width: "100%",
    boxSizing: "border-box",
    padding: "10px 12px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "14px",
    outline: "none",
    ":focus": { borderColor: colors.accent },
  },
  textarea: {
    width: "100%",
    boxSizing: "border-box",
    padding: "10px 12px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "12.5px",
    fontFamily: "monospace",
    minHeight: "76px",
    resize: "vertical",
    outline: "none",
    ":focus": { borderColor: colors.accent },
  },
  actions: {
    display: "flex",
    alignItems: "center",
    gap: "12px",
    marginTop: "26px",
    paddingTop: "20px",
    borderTop: `1px solid ${colors.line}`,
    flexWrap: "wrap",
  },
  primary: {
    padding: "11px 20px",
    borderRadius: radius.md,
    border: 0,
    backgroundColor: colors.accent,
    color: colors.accentInk,
    fontSize: "14px",
    fontWeight: 600,
    cursor: "pointer",
    ":disabled": { opacity: 0.6, cursor: "wait" },
  },
  secondaryBtn: {
    padding: "9px 15px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "13px",
    fontWeight: 600,
    cursor: "pointer",
    ":disabled": { opacity: 0.5, cursor: "not-allowed" },
  },
  skip: {
    background: "transparent",
    border: 0,
    color: colors.ink3,
    fontSize: "13px",
    cursor: "pointer",
    textDecoration: "underline",
    marginLeft: "auto",
  },
  note: {
    fontSize: "12.5px",
    color: colors.ink3,
    backgroundColor: colors.bgSunken,
    borderRadius: radius.md,
    padding: "12px 14px",
    marginBottom: "16px",
    lineHeight: 1.45,
  },
  mailboxGrid: {
    display: "flex",
    flexWrap: "wrap",
    gap: "8px",
    marginBottom: "14px",
  },
  summaryGrid: {
    display: "grid",
    gridTemplateColumns: "1fr 1fr",
    gap: "10px",
    marginBottom: "18px",
    "@media (max-width: 640px)": { gridTemplateColumns: "1fr" },
  },
  summaryTile: {
    padding: "14px 16px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgSunken,
  },
  summaryNum: {
    fontSize: "20px",
    fontWeight: 700,
    color: colors.ink,
    marginBottom: "2px",
  },
  summaryLbl: {
    fontSize: "12.5px",
    color: colors.ink3,
  },
  inlineLink: {
    color: colors.accent,
    fontWeight: 600,
    textDecoration: "none",
  },
  okNote: {
    marginTop: "10px",
    fontSize: "12.5px",
    color: colors.positive,
    fontWeight: 500,
  },
  err: {
    marginTop: "12px",
    fontSize: "12.5px",
    color: colors.danger,
    backgroundColor: colors.dangerSoft,
    borderRadius: radius.sm,
    padding: "8px 10px",
  },
});

const CANONICAL_MAILBOXES = ["deliveries", "accounts", "house", "vendors", "concierge"] as const;

/**
 * F46 / F01 / F24 / F32 / #30 — Complete Workspace Onboarding Wizard:
 *  1. Verify email & attach multi-login providers (Google, Apple, SSO) to founder's account
 *  2. Connect Google Workspace (or defer)
 *  3. Add first property
 *  4. Invite workspace users (Principal / Manager / Staff) with shareable capability links
 *  5. Provision operational mailboxes
 *  6. Configure display currency & optional read-only feeds
 *  7. Review summary & launch into workspace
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

  if (isLoading) return <div {...stylex.props(styles.screen)} data-testid="onboard">Loading…</div>;

  const step = activeStep;
  const backendIdx = STEP_ORDER.indexOf(backendStep as (typeof STEP_ORDER)[number]);
  const idx = STEP_ORDER.indexOf(step as (typeof STEP_ORDER)[number]);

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
      setWsNotice(`Connected ${wsDomain.trim()} and encrypted service-account credentials.`);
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

  return (
    <div {...stylex.props(styles.screen)} data-testid="onboard">
      {!data?.completed && (
        <div {...stylex.props(styles.bannerWrap)} role="status" data-testid="setup-banner">
          <span>Welcome to Kanzen — guided workspace setup ({idx + 1} of {STEP_ORDER.length})</span>
          <Pill tone="accent">In progress</Pill>
        </div>
      )}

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
          <div {...stylex.props(styles.card)}>
            <div {...stylex.props(styles.h)}>You're all set 🎉</div>
            <div {...stylex.props(styles.p)}>
              Your household is ready. Manage your connected logins anytime under{" "}
              <Link to="/account" {...stylex.props(styles.inlineLink)}>
                Account &amp; sign-in
              </Link>
              , or use Bulk CSV import and Asset restructure below.
            </div>
            <button
              type="button"
              {...stylex.props(styles.primary)}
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

      {mode === "setup" && !data?.completed && (
        <div {...stylex.props(styles.card)}>
          <div {...stylex.props(styles.brand)}>
            <span {...stylex.props(styles.mark)}>完</span> Set up your household
          </div>

          <div {...stylex.props(styles.strip)} aria-label="Setup progress">
            {STEP_ORDER.map((s, i) => {
              const isDone = i < backendIdx;
              const isNow = i === idx;
              return (
                <button
                  key={s}
                  type="button"
                  disabled={i > backendIdx}
                  onClick={() => {
                    if (i <= backendIdx) setViewStepOverride(s);
                  }}
                  {...stylex.props(
                    styles.pip,
                    i <= backendIdx && styles.pipClickable,
                    isDone && styles.pipDone,
                    isNow && styles.pipNow,
                  )}
                >
                  {isDone ? (
                    <span {...stylex.props(styles.tick)}>
                      <Check size={10} />
                    </span>
                  ) : (
                    <span {...stylex.props(styles.num)}>{i + 1}</span>
                  )}
                  {STEP_LABEL[s]?.split(" ")[0] ?? s}
                </button>
              );
            })}
          </div>

          {step === "verify_email" && (
            <>
              <div {...stylex.props(styles.h)}>Verify your email</div>
              <div {...stylex.props(styles.p)}>
                Confirm your primary workspace address ({me?.email ?? "your email"}) and optionally connect Google,
                Apple, or SSO to your own account right now so future sign-ins are effortless.
              </div>

              <SignInMethodsCard compact />

              <div {...stylex.props(styles.actions)}>
                <button
                  type="button"
                  disabled={busy}
                  {...stylex.props(styles.primary)}
                  onClick={() => void next("verify_email")}
                  data-testid="step-primary"
                >
                  I've verified my email
                </button>
              </div>
            </>
          )}

          {step === "workspace" && (
            <>
              <div {...stylex.props(styles.h)}>Connect Google Workspace</div>
              <div {...stylex.props(styles.p)}>
                Kanzen reads forwarded household mail, syncs calendars, and provisions operational mailboxes through
                your Workspace domain. Credentials are sealed at rest with AES-256-GCM.
              </div>

              {wsQ.data?.connected ? (
                <div {...stylex.props(styles.note)} data-testid="onboard-ws-connected">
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
                        {...stylex.props(styles.input)}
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
                        {...stylex.props(styles.input)}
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
                      {...stylex.props(styles.textarea)}
                      value={wsJson}
                      onChange={(e) => setWsJson(e.target.value)}
                      placeholder='{"type":"service_account","client_email":"…","private_key":"…"}'
                      spellCheck={false}
                    />
                  </div>
                  <button
                    type="button"
                    disabled={!canConnectWs}
                    {...stylex.props(styles.secondaryBtn)}
                    onClick={() => void handleConnectWorkspaceInline()}
                  >
                    Connect Workspace now
                  </button>
                </>
              )}

              {wsNotice && <div {...stylex.props(styles.okNote)}>{wsNotice}</div>}

              <div {...stylex.props(styles.actions)}>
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
                  Skip
                </button>
              </div>
            </>
          )}

          {step === "first_property" && (
            <>
              <div {...stylex.props(styles.h)}>Add your first property</div>
              <div {...stylex.props(styles.p)}>
                Everything in Kanzen lives somewhere — a primary residence, pied-à-terre, or family office. Add your
                main property to anchor locations, staff, and inventory.
              </div>
              <div {...stylex.props(styles.field)}>
                <label htmlFor="pn" {...stylex.props(styles.label)}>
                  Property name
                </label>
                <input
                  id="pn"
                  {...stylex.props(styles.input)}
                  value={propName}
                  onChange={(e) => setPropName(e.target.value)}
                  placeholder="Wardian — Apt 5206"
                />
              </div>
              <div {...stylex.props(styles.field)}>
                <label htmlFor="pa" {...stylex.props(styles.label)}>
                  Address
                </label>
                <input
                  id="pa"
                  {...stylex.props(styles.input)}
                  value={propAddr}
                  onChange={(e) => setPropAddr(e.target.value)}
                  placeholder="Wardian, London E14"
                />
              </div>
              <div {...stylex.props(styles.field)}>
                <label htmlFor="pc" {...stylex.props(styles.label)}>
                  Country &amp; base currency
                </label>
                <select
                  id="pc"
                  {...stylex.props(styles.input)}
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
              <div {...stylex.props(styles.actions)}>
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
              </div>
            </>
          )}

          {step === "initial_people" && (
            <>
              <div {...stylex.props(styles.h)}>{STEP_LABEL[step]}</div>
              <div {...stylex.props(styles.p)}>
                Add principals, household managers, or staff as users of this workspace. Each invited person gets a
                dedicated invitation link and can configure their own Google, Apple, or SSO logins when they join or at
                any later stage.
              </div>

              <WorkspaceInvitePanel />

              <div {...stylex.props(styles.actions)}>
                <button
                  type="button"
                  disabled={busy}
                  {...stylex.props(styles.primary)}
                  onClick={() => void next("initial_people")}
                  data-testid="step-primary"
                >
                  Continue
                </button>
                <button
                  type="button"
                  {...stylex.props(styles.skip)}
                  onClick={() => void next("initial_people")}
                  data-testid="step-skip"
                >
                  Skip
                </button>
              </div>
            </>
          )}

          {step === "mailboxes" && (
            <>
              <div {...stylex.props(styles.h)}>{STEP_LABEL[step]}</div>
              <div {...stylex.props(styles.p)}>
                Kanzen routes household mail through structured operational addresses so deliveries, invoices, vendor
                quotes, and concierge threads triage automatically.
              </div>

              <div {...stylex.props(styles.mailboxGrid)}>
                {CANONICAL_MAILBOXES.map((mb) => {
                  const domain = wsQ.data?.domain ?? "your-domain.family";
                  return (
                    <Pill key={mb} tone={wsQ.data?.connected ? "accent" : "default"}>
                      {mb}@{domain}
                    </Pill>
                  );
                })}
              </div>

              {wsQ.data?.connected ? (
                <button
                  type="button"
                  disabled={busy}
                  {...stylex.props(styles.secondaryBtn)}
                  onClick={() => void handleProvisionMailboxes()}
                >
                  Provision operational mailboxes
                </button>
              ) : (
                <div {...stylex.props(styles.note)}>
                  Once Google Workspace is connected in Settings → Integrations, one click provisions all five aliases
                  on your domain.
                </div>
              )}

              {mbNotice && <div {...stylex.props(styles.okNote)}>{mbNotice}</div>}

              <div {...stylex.props(styles.actions)}>
                <button
                  type="button"
                  disabled={busy}
                  {...stylex.props(styles.primary)}
                  onClick={() => void next("mailboxes")}
                  data-testid="step-primary"
                >
                  Continue
                </button>
                <button
                  type="button"
                  {...stylex.props(styles.skip)}
                  onClick={() => void next("mailboxes")}
                  data-testid="step-skip"
                >
                  Skip
                </button>
              </div>
            </>
          )}

          {step === "optional_integrations" && (
            <>
              <div {...stylex.props(styles.h)}>{STEP_LABEL[step]}</div>
              <div {...stylex.props(styles.p)}>
                Choose your default reporting currency for multi-jurisdiction rollups. Read-only bank feeds and market
                quote providers can be connected anytime from Finance and Wealth.
              </div>

              <div {...stylex.props(styles.field)}>
                <label htmlFor="ob-disp-ccy" {...stylex.props(styles.label)}>
                  Default workspace display currency
                </label>
                <select
                  id="ob-disp-ccy"
                  {...stylex.props(styles.input)}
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

              <div {...stylex.props(styles.actions)}>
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
                  Skip
                </button>
              </div>
            </>
          )}

          {step === "tour" && (
            <>
              <div {...stylex.props(styles.h)}>You're ready 🎉</div>
              <div {...stylex.props(styles.p)}>
                Your workspace is configured. Every invited member can sign in and manage their own connected logins
                under Account &amp; sign-in.
              </div>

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

              <div {...stylex.props(styles.actions)}>
                <button
                  type="button"
                  disabled={busy}
                  {...stylex.props(styles.primary)}
                  onClick={() => void next("tour")}
                  data-testid="step-primary"
                >
                  Finish setup
                </button>
              </div>
            </>
          )}

          {error && (
            <div {...stylex.props(styles.err)} role="alert">
              {error}
            </div>
          )}
        </div>
      )}
    </div>
  );
}
