import * as stylex from "@stylexjs/stylex";
import { useEffect, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { Pill } from "../components/Pill";
import { KanzenCrestBadge } from "../components/KanzenCrestBadge";
import { ThemeQuickBar } from "../components/ThemePicker";
import { Mail } from "../components/icons";
import { useAuth } from "../state/AuthContext";
import { buildHostedAuthorizeUrl, cognitoEnabled } from "../services/cognito";
import {
  acceptWorkspaceInvite,
  previewWorkspaceInvite,
} from "../services/workspaceUsers";
import { ApiError } from "../services/http";
import { AppleMark, GoogleMark, SsoKeyMark } from "../auth/ProviderIcons";

const styles = stylex.create({
  screen: {
    minHeight: "100vh",
    display: "grid",
    placeItems: "center",
    backgroundColor: colors.bg,
    color: colors.ink,
    padding: "28px 16px",
    position: "relative",
  },
  themeCorner: { position: "fixed", top: "18px", right: "20px", zIndex: 10 },
  card: {
    width: "min(460px, 100%)",
    backgroundColor: colors.bgElev,
    border: `1px solid ${colors.line}`,
    borderRadius: radius.lg,
    padding: "36px 32px",
    boxShadow: colors.shadow2,
    boxSizing: "border-box",
  },
  brandRow: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    gap: "10px",
    marginBottom: "14px",
  },
  brand: {
    display: "inline-flex",
    alignItems: "center",
    gap: "10px",
    fontWeight: 600,
    fontSize: "17px",
  },
  title: {
    fontSize: "24px",
    fontWeight: 600,
    letterSpacing: "-0.02em",
    color: colors.ink,
    marginBottom: "6px",
  },
  body: {
    fontSize: "14px",
    color: colors.ink3,
    lineHeight: 1.5,
    marginBottom: "18px",
  },
  inviteMeta: {
    padding: "13px 15px",
    borderRadius: radius.md,
    backgroundColor: colors.bgSunken,
    border: `1px solid ${colors.line}`,
    marginBottom: "18px",
    fontSize: "13px",
    display: "flex",
    flexDirection: "column",
    gap: "7px",
  },
  metaLine: {
    display: "flex",
    justifyContent: "space-between",
    alignItems: "center",
    gap: "8px",
  },
  metaKey: { color: colors.ink3, fontSize: "12px" },
  metaVal: { color: colors.ink, fontWeight: 600 },
  field: { marginBottom: "16px" },
  label: {
    display: "block",
    fontSize: "12.5px",
    color: colors.ink3,
    marginBottom: "6px",
    fontWeight: 500,
  },
  input: {
    width: "100%",
    boxSizing: "border-box",
    height: "48px",
    padding: "0 14px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "15px",
    outline: "none",
    ":focus": { borderColor: colors.accent },
  },
  btnStack: {
    display: "flex",
    flexDirection: "column",
    gap: "9px",
  },
  providerBtn: {
    display: "flex",
    alignItems: "center",
    justifyContent: "center",
    gap: "10px",
    width: "100%",
    height: "48px",
    padding: "0 16px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "14px",
    fontWeight: 600,
    cursor: "pointer",
    ":hover": {
      borderColor: colors.lineStrong,
    },
    ":disabled": {
      opacity: 0.55,
      cursor: "not-allowed",
    },
  },
  primaryBtn: {
    display: "flex",
    alignItems: "center",
    justifyContent: "center",
    gap: "9px",
    width: "100%",
    height: "48px",
    padding: "0 16px",
    borderRadius: radius.md,
    border: 0,
    backgroundColor: colors.accent,
    color: colors.accentInk,
    fontSize: "14px",
    fontWeight: 600,
    cursor: "pointer",
    textDecoration: "none",
    ":disabled": {
      opacity: 0.55,
      cursor: "not-allowed",
    },
  },
  hint: {
    marginTop: "14px",
    fontSize: "12px",
    color: colors.ink3,
    lineHeight: 1.45,
    textAlign: "center",
  },
  err: {
    marginTop: "12px",
    padding: "9px 11px",
    borderRadius: radius.sm,
    backgroundColor: colors.dangerSoft,
    color: colors.danger,
    fontSize: "12.5px",
  },
});

/**
 * `/accept-invite?token=...` — Public workspace invitation landing & initial login binding flow.
 * Clicking Google, Apple, or SSO redirects straight to the OAuth2 Account Chooser (`prompt=select_account`),
 * exchanges the code on `/auth/callback`, activates the member, and lands on `/account?welcome=1`.
 */
export function AcceptInvite() {
  const { setToken } = useAuth();
  const rawToken =
    typeof window !== "undefined" ? new URLSearchParams(window.location.search).get("token") ?? "" : "";

  const previewQ = useQuery({
    queryKey: ["invite-preview", rawToken],
    queryFn: () => previewWorkspaceInvite(rawToken),
    enabled: rawToken.length > 0,
    retry: false,
  });

  const [displayName, setDisplayName] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (previewQ.data && !displayName) {
      setDisplayName(previewQ.data.displayName);
    }
  }, [previewQ.data, displayName]);

  const startFederatedAccept = async (provider: "Google" | "SignInWithApple" | "SSO") => {
    setError(null);
    setBusy(true);
    const url = await buildHostedAuthorizeUrl(provider, {
      mode: "invite",
      inviteToken: rawToken,
      returnTo: "/account",
    });
    if (url) {
      window.location.assign(url);
      return;
    }
    setBusy(false);
    setError(
      provider === "Google"
        ? "Google OAuth client is not set yet: add GOOGLE_OAUTH_CLIENT_ID and GOOGLE_OAUTH_CLIENT_SECRET to .env (with redirect URI http://localhost:23020/auth/callback), or set COGNITO_HOSTED_DOMAIN + COGNITO_CLIENT_ID."
        : "OAuth provider is not configured yet: set COGNITO_HOSTED_DOMAIN + COGNITO_CLIENT_ID (or APPLE_SERVICES_ID) in .env.",
    );
  };

  const completeAcceptWithWorkspaceEmail = async () => {
    setBusy(true);
    setError(null);
    try {
      const res = await acceptWorkspaceInvite({
        token: rawToken,
        displayName: displayName.trim() || undefined,
      });
      if (res.sessionToken) {
        window.history.replaceState({}, "", "/account?welcome=1");
        setToken(res.sessionToken);
      } else {
        window.location.assign("/");
      }
    } catch (err) {
      setError(err instanceof ApiError ? err.detail : "Could not accept this invitation.");
      setBusy(false);
    }
  };

  const inv = previewQ.data;

  return (
    <div {...stylex.props(styles.screen)}>
      <div {...stylex.props(styles.themeCorner)}>
        <ThemeQuickBar />
      </div>

      <div {...stylex.props(styles.card)} data-testid="accept-invite-card">
        <div {...stylex.props(styles.brandRow)}>
          <span {...stylex.props(styles.brand)}>
            <KanzenCrestBadge size={30} /> Kanzen
          </span>
          <Pill tone="accent">Workspace invitation</Pill>
        </div>

        {!rawToken ? (
          <>
            <div {...stylex.props(styles.title)}>Missing invitation token</div>
            <div {...stylex.props(styles.body)}>
              This link does not include an invitation token. Ask your workspace administrator for a fresh invite link.
            </div>
            <a href="/" {...stylex.props(styles.primaryBtn)}>
              Go to sign in
            </a>
          </>
        ) : previewQ.isPending ? (
          <>
            <div {...stylex.props(styles.title)}>Checking invitation…</div>
            <div {...stylex.props(styles.body)}>Verifying your workspace invitation details.</div>
          </>
        ) : previewQ.isError || !inv ? (
          <>
            <div {...stylex.props(styles.title)}>Invitation not found</div>
            <div {...stylex.props(styles.body)}>
              This invitation link is invalid or is no longer available.
            </div>
            <a href="/" {...stylex.props(styles.primaryBtn)}>
              Go to sign in
            </a>
          </>
        ) : inv.status !== "pending" ? (
          <>
            <div {...stylex.props(styles.title)}>
              {inv.status === "accepted" ? "Invitation already accepted" : `Invitation ${inv.status}`}
            </div>
            <div {...stylex.props(styles.body)}>
              {inv.status === "accepted"
                ? `Your account in ${inv.tenantName} is already active. Sign in with any of your connected login methods.`
                : `This invitation to ${inv.tenantName} is ${inv.status}. Ask a workspace administrator to send a new invite.`}
            </div>
            <a href="/" {...stylex.props(styles.primaryBtn)} data-testid="invite-goto-signin">
              Continue to sign in
            </a>
          </>
        ) : (
          <>
            <div {...stylex.props(styles.title)}>Join {inv.tenantName}</div>
            <div {...stylex.props(styles.body)}>
              Choose your sign-in provider to activate your workspace access. You can attach additional logins from your
              Account page anytime.
            </div>

            <div {...stylex.props(styles.inviteMeta)}>
              <div {...stylex.props(styles.metaLine)}>
                <span {...stylex.props(styles.metaKey)}>Workspace</span>
                <span {...stylex.props(styles.metaVal)}>{inv.tenantName}</span>
              </div>
              <div {...stylex.props(styles.metaLine)}>
                <span {...stylex.props(styles.metaKey)}>Invited email</span>
                <span {...stylex.props(styles.metaVal)}>{inv.email}</span>
              </div>
              <div {...stylex.props(styles.metaLine)}>
                <span {...stylex.props(styles.metaKey)}>Access role</span>
                <Pill tone="accent">{inv.role}</Pill>
              </div>
            </div>

            <div {...stylex.props(styles.field)}>
              <label htmlFor="inv-name" {...stylex.props(styles.label)}>
                Your display name
              </label>
              <input
                id="inv-name"
                {...stylex.props(styles.input)}
                value={displayName}
                onChange={(e) => setDisplayName(e.target.value)}
                placeholder="Your name"
              />
            </div>

            <div {...stylex.props(styles.btnStack)}>
              <button
                type="button"
                disabled={busy}
                {...stylex.props(styles.providerBtn)}
                data-testid="accept-with-google"
                onClick={() => void startFederatedAccept("Google")}
              >
                <GoogleMark size={16} />
                <span>Accept &amp; continue with Google</span>
              </button>

              <button
                type="button"
                disabled={busy}
                {...stylex.props(styles.providerBtn)}
                data-testid="accept-with-apple"
                onClick={() => void startFederatedAccept("SignInWithApple")}
              >
                <AppleMark size={16} />
                <span>Accept &amp; continue with Apple</span>
              </button>

              <button
                type="button"
                disabled={busy}
                {...stylex.props(styles.providerBtn)}
                data-testid="accept-with-sso"
                onClick={() => void startFederatedAccept("SSO")}
              >
                <SsoKeyMark size={16} />
                <span>Accept &amp; continue with SSO</span>
              </button>

              {!cognitoEnabled && (
                <button
                  type="button"
                  disabled={busy}
                  {...stylex.props(styles.primaryBtn)}
                  data-testid="accept-with-email"
                  onClick={() => void completeAcceptWithWorkspaceEmail()}
                >
                  <Mail size={15} />
                  <span>{busy ? "Joining workspace…" : `Accept with ${inv.email}`}</span>
                </button>
              )}
            </div>

            {error && (
              <div {...stylex.props(styles.err)} role="alert">
                {error}
              </div>
            )}

            <div {...stylex.props(styles.hint)}>
              Clicking Google or Apple opens the provider's account chooser directly — your personal Gmail or Apple Hide
              My Email will bind to <strong>{inv.email}</strong> automatically.
            </div>
          </>
        )}
      </div>
    </div>
  );
}
