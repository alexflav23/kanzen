import * as stylex from "@stylexjs/stylex";
import { useEffect, useRef, useState } from "react";
import { colors, radius } from "../styles/tokens.stylex";
import { consumeOAuthState, exchangeHostedAuthCode } from "../services/cognito";
import { getMe } from "../services/auth";
import { linkMyIdentity } from "../services/identities";
import { acceptWorkspaceInvite } from "../services/workspaceUsers";
import { ApiError } from "../services/http";
import { useAuth } from "../state/AuthContext";
import { KanzenCrestBadge } from "../components/KanzenCrestBadge";

const styles = stylex.create({
  screen: {
    minHeight: "100vh",
    display: "grid",
    placeItems: "center",
    backgroundColor: colors.bg,
    color: colors.ink,
    padding: "24px",
  },
  card: {
    width: "min(440px, 100%)",
    backgroundColor: colors.bgElev,
    border: `1px solid ${colors.line}`,
    borderRadius: radius.lg,
    padding: "36px 32px",
    boxShadow: colors.shadow2,
    textAlign: "center",
    boxSizing: "border-box",
  },
  brand: {
    display: "inline-flex",
    alignItems: "center",
    gap: "10px",
    fontWeight: 600,
    fontSize: "17px",
    marginBottom: "16px",
  },
  title: {
    fontSize: "20px",
    fontWeight: 600,
    color: colors.ink,
    marginBottom: "8px",
  },
  body: {
    fontSize: "13.5px",
    color: colors.ink3,
    lineHeight: 1.5,
    marginBottom: "20px",
  },
  err: {
    fontSize: "13px",
    color: colors.danger,
    backgroundColor: colors.dangerSoft,
    borderRadius: radius.sm,
    padding: "10px 12px",
    marginBottom: "18px",
    textAlign: "left",
  },
  btn: {
    display: "inline-flex",
    alignItems: "center",
    justifyContent: "center",
    padding: "10px 18px",
    borderRadius: radius.md,
    border: 0,
    backgroundColor: colors.accent,
    color: colors.accentInk,
    fontSize: "13.5px",
    fontWeight: 600,
    textDecoration: "none",
    cursor: "pointer",
  },
});

/**
 * `/auth/callback` — handles Cognito Hosted UI OAuth2 PKCE redirects for:
 *  1. Unauthenticated federated sign-in (`mode === "signin"`),
 *  2. Authenticated multi-login account linking (`mode === "link"`), and
 *  3. Workspace invitation acceptance (`mode === "invite"`).
 */
export function AuthCallback() {
  const { token: activeSessionToken, setToken } = useAuth();
  const ranRef = useRef(false);
  const [error, setError] = useState<string | null>(null);
  const [returnHref, setReturnHref] = useState("/");

  useEffect(() => {
    if (ranRef.current || typeof window === "undefined") return;
    ranRef.current = true;

    const run = async () => {
      const search = new URLSearchParams(window.location.search);
      const oauthErr = search.get("error_description") ?? search.get("error");
      const code = search.get("code");
      const returnedState = search.get("state");

      const ctx = consumeOAuthState(returnedState);
      if (ctx?.returnTo) setReturnHref(ctx.returnTo);

      if (oauthErr) {
        setError(`Authentication provider returned an error: ${oauthErr}`);
        return;
      }
      if (!ctx) {
        setError("Security state mismatch or expired login attempt — please start sign-in again.");
        return;
      }
      if (!code) {
        setError("Missing authorization code in callback URL.");
        return;
      }

      const isLink = ctx.mode === "link";
      const idToken = await exchangeHostedAuthCode(code, { storeRefreshToken: !isLink, flow: ctx });
      if (!idToken) {
        setError("Could not exchange authorization code with the OAuth provider — check your client secret and redirect URI.");
        return;
      }

      try {
        if (ctx.mode === "link") {
          if (!activeSessionToken) {
            setError("Your Kanzen session expired before linking completed. Sign in and try linking again.");
            return;
          }
          await linkMyIdentity(activeSessionToken, {
            idToken,
            displayLabel: ctx.displayLabel ?? null,
          });
          const dest = ctx.returnTo || "/account";
          window.location.replace(dest.includes("?") ? `${dest}&linked=1` : `${dest}?linked=1`);
          return;
        }

        if (ctx.mode === "invite" && ctx.inviteToken) {
          const accepted = await acceptWorkspaceInvite({
            token: ctx.inviteToken,
            idToken,
          });
          setToken(accepted.sessionToken ?? idToken);
          window.location.replace("/account?welcome=1");
          return;
        }

        // Standard sign-in: verify that this federated identity resolves to an active Kanzen workspace user
        await getMe(idToken);
        setToken(idToken);
        window.location.replace(ctx.returnTo || "/");
      } catch (err) {
        if (err instanceof ApiError && err.status === 403) {
          setError(
            "No Kanzen workspace account is linked to this sign-in yet. Ask your workspace admin for an invite, or sign in with your workspace email first and link this provider under Account.",
          );
        } else {
          setError(err instanceof ApiError ? err.detail : "Could not complete sign-in.");
        }
      }
    };

    void run();
  }, [activeSessionToken, setToken]);

  return (
    <div {...stylex.props(styles.screen)}>
      <div {...stylex.props(styles.card)} data-testid="auth-callback-card">
        <div {...stylex.props(styles.brand)}>
          <KanzenCrestBadge size={30} /> Kanzen
        </div>
        {!error ? (
          <>
            <div {...stylex.props(styles.title)}>Completing sign-in…</div>
            <div {...stylex.props(styles.body)}>Verifying your identity and opening your workspace.</div>
          </>
        ) : (
          <>
            <div {...stylex.props(styles.title)}>Sign-in could not be completed</div>
            <div {...stylex.props(styles.err)} role="alert">
              {error}
            </div>
            <a href={returnHref} {...stylex.props(styles.btn)} data-testid="auth-callback-retry">
              Return
            </a>
          </>
        )}
      </div>
    </div>
  );
}
