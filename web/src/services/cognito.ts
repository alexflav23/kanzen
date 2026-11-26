import {
  AuthenticationDetails,
  CognitoUser,
  CognitoUserPool,
  type CognitoUserSession,
  type IAuthenticationCallback,
} from "amazon-cognito-identity-js";

// F01 / #11 — real Cognito sign-in, Hosted OAuth2 PKCE (Google / Apple SSO), silent refresh, and global revocation.
// Configured from the pool Terraform provisions; the web build injects these. When unset (local dev), `cognitoEnabled`
// is false and the app falls back to workspace email / Demo Mode.
const POOL_ID = import.meta.env.VITE_COGNITO_USER_POOL_ID as string | undefined;
const CLIENT_ID = import.meta.env.VITE_COGNITO_CLIENT_ID as string | undefined;
const HOSTED_DOMAIN = import.meta.env.VITE_COGNITO_HOSTED_DOMAIN as string | undefined;

const PKCE_VERIFIER_KEY = "kanzen.pkce.verifier";
const OAUTH_REFRESH_KEY = "kanzen.oauth.refreshToken";

export const cognitoEnabled = !!(POOL_ID && CLIENT_ID);
export const cognitoHostedEnabled = !!(HOSTED_DOMAIN && CLIENT_ID);

const pool = () => new CognitoUserPool({ UserPoolId: POOL_ID as string, ClientId: CLIENT_ID as string });

/** A step in the sign-in flow — resolved as a discriminated union so the UI renders the right prompt. */
export type SignInStep =
  | { kind: "success"; idToken: string }
  | { kind: "mfa"; submit: (code: string) => Promise<SignInStep> } // TOTP / SMS challenge
  | { kind: "newPassword"; submit: (newPassword: string) => Promise<SignInStep> } // first-login password set
  | { kind: "error"; message: string };

function run(user: CognitoUser, action: (cbs: IAuthenticationCallback) => void): Promise<SignInStep> {
  return new Promise((resolve) => {
    const cbs: IAuthenticationCallback = {
      onSuccess: (session: CognitoUserSession) =>
        resolve({ kind: "success", idToken: session.getIdToken().getJwtToken() }),
      onFailure: (err: Error) => resolve({ kind: "error", message: err.message || "Sign-in failed." }),
      totpRequired: () =>
        resolve({ kind: "mfa", submit: (code) => run(user, (c) => user.sendMFACode(code, c, "SOFTWARE_TOKEN_MFA")) }),
      mfaRequired: () => resolve({ kind: "mfa", submit: (code) => run(user, (c) => user.sendMFACode(code, c)) }),
      newPasswordRequired: () =>
        resolve({
          kind: "newPassword",
          submit: (pw) => run(user, (c) => user.completeNewPasswordChallenge(pw, {}, c)),
        }),
    };
    action(cbs);
  });
}

/** Start sign-in with email + password (SRP). Returns the next step (success / MFA / new-password / error). */
export function signIn(email: string, password: string): Promise<SignInStep> {
  const user = new CognitoUser({ Username: email, Pool: pool() });
  const details = new AuthenticationDetails({ Username: email, Password: password });
  return run(user, (cbs) => user.authenticateUser(details, cbs));
}

function base64Url(bytes: Uint8Array): string {
  let bin = "";
  for (const b of bytes) bin += String.fromCharCode(b);
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

/** Build a PKCE S256 Hosted UI authorization URL for Cognito / Google Workspace / Sign in with Apple. */
export async function buildHostedAuthorizeUrl(provider?: "Google" | "SignInWithApple"): Promise<string | null> {
  if (!cognitoHostedEnabled || typeof window === "undefined") return null;
  const verifierBytes = crypto.getRandomValues(new Uint8Array(32));
  const verifier = base64Url(verifierBytes);
  sessionStorage.setItem(PKCE_VERIFIER_KEY, verifier);
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(verifier));
  const challenge = base64Url(new Uint8Array(digest));
  const redirectUri = `${window.location.origin}/auth/callback`;
  const base = HOSTED_DOMAIN!.startsWith("https://") ? HOSTED_DOMAIN! : `https://${HOSTED_DOMAIN!}`;
  const params = new URLSearchParams({
    response_type: "code",
    client_id: CLIENT_ID!,
    redirect_uri: redirectUri,
    scope: "openid email profile",
    code_challenge_method: "S256",
    code_challenge: challenge,
  });
  if (provider) params.set("identity_provider", provider);
  return `${base.replace(/\/$/, "")}/oauth2/authorize?${params.toString()}`;
}

/** Exchange an OAuth2 authorization code returned from the Cognito Hosted UI using the stashed PKCE verifier. */
export async function exchangeHostedAuthCode(code: string): Promise<string | null> {
  if (!cognitoHostedEnabled || typeof window === "undefined") return null;
  const verifier = sessionStorage.getItem(PKCE_VERIFIER_KEY);
  sessionStorage.removeItem(PKCE_VERIFIER_KEY);
  if (!verifier) return null;
  const base = HOSTED_DOMAIN!.startsWith("https://") ? HOSTED_DOMAIN! : `https://${HOSTED_DOMAIN!}`;
  const redirectUri = `${window.location.origin}/auth/callback`;
  const body = new URLSearchParams({
    grant_type: "authorization_code",
    client_id: CLIENT_ID!,
    code,
    redirect_uri: redirectUri,
    code_verifier: verifier,
  });
  const res = await fetch(`${base.replace(/\/$/, "")}/oauth2/token`, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: body.toString(),
  });
  if (!res.ok) return null;
  const tok = (await res.json()) as { id_token?: string; refresh_token?: string };
  if (tok.refresh_token) localStorage.setItem(OAUTH_REFRESH_KEY, tok.refresh_token);
  return tok.id_token ?? null;
}

/** Silently refresh the active Cognito session (SRP SDK session or Hosted OAuth refresh token). Returns null on expiry/revocation. */
export async function refreshCognitoSession(): Promise<string | null> {
  if (cognitoEnabled) {
    const user = pool().getCurrentUser();
    if (user) {
      const sdkToken = await new Promise<string | null>((resolve) => {
        user.getSession((err: Error | null, session: CognitoUserSession | null) => {
          if (err || !session) {
            resolve(null);
            return;
          }
          user.refreshSession(session.getRefreshToken(), (rErr: Error | null, refreshed: CognitoUserSession | null) => {
            if (rErr || !refreshed || !refreshed.isValid()) resolve(null);
            else resolve(refreshed.getIdToken().getJwtToken());
          });
        });
      });
      if (sdkToken) return sdkToken;
    }
  }
  const oauthRefresh = typeof localStorage !== "undefined" ? localStorage.getItem(OAUTH_REFRESH_KEY) : null;
  if (cognitoHostedEnabled && oauthRefresh) {
    const base = HOSTED_DOMAIN!.startsWith("https://") ? HOSTED_DOMAIN! : `https://${HOSTED_DOMAIN!}`;
    const body = new URLSearchParams({
      grant_type: "refresh_token",
      client_id: CLIENT_ID!,
      refresh_token: oauthRefresh,
    });
    try {
      const res = await fetch(`${base.replace(/\/$/, "")}/oauth2/token`, {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded" },
        body: body.toString(),
      });
      if (!res.ok) {
        localStorage.removeItem(OAUTH_REFRESH_KEY);
        return null;
      }
      const tok = (await res.json()) as { id_token?: string };
      return tok.id_token ?? null;
    } catch {
      return null;
    }
  }
  return null;
}

/** Revoke & clear the cached Cognito session (both local storage and Cognito refresh-token revocation when possible). */
export function cognitoSignOut(globalRevoke = true): void {
  if (typeof localStorage !== "undefined") {
    const oauthRefresh = localStorage.getItem(OAUTH_REFRESH_KEY);
    localStorage.removeItem(OAUTH_REFRESH_KEY);
    if (globalRevoke && cognitoHostedEnabled && oauthRefresh) {
      const base = HOSTED_DOMAIN!.startsWith("https://") ? HOSTED_DOMAIN! : `https://${HOSTED_DOMAIN!}`;
      const body = new URLSearchParams({ token: oauthRefresh, client_id: CLIENT_ID! });
      void fetch(`${base.replace(/\/$/, "")}/oauth2/revoke`, {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded" },
        body: body.toString(),
      }).catch(() => undefined);
    }
  }
  if (!cognitoEnabled) return;
  const user = pool().getCurrentUser();
  if (!user) return;
  if (globalRevoke) {
    user.getSession((err: Error | null, session: CognitoUserSession | null) => {
      if (!err && session?.isValid()) {
        user.globalSignOut({
          onSuccess: () => user.signOut(),
          onFailure: () => user.signOut(),
        });
      } else {
        user.signOut();
      }
    });
  } else {
    user.signOut();
  }
}
