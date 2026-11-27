import * as stylex from "@stylexjs/stylex";
import { useEffect, useMemo, useState } from "react";
import { colors, radius } from "../styles/tokens.stylex";
import { getMe, PERSONAS, type Persona } from "../services/auth";
import {
  buildHostedAuthorizeUrl,
  cognitoEnabled,
  cognitoHostedEnabled,
  exchangeHostedAuthCode,
  signIn as cognitoSignIn,
  type SignInStep,
} from "../services/cognito";
import { useAuth } from "../state/AuthContext";
import { ApiError } from "../services/http";
import { createTenant, slugify } from "../services/tenants";
import { KanzenCrestBadge } from "../components/KanzenCrestBadge";
import { ThemeQuickBar } from "../components/ThemePicker";
import { Pill } from "../components/Pill";
import { FederatedPromptModal, type FederatedModalConfig } from "./FederatedPromptModal";
import { AppleMark, GoogleMark, SsoKeyMark } from "./ProviderIcons";

const HOSTED_UI_URL = import.meta.env.VITE_COGNITO_HOSTED_URL as string | undefined;
const AUTH_MODE_KEY = "kanzen.authMode";

const styles = stylex.create({
  screen: {
    minHeight: "100vh",
    display: "grid",
    placeItems: "center",
    padding: "28px 16px",
    backgroundColor: colors.bg,
    color: colors.ink,
    fontFamily: "system-ui, -apple-system, sans-serif",
    position: "relative",
  },
  themeCorner: { position: "fixed", top: "18px", right: "20px", zIndex: 10 },
  card: {
    width: "min(430px, 100%)",
    border: `1px solid ${colors.line}`,
    borderRadius: radius.lg,
    backgroundColor: colors.bgElev,
    padding: "32px 28px",
    boxShadow: colors.shadow2,
    boxSizing: "border-box",
  },
  brandRow: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    gap: "10px",
    marginBottom: "4px",
  },
  brand: { display: "flex", alignItems: "center", gap: "10px", fontWeight: 600, fontSize: "17px" },
  sub: { color: colors.ink3, fontSize: "13px", margin: "8px 0 18px", lineHeight: 1.45 },
  ssoStack: {
    display: "flex",
    flexDirection: "column",
    gap: "8px",
    marginBottom: "14px",
  },
  ssoRow2: {
    display: "grid",
    gridTemplateColumns: "1fr 1fr",
    gap: "8px",
  },
  ssoBtn: {
    display: "inline-flex",
    alignItems: "center",
    justifyContent: "center",
    gap: "8px",
    width: "100%",
    boxSizing: "border-box",
    padding: "10px 12px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "13.5px",
    fontWeight: 600,
    textAlign: "center",
    textDecoration: "none",
    cursor: "pointer",
    ":hover": {
      borderColor: colors.lineStrong,
    },
    ":disabled": {
      opacity: 0.55,
      cursor: "not-allowed",
    },
  },
  ssoSubBtn: {
    display: "inline-flex",
    alignItems: "center",
    justifyContent: "center",
    gap: "7px",
    width: "100%",
    boxSizing: "border-box",
    padding: "8px 12px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: "transparent",
    color: colors.ink2,
    fontSize: "12.5px",
    fontWeight: 500,
    cursor: "pointer",
    ":hover": {
      borderColor: colors.lineStrong,
      color: colors.ink,
    },
  },
  divider: {
    display: "flex",
    alignItems: "center",
    gap: "10px",
    margin: "14px 0",
    color: colors.ink3,
    fontSize: "11px",
    textTransform: "uppercase",
    letterSpacing: "0.08em",
  },
  dividerLine: {
    flex: 1,
    height: "1px",
    backgroundColor: colors.line,
  },
  field: { marginBottom: "12px" },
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
  domain: { fontSize: "12px", color: colors.ink3, marginTop: "5px" },
  slugStrong: { color: colors.accent, fontWeight: 600 },
  hint: { fontSize: "11.5px", color: colors.ink3, marginTop: "6px", lineHeight: 1.4 },
  submit: {
    width: "100%",
    padding: "11px 14px",
    marginTop: "6px",
    borderRadius: radius.md,
    border: 0,
    backgroundColor: colors.accent,
    color: colors.accentInk,
    fontSize: "14px",
    fontWeight: 600,
    cursor: "pointer",
    ":disabled": { opacity: 0.55, cursor: "not-allowed" },
  },
  err: {
    marginTop: "12px",
    fontSize: "12.5px",
    color: colors.danger,
    backgroundColor: colors.dangerSoft,
    borderRadius: radius.sm,
    padding: "8px 10px",
  },
  switch: {
    marginTop: "16px",
    paddingTop: "14px",
    borderTop: `1px solid ${colors.line}`,
    fontSize: "13px",
    color: colors.ink3,
    textAlign: "center",
  },
  link: {
    background: "transparent",
    border: 0,
    color: colors.accent,
    cursor: "pointer",
    fontSize: "13px",
    fontWeight: 600,
    padding: 0,
  },
  demoBox: {
    marginTop: "18px",
    padding: "14px",
    borderRadius: radius.md,
    backgroundColor: colors.bgSunken,
    border: `1px solid ${colors.line}`,
  },
  demoHead: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    gap: "8px",
    marginBottom: "6px",
  },
  demoTitle: {
    fontSize: "11px",
    letterSpacing: "0.08em",
    textTransform: "uppercase",
    color: colors.ink2,
    fontWeight: 600,
  },
  demoDesc: {
    fontSize: "12px",
    color: colors.ink3,
    marginBottom: "10px",
    lineHeight: 1.4,
  },
  demoGrid: {
    display: "grid",
    gridTemplateColumns: "1fr 1fr",
    gap: "7px",
  },
  persona: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    width: "100%",
    padding: "9px 11px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    cursor: "pointer",
    color: colors.ink,
    fontSize: "13px",
    textAlign: "left",
  },
  name: { fontWeight: 600 },
  role: { fontSize: "11px", color: colors.ink3, textTransform: "capitalize" },
  busy: { opacity: 0.6, cursor: "wait" },
});

const DEMO_EMAILS = new Set(PERSONAS.map((p) => p.email.toLowerCase()));

/**
 * Unified Cognito-first sign-in + Federated SSO (Google / Apple / OIDC / SAML) + F46 workspace creation + isolated Demo Mode.
 * - Supports multi-login identities per Kanzen user: once Google, Apple, or enterprise SSO is linked to an account,
 *   signing in with any linked provider resolves to that user's workspace & role.
 * - Creating a workspace (`POST /api/tenants`) launches directly into `/onboard` so the founder can connect sign-in
 *   methods, add properties, and invite workspace members.
 */
export function DevLogin() {
  const { signIn, setToken } = useAuth();
  const [mode, setMode] = useState<"signin" | "signup">(() => {
    if (typeof window !== "undefined" && sessionStorage.getItem(AUTH_MODE_KEY) === "signup") {
      sessionStorage.removeItem(AUTH_MODE_KEY);
      return "signup";
    }
    return "signin";
  });
  const [step, setStep] = useState<"credentials" | "mfa" | "newPassword">("credentials");
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [fedModal, setFedModal] = useState<FederatedModalConfig | null>(null);

  // Real sign-in state
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [code, setCode] = useState("");
  const [newPassword, setNewPassword] = useState("");
  const [pendingChallenge, setPendingChallenge] = useState<((v: string) => Promise<SignInStep>) | null>(null);

  // Workspace signup state
  const [workspace, setWorkspace] = useState("");
  const [adminName, setAdminName] = useState("");
  const [adminEmail, setAdminEmail] = useState("");
  const slug = useMemo(() => slugify(workspace), [workspace]);

  // Legacy fallback for hash/code tokens if landing directly on `/` instead of `/auth/callback`
  useEffect(() => {
    if (typeof window === "undefined") return;
    const searchParams = new URLSearchParams(window.location.search);
    const authCode = searchParams.get("code");
    if (authCode && cognitoHostedEnabled && window.location.pathname !== "/auth/callback") {
      setBusy("sso");
      window.history.replaceState({}, "", "/");
      void exchangeHostedAuthCode(authCode).then((idToken) => {
        if (idToken) setToken?.(idToken);
        else {
          setError("SSO sign-in could not be completed — please try again.");
          setBusy(null);
        }
      });
      return;
    }
    if (!window.location.hash.includes("id_token=")) return;
    const params = new URLSearchParams(window.location.hash.replace(/^#/, ""));
    const idToken = params.get("id_token");
    if (idToken) {
      window.history.replaceState({}, "", window.location.pathname);
      setToken?.(idToken);
    }
  }, [setToken]);

  const startFederatedSignIn = async (provider: "Google" | "SignInWithApple" | "SSO") => {
    setError(null);
    if (cognitoHostedEnabled && provider !== "SSO") {
      const url = await buildHostedAuthorizeUrl(provider, { mode: "signin", returnTo: "/" });
      if (url) {
        window.location.assign(url);
        return;
      }
    }
    if (HOSTED_UI_URL && provider !== "SSO") {
      window.location.assign(HOSTED_UI_URL);
      return;
    }
    setFedModal({ initialProvider: provider, mode: "signin", defaultEmail: email.trim() || undefined });
  };

  const handleLocalFederatedSignIn = async (idToken: string) => {
    try {
      await getMe(idToken);
      setFedModal(null);
      setToken?.(idToken);
    } catch (err) {
      if (err instanceof ApiError && err.status === 403) {
        throw new Error(
          "No Kanzen workspace account is linked to that login yet. Sign in with your workspace email first and connect it under Account, accept an invite link, or create a workspace.",
        );
      }
      throw err;
    }
  };

  const handleCognitoStep = (s: SignInStep) => {
    switch (s.kind) {
      case "success":
        setToken?.(s.idToken);
        break;
      case "error":
        setError(s.message);
        setBusy(null);
        break;
      case "mfa":
        setPendingChallenge(() => s.submit);
        setStep("mfa");
        setBusy(null);
        break;
      case "newPassword":
        setPendingChallenge(() => s.submit);
        setStep("newPassword");
        setBusy(null);
        break;
    }
  };

  const onRealSignIn = async (e: React.FormEvent) => {
    e.preventDefault();
    const cleanEmail = email.trim().toLowerCase();
    if (!cleanEmail.includes("@")) return;
    setBusy("signin");
    setError(null);

    if (cognitoEnabled) {
      handleCognitoStep(await cognitoSignIn(cleanEmail, password));
      return;
    }

    if (DEMO_EMAILS.has(cleanEmail)) {
      setError("That address belongs to the sample household — pick it in Demo Mode below, or create a real workspace.");
      setBusy(null);
      return;
    }
    try {
      await signIn({ name: cleanEmail.split("@")[0], email: cleanEmail, role: "principal" });
    } catch (err) {
      setError(
        err instanceof ApiError
          ? err.detail
          : "No active workspace found for that email — create a workspace first or sign in with a linked Google / Apple account.",
      );
      setBusy(null);
    }
  };

  const onCognitoChallenge = (value: string) => async (e: React.FormEvent) => {
    e.preventDefault();
    if (!pendingChallenge) return;
    setBusy("challenge");
    setError(null);
    handleCognitoStep(await pendingChallenge(value));
  };

  const onPickDemo = async (p: Persona) => {
    setBusy(p.email);
    setError(null);
    try {
      await signIn(p);
    } catch (e) {
      setError(e instanceof ApiError ? e.detail : "Demo sign-in failed — is the backend running?");
      setBusy(null);
    }
  };

  const onSignup = async (e: React.FormEvent) => {
    e.preventDefault();
    setBusy("signup");
    setError(null);
    try {
      await createTenant({
        name: workspace.trim(),
        slug,
        principal: { name: adminName.trim(), email: adminEmail.trim() },
      });
      if (!cognitoEnabled) {
        if (typeof window !== "undefined") {
          window.history.pushState({}, "", "/onboard");
        }
        await signIn({ name: adminName.trim(), email: adminEmail.trim(), role: "principal" });
      } else {
        setMode("signin");
        setEmail(adminEmail.trim());
        setBusy(null);
      }
    } catch (err) {
      setError(err instanceof ApiError ? err.detail : "Could not create the workspace — is the backend running?");
      setBusy(null);
    }
  };

  const slugValid = slug.length >= 2;
  const canSubmitSignup =
    workspace.trim().length > 1 && adminName.trim().length > 0 && adminEmail.includes("@") && slugValid;
  const canSubmitSignin = email.trim().includes("@") && (!cognitoEnabled || password.length > 0);

  return (
    <div {...stylex.props(styles.screen)}>
      <div {...stylex.props(styles.themeCorner)}>
        <ThemeQuickBar />
      </div>

      <div {...stylex.props(styles.card)} data-testid="dev-login">
        <div {...stylex.props(styles.brandRow)}>
          <div {...stylex.props(styles.brand)}>
            <KanzenCrestBadge size={30} /> Kanzen
          </div>
          <Pill tone={cognitoEnabled ? "positive" : "accent"}>
            {cognitoEnabled ? "AWS Cognito" : "Local · Cognito ready"}
          </Pill>
        </div>

        {mode === "signin" ? (
          <>
            {step === "credentials" && (
              <>
                <div {...stylex.props(styles.sub)}>
                  Sign in with Google, Apple, SSO, or your household workspace email.
                </div>

                <div {...stylex.props(styles.ssoStack)}>
                  <div {...stylex.props(styles.ssoRow2)}>
                    <button
                      type="button"
                      disabled={busy !== null}
                      onClick={() => void startFederatedSignIn("Google")}
                      {...stylex.props(styles.ssoBtn)}
                      data-testid="sso-google"
                    >
                      <GoogleMark size={16} />
                      <span>Google</span>
                    </button>
                    <button
                      type="button"
                      disabled={busy !== null}
                      onClick={() => void startFederatedSignIn("SignInWithApple")}
                      {...stylex.props(styles.ssoBtn)}
                      data-testid="sso-apple"
                    >
                      <AppleMark size={16} />
                      <span>Apple</span>
                    </button>
                  </div>
                  <button
                    type="button"
                    disabled={busy !== null}
                    onClick={() => void startFederatedSignIn("SSO")}
                    {...stylex.props(styles.ssoSubBtn)}
                    data-testid="sso-enterprise"
                  >
                    <SsoKeyMark size={14} />
                    <span>Continue with enterprise SSO (OIDC / SAML)</span>
                  </button>
                </div>

                <div {...stylex.props(styles.divider)}>
                  <span {...stylex.props(styles.dividerLine)} />
                  <span>or workspace email</span>
                  <span {...stylex.props(styles.dividerLine)} />
                </div>

                <form onSubmit={onRealSignIn} data-testid="real-signin-form">
                  <div {...stylex.props(styles.field)}>
                    <label htmlFor="si-email" {...stylex.props(styles.label)}>Work or household email</label>
                    <input
                      id="si-email"
                      type="email"
                      autoComplete="username"
                      {...stylex.props(styles.input)}
                      value={email}
                      onChange={(e) => setEmail(e.target.value)}
                      placeholder="you@kanzen.family"
                    />
                  </div>
                  {cognitoEnabled && (
                    <div {...stylex.props(styles.field)}>
                      <label htmlFor="si-pw" {...stylex.props(styles.label)}>Password</label>
                      <input
                        id="si-pw"
                        type="password"
                        autoComplete="current-password"
                        {...stylex.props(styles.input)}
                        value={password}
                        onChange={(e) => setPassword(e.target.value)}
                      />
                    </div>
                  )}
                  <button
                    type="submit"
                    disabled={!canSubmitSignin || busy !== null}
                    {...stylex.props(styles.submit)}
                    data-testid="real-signin-submit"
                  >
                    {busy === "signin" ? "Signing in…" : cognitoEnabled ? "Sign in" : "Continue with workspace email"}
                  </button>
                </form>
              </>
            )}

            {step === "mfa" && (
              <>
                <div {...stylex.props(styles.sub)}>Enter the 6-digit verification code from your authenticator app.</div>
                <form onSubmit={onCognitoChallenge(code.trim())}>
                  <div {...stylex.props(styles.field)}>
                    <label htmlFor="si-mfa" {...stylex.props(styles.label)}>Authenticator code</label>
                    <input
                      id="si-mfa"
                      inputMode="numeric"
                      autoComplete="one-time-code"
                      {...stylex.props(styles.input)}
                      value={code}
                      onChange={(e) => setCode(e.target.value)}
                      placeholder="123456"
                      autoFocus
                    />
                  </div>
                  <button type="submit" disabled={busy !== null || code.trim().length < 6} {...stylex.props(styles.submit)}>
                    {busy === "challenge" ? "Verifying…" : "Verify & sign in"}
                  </button>
                </form>
              </>
            )}

            {step === "newPassword" && (
              <>
                <div {...stylex.props(styles.sub)}>Set your permanent password to activate your invited account.</div>
                <form onSubmit={onCognitoChallenge(newPassword)}>
                  <div {...stylex.props(styles.field)}>
                    <label htmlFor="si-newpw" {...stylex.props(styles.label)}>New password</label>
                    <input
                      id="si-newpw"
                      type="password"
                      autoComplete="new-password"
                      {...stylex.props(styles.input)}
                      value={newPassword}
                      onChange={(e) => setNewPassword(e.target.value)}
                      autoFocus
                    />
                    <div {...stylex.props(styles.hint)}>
                      At least 12 characters with upper &amp; lower case, a number, and a symbol.
                    </div>
                  </div>
                  <button type="submit" disabled={busy !== null || newPassword.length < 12} {...stylex.props(styles.submit)}>
                    {busy === "challenge" ? "Saving…" : "Set password & sign in"}
                  </button>
                </form>
              </>
            )}

            {error && (
              <div {...stylex.props(styles.err)} role="alert">
                {error}
              </div>
            )}

            <div {...stylex.props(styles.switch)}>
              New household?{" "}
              <button
                type="button"
                {...stylex.props(styles.link)}
                onClick={() => {
                  setMode("signup");
                  setError(null);
                }}
                data-testid="to-signup"
              >
                Create a workspace
              </button>
            </div>

            <div {...stylex.props(styles.demoBox)} data-testid="demo-mode-box">
              <div {...stylex.props(styles.demoHead)}>
                <span {...stylex.props(styles.demoTitle)}>Demo mode</span>
                <Pill>Sample data</Pill>
              </div>
              <div {...stylex.props(styles.demoDesc)}>
                Explore the pre-seeded sample estate across role tiers (isolated from real workspaces).
              </div>
              <div {...stylex.props(styles.demoGrid)}>
                {PERSONAS.map((p) => (
                  <button
                    key={p.email}
                    type="button"
                    disabled={busy !== null}
                    onClick={() => onPickDemo(p)}
                    {...stylex.props(styles.persona, busy === p.email && styles.busy)}
                  >
                    <span {...stylex.props(styles.name)}>{p.name}</span>
                    <span {...stylex.props(styles.role)}>{busy === p.email ? "…" : p.role}</span>
                  </button>
                ))}
              </div>
            </div>
          </>
        ) : (
          <>
            <div {...stylex.props(styles.sub)}>
              Create a clean, isolated household workspace and launch guided onboarding (link Google/Apple logins, add properties, and invite your team).
            </div>
            <form onSubmit={onSignup} data-testid="signup-form">
              <div {...stylex.props(styles.field)}>
                <label htmlFor="ws" {...stylex.props(styles.label)}>Workspace name</label>
                <input
                  id="ws"
                  {...stylex.props(styles.input)}
                  value={workspace}
                  onChange={(e) => setWorkspace(e.target.value)}
                  placeholder="The Carter Household"
                  autoComplete="off"
                />
                {slug && (
                  <div {...stylex.props(styles.domain)}>
                    Your address: <span {...stylex.props(styles.slugStrong)}>{slug}</span>.kanzen.family
                  </div>
                )}
              </div>
              <div {...stylex.props(styles.field)}>
                <label htmlFor="an" {...stylex.props(styles.label)}>Your name</label>
                <input
                  id="an"
                  {...stylex.props(styles.input)}
                  value={adminName}
                  onChange={(e) => setAdminName(e.target.value)}
                  placeholder="Toby Carter"
                  autoComplete="name"
                />
              </div>
              <div {...stylex.props(styles.field)}>
                <label htmlFor="ae" {...stylex.props(styles.label)}>Your email</label>
                <input
                  id="ae"
                  type="email"
                  {...stylex.props(styles.input)}
                  value={adminEmail}
                  onChange={(e) => setAdminEmail(e.target.value)}
                  placeholder="toby@carter.family"
                  autoComplete="email"
                />
              </div>
              <button
                type="submit"
                disabled={!canSubmitSignup || busy !== null}
                {...stylex.props(styles.submit)}
                data-testid="signup-submit"
              >
                {busy === "signup" ? "Creating…" : "Create workspace & start onboarding"}
              </button>
            </form>
            {error && (
              <div {...stylex.props(styles.err)} role="alert">
                {error}
              </div>
            )}
            <div {...stylex.props(styles.switch)}>
              Already have a workspace?{" "}
              <button
                type="button"
                {...stylex.props(styles.link)}
                onClick={() => {
                  setMode("signin");
                  setError(null);
                }}
                data-testid="to-signin"
              >
                Sign in
              </button>
            </div>
          </>
        )}
      </div>

      {fedModal && (
        <FederatedPromptModal
          config={fedModal}
          onClose={() => setFedModal(null)}
          onTokenMinted={async (idToken) => {
            await handleLocalFederatedSignIn(idToken);
          }}
        />
      )}
    </div>
  );
}
