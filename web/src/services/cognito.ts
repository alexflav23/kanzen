import {
  AuthenticationDetails,
  CognitoUser,
  CognitoUserPool,
  type CognitoUserSession,
  type IAuthenticationCallback,
} from "amazon-cognito-identity-js";
import { API_URL } from "./http";

// F01 / #11 — Real AWS Cognito SRP + Hosted UI PKCE (`https://<domain>/oauth2/authorize`) AND direct Google OAuth 2.0
// (`https://accounts.google.com/o/oauth2/v2/auth?prompt=select_account`) — NEVER fake local chooser pages.
const POOL_ID = import.meta.env.VITE_COGNITO_USER_POOL_ID as string | undefined;
const CLIENT_ID = import.meta.env.VITE_COGNITO_CLIENT_ID as string | undefined;
const HOSTED_DOMAIN = import.meta.env.VITE_COGNITO_HOSTED_DOMAIN as string | undefined;
const GOOGLE_CLIENT_ID_ENV = import.meta.env.VITE_GOOGLE_CLIENT_ID as string | undefined;
const APPLE_CLIENT_ID_ENV = import.meta.env.VITE_APPLE_CLIENT_ID as string | undefined;
const EXTRA_IDPS_RAW = import.meta.env.VITE_COGNITO_EXTRA_IDPS as string | undefined;

const PKCE_VERIFIER_KEY = "kanzen.pkce.verifier";
const OAUTH_STATE_KEY = "kanzen.oauth.state";
const OAUTH_REFRESH_KEY = "kanzen.oauth.refreshToken";

export const cognitoEnabled = !!(POOL_ID && CLIENT_ID);
export const cognitoHostedEnabled = !!(HOSTED_DOMAIN && CLIENT_ID);

type RuntimeOAuthConfig = {
  cognitoHostedDomain: string | null;
  cognitoClientId: string | null;
  googleClientId: string | null;
  appleClientId: string | null;
};

async function fetchRuntimeOAuthConfig(): Promise<RuntimeOAuthConfig> {
  const fallback: RuntimeOAuthConfig = {
    cognitoHostedDomain: HOSTED_DOMAIN ?? null,
    cognitoClientId: CLIENT_ID ?? null,
    googleClientId: GOOGLE_CLIENT_ID_ENV ?? null,
    appleClientId: APPLE_CLIENT_ID_ENV ?? null,
  };
  if (fallback.cognitoHostedDomain && fallback.cognitoClientId) return fallback;
  try {
    const res = await fetch(`${API_URL.replace(/\/$/, "")}/api/auth/oauth/config`, {
      headers: { Accept: "application/json" },
    });
    if (!res.ok) return fallback;
    const json = (await res.json()) as Partial<RuntimeOAuthConfig>;
    return {
      cognitoHostedDomain: json.cognitoHostedDomain ?? fallback.cognitoHostedDomain,
      cognitoClientId: json.cognitoClientId ?? fallback.cognitoClientId,
      googleClientId: json.googleClientId ?? fallback.googleClientId,
      appleClientId: json.appleClientId ?? fallback.appleClientId,
    };
  } catch {
    return fallback;
  }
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

export type SignInStep =
  | { kind: "success"; idToken: string }
  | { kind: "mfa"; submit: (code: string) => Promise<SignInStep> }
  | { kind: "newPassword"; submit: (newPassword: string) => Promise<SignInStep> }
  | { kind: "error"; message: string };

export type OAuthFlowContext = {
  state: string;
  mode: "signin" | "link" | "invite";
  strategy: "cognito" | "google_direct" | "apple_direct";
  cognitoDomain?: string;
  cognitoClientId?: string;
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
 * Build a REAL OAuth 2.0 PKCE S256 authorization URL:
 *  - If AWS Cognito Hosted UI is configured -> `https://<cognito-domain>/oauth2/authorize?identity_provider=Google&prompt=select_account...`
 *  - Else if `GOOGLE_OAUTH_CLIENT_ID` is configured -> `https://accounts.google.com/o/oauth2/v2/auth?...&prompt=select_account` (actual Google!)
 *  - Else if `APPLE_SERVICES_ID` is configured -> `https://appleid.apple.com/auth/authorize?...` (actual Apple!)
 *  - Else returns `null` (never a fake mock screen).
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
  if (typeof window === "undefined") return null;
  const runtimeCfg = await fetchRuntimeOAuthConfig();

  const verifierBytes = crypto.getRandomValues(new Uint8Array(32));
  const verifier = base64Url(verifierBytes);
  const state = base64Url(crypto.getRandomValues(new Uint8Array(18)));
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(verifier));
  const challenge = base64Url(new Uint8Array(digest));
  const redirectUri = `${window.location.origin}/auth/callback`;

  // 1. Direct Google OAuth 2.0 -> actual https://accounts.google.com/o/oauth2/v2/auth (zero intermediate redirect hop)
  if ((!provider || provider === "Google") && runtimeCfg.googleClientId) {
    const ctx: OAuthFlowContext = {
      state,
      mode: opts?.mode ?? "signin",
      strategy: "google_direct",
      provider: "Google",
      returnTo: opts?.returnTo,
      inviteToken: opts?.inviteToken,
      displayLabel: opts?.displayLabel,
    };
    sessionStorage.setItem(PKCE_VERIFIER_KEY, verifier);
    sessionStorage.setItem(OAUTH_STATE_KEY, JSON.stringify(ctx));

    const params = new URLSearchParams({
      client_id: runtimeCfg.googleClientId,
      redirect_uri: redirectUri,
      response_type: "code",
      scope: "openid email profile",
      prompt: "select_account",
      access_type: "online",
      code_challenge_method: "S256",
      code_challenge: challenge,
      state,
    });
    return `https://accounts.google.com/o/oauth2/v2/auth?${params.toString()}`;
  }

  // 2. AWS Cognito Hosted UI (supports Google, SignInWithApple, and any OIDC/SAML IdP)
  if (runtimeCfg.cognitoHostedDomain && runtimeCfg.cognitoClientId) {
    const base = runtimeCfg.cognitoHostedDomain.startsWith("http")
      ? runtimeCfg.cognitoHostedDomain
      : `https://${runtimeCfg.cognitoHostedDomain}`;
    const ctx: OAuthFlowContext = {
      state,
      mode: opts?.mode ?? "signin",
      strategy: "cognito",
      cognitoDomain: base.replace(/\/$/, ""),
      cognitoClientId: runtimeCfg.cognitoClientId,
      provider,
      returnTo: opts?.returnTo,
      inviteToken: opts?.inviteToken,
      displayLabel: opts?.displayLabel,
    };
    sessionStorage.setItem(PKCE_VERIFIER_KEY, verifier);
    sessionStorage.setItem(OAUTH_STATE_KEY, JSON.stringify(ctx));

    const params = new URLSearchParams({
      response_type: "code",
      client_id: runtimeCfg.cognitoClientId,
      redirect_uri: redirectUri,
      scope: "openid email profile",
      code_challenge_method: "S256",
      code_challenge: challenge,
      state,
      prompt: "select_account",
    });
    if (provider && provider !== "COGNITO") params.set("identity_provider", provider);
    return `${base.replace(/\/$/, "")}/oauth2/authorize?${params.toString()}`;
  }

  // 3. Direct Sign in with Apple -> actual https://appleid.apple.com/auth/authorize
  if (provider === "SignInWithApple" && runtimeCfg.appleClientId) {
    const ctx: OAuthFlowContext = {
      state,
      mode: opts?.mode ?? "signin",
      strategy: "apple_direct",
      provider: "SignInWithApple",
      returnTo: opts?.returnTo,
      inviteToken: opts?.inviteToken,
      displayLabel: opts?.displayLabel,
    };
    sessionStorage.setItem(PKCE_VERIFIER_KEY, verifier);
    sessionStorage.setItem(OAUTH_STATE_KEY, JSON.stringify(ctx));

    const params = new URLSearchParams({
      client_id: runtimeCfg.appleClientId,
      redirect_uri: redirectUri,
      response_type: "code",
      scope: "name email",
      response_mode: "query",
      state,
    });
    return `https://appleid.apple.com/auth/authorize?${params.toString()}`;
  }

  return null;
}

/** Validate and consume the stashed CSRF state + flow context (`signin` | `link` | `invite`). */
export function consumeOAuthState(returnedState: string | null): OAuthFlowContext | null {
  if (typeof window === "undefined") return null;
  const raw = sessionStorage.getItem(OAUTH_STATE_KEY);
  sessionStorage.removeItem(OAUTH_STATE_KEY);
  if (!raw) {
    return returnedState ? null : { state: "", mode: "signin", strategy: "cognito" };
  }
  try {
    const parsed = JSON.parse(raw) as OAuthFlowContext;
    if (!returnedState || parsed.state !== returnedState) return null;
    return parsed;
  } catch {
    return null;
  }
}

/** Exchange an OAuth2 authorization code returned at `/auth/callback` (via Google direct broker or AWS Cognito). */
export async function exchangeHostedAuthCode(
  code: string,
  opts?: { storeRefreshToken?: boolean; flow?: OAuthFlowContext },
): Promise<string | null> {
  if (typeof window === "undefined") return null;
  const verifier = sessionStorage.getItem(PKCE_VERIFIER_KEY);
  sessionStorage.removeItem(PKCE_VERIFIER_KEY);
  const redirectUri = `${window.location.origin}/auth/callback`;

  if (opts?.flow?.strategy === "google_direct") {
    const res = await fetch(`${API_URL.replace(/\/$/, "")}/api/auth/oauth/exchange`, {
      method: "POST",
      headers: { "Content-Type": "application/json", Accept: "application/json" },
      body: JSON.stringify({
        provider: "google",
        code,
        codeVerifier: verifier ?? undefined,
        redirectUri,
      }),
    });
    if (!res.ok) return null;
    const data = (await res.json()) as { idToken?: string };
    return data.idToken ?? null;
  }

  const domain =
    opts?.flow?.cognitoDomain ??
    (HOSTED_DOMAIN ? (HOSTED_DOMAIN.startsWith("http") ? HOSTED_DOMAIN : `https://${HOSTED_DOMAIN}`) : null);
  const clientId = opts?.flow?.cognitoClientId ?? CLIENT_ID ?? null;
  if (!domain || !clientId || !verifier) return null;

  const body = new URLSearchParams({
    grant_type: "authorization_code",
    client_id: clientId,
    code,
    redirect_uri: redirectUri,
    code_verifier: verifier,
  });
  const res = await fetch(`${domain.replace(/\/$/, "")}/oauth2/token`, {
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
