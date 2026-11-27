import {
  AuthenticationDetails,
  CognitoUser,
  CognitoUserPool,
  type CognitoUserSession,
  type IAuthenticationCallback,
} from "amazon-cognito-identity-js";
import { API_URL } from "./http";

// F01 / #11 — AWS Cognito SRP + Hosted OAuth2 PKCE (Google Account Chooser, Sign in with Apple, OIDC/SAML SSO),
// multi-login account-linking state preservation, silent refresh, and global revocation.
// When `VITE_COGNITO_HOSTED_DOMAIN` is configured (staging/prod), redirects straight to AWS Cognito Hosted UI
// (`prompt=select_account` for Google Account Chooser). In local dev without an AWS Cognito domain yet, routes
// the exact same OAuth2 PKCE redirect + `/auth/callback` exchange through `/api/dev/oauth2/*`.
const POOL_ID = import.meta.env.VITE_COGNITO_USER_POOL_ID as string | undefined;
const CLIENT_ID = import.meta.env.VITE_COGNITO_CLIENT_ID as string | undefined;
const HOSTED_DOMAIN = import.meta.env.VITE_COGNITO_HOSTED_DOMAIN as string | undefined;
const EXTRA_IDPS_RAW = import.meta.env.VITE_COGNITO_EXTRA_IDPS as string | undefined;

const PKCE_VERIFIER_KEY = "kanzen.pkce.verifier";
const OAUTH_STATE_KEY = "kanzen.oauth.state";
const OAUTH_REFRESH_KEY = "kanzen.oauth.refreshToken";

export const cognitoEnabled = !!(POOL_ID && CLIENT_ID);
export const cognitoHostedEnabled = !!(HOSTED_DOMAIN && CLIENT_ID);

function resolveOAuthEndpoint(): { baseUrl: string; clientId: string } | null {
  if (HOSTED_DOMAIN && CLIENT_ID) {
    const base = HOSTED_DOMAIN.startsWith("http") ? HOSTED_DOMAIN : `https://${HOSTED_DOMAIN}`;
    return { baseUrl: base.replace(/\/$/, ""), clientId: CLIENT_ID };
  }
  // In local / non-Cognito dev builds, use the backend's real OAuth2 PKCE redirect Account Chooser
  if (!cognitoEnabled) {
    return { baseUrl: `${API_URL.replace(/\/$/, "")}/api/dev`, clientId: "kanzen-local-web" };
  }
  return null;
}

export type FederatedProviderOption = {
  id: string;
  cognitoName: string;
  label: string;
  kind: "oauth" | "oidc" | "saml";
};

export const DEFAULT_FEDERATED_PROVIDERS: FederatedProviderOption[] = [
  { id: "google", cognitoName: "Google", label: "Google", kind: "oauth" },
  { id: "apple", cognitoName: "SignInWithApple", label: "Apple", kind: "oauth" },
  { id: "oidc:microsoft", cognitoName: "Microsoft", label: "Microsoft Entra ID", kind: "oidc" },
  { id: "oidc:okta", cognitoName: "Okta", label: "Okta SSO", kind: "oidc" },
];

export function getConfiguredProviders(): FederatedProviderOption[] {
  const extra: FederatedProviderOption[] = (EXTRA_IDPS_RAW ?? "")
    .split(",")
    .map((s) => s.trim())
    .filter(Boolean)
    .map((entry) => {
      const parts = entry.split(":");
      if (parts.length >= 3) {
        const cognitoName = parts[0].trim();
        const kind = (parts[1].trim().toLowerCase() === "saml" ? "saml" : "oidc") as "oidc" | "saml";
        const label = parts.slice(2).join(":").trim() || cognitoName;
        return { id: `${kind}:${cognitoName.toLowerCase()}`, cognitoName, label, kind };
      }
      if (parts.length === 2) {
        const cognitoName = parts[0].trim();
        const label = parts[1].trim() || cognitoName;
        return { id: `oidc:${cognitoName.toLowerCase()}`, cognitoName, label, kind: "oidc" as const };
      }
      return { id: `oidc:${entry.toLowerCase()}`, cognitoName: entry, label: entry, kind: "oidc" as const };
    });

  const merged = [...DEFAULT_FEDERATED_PROVIDERS];
  for (const item of extra) {
    if (!merged.some((m) => m.cognitoName.toLowerCase() === item.cognitoName.toLowerCase())) {
      merged.push(item);
    }
  }
  return merged;
}

const pool = () => new CognitoUserPool({ UserPoolId: POOL_ID as string, ClientId: CLIENT_ID as string });

/** A step in the sign-in flow — resolved as a discriminated union so the UI renders the right prompt. */
export type SignInStep =
  | { kind: "success"; idToken: string }
  | { kind: "mfa"; submit: (code: string) => Promise<SignInStep> }
  | { kind: "newPassword"; submit: (newPassword: string) => Promise<SignInStep> }
  | { kind: "error"; message: string };

export type OAuthFlowContext = {
  state: string;
  mode: "signin" | "link" | "invite";
  provider?: string;
  returnTo?: string;
  inviteToken?: string;
  displayLabel?: string;
};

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

/**
 * Build a PKCE S256 OAuth2 authorization URL for Google (`prompt=select_account`), Sign in with Apple,
 * or any Cognito OIDC/SAML IdP — redirecting the browser immediately to the provider's Account Chooser.
 */
export async function buildHostedAuthorizeUrl(
  provider?: string,
  opts?: {
    mode?: "signin" | "link" | "invite";
    returnTo?: string;
    inviteToken?: string;
    displayLabel?: string;
  },
): Promise<string | null> {
  const cfg = resolveOAuthEndpoint();
  if (!cfg || typeof window === "undefined") return null;
  const verifierBytes = crypto.getRandomValues(new Uint8Array(32));
  const verifier = base64Url(verifierBytes);
  const state = base64Url(crypto.getRandomValues(new Uint8Array(18)));
  const ctx: OAuthFlowContext = {
    state,
    mode: opts?.mode ?? "signin",
    provider,
    returnTo: opts?.returnTo,
    inviteToken: opts?.inviteToken,
    displayLabel: opts?.displayLabel,
  };
  sessionStorage.setItem(PKCE_VERIFIER_KEY, verifier);
  sessionStorage.setItem(OAUTH_STATE_KEY, JSON.stringify(ctx));

  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(verifier));
  const challenge = base64Url(new Uint8Array(digest));
  const redirectUri = `${window.location.origin}/auth/callback`;
  const params = new URLSearchParams({
    response_type: "code",
    client_id: cfg.clientId,
    redirect_uri: redirectUri,
    scope: "openid email profile",
    code_challenge_method: "S256",
    code_challenge: challenge,
    state,
    prompt: "select_account",
  });
  if (provider && provider !== "COGNITO") params.set("identity_provider", provider);
  return `${cfg.baseUrl}/oauth2/authorize?${params.toString()}`;
}

/** Validate and consume the stashed CSRF state + flow context (`signin` | `link` | `invite`). */
export function consumeOAuthState(returnedState: string | null): OAuthFlowContext | null {
  if (typeof window === "undefined") return null;
  const raw = sessionStorage.getItem(OAUTH_STATE_KEY);
  sessionStorage.removeItem(OAUTH_STATE_KEY);
  if (!raw) {
    return returnedState ? null : { state: "", mode: "signin" };
  }
  try {
    const parsed = JSON.parse(raw) as OAuthFlowContext;
    if (!returnedState || parsed.state !== returnedState) return null;
    return parsed;
  } catch {
    return null;
  }
}

/** Exchange an OAuth2 authorization code returned at `/auth/callback` using the stashed PKCE S256 verifier. */
export async function exchangeHostedAuthCode(
  code: string,
  opts?: { storeRefreshToken?: boolean },
): Promise<string | null> {
  const cfg = resolveOAuthEndpoint();
  if (!cfg || typeof window === "undefined") return null;
  const verifier = sessionStorage.getItem(PKCE_VERIFIER_KEY);
  sessionStorage.removeItem(PKCE_VERIFIER_KEY);
  if (!verifier) return null;
  const redirectUri = `${window.location.origin}/auth/callback`;
  const body = new URLSearchParams({
    grant_type: "authorization_code",
    client_id: cfg.clientId,
    code,
    redirect_uri: redirectUri,
    code_verifier: verifier,
  });
  const res = await fetch(`${cfg.baseUrl}/oauth2/token`, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: body.toString(),
  });
  if (!res.ok) return null;
  const tok = (await res.json()) as { id_token?: string; refresh_token?: string };
  if (tok.refresh_token && opts?.storeRefreshToken !== false) {
    localStorage.setItem(OAUTH_REFRESH_KEY, tok.refresh_token);
  }
  return tok.id_token ?? null;
}

/** Silently refresh the active Cognito session (SRP SDK session or OAuth refresh token). Returns null on expiry/revocation. */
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
  const cfg = resolveOAuthEndpoint();
  if (cfg && oauthRefresh) {
    const body = new URLSearchParams({
      grant_type: "refresh_token",
      client_id: cfg.clientId,
      refresh_token: oauthRefresh,
    });
    try {
      const res = await fetch(`${cfg.baseUrl}/oauth2/token`, {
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
