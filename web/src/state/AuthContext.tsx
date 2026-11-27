import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from "react";
import { can as canFor, devToken, getMe, impersonate as impersonateSvc, type Me, type Persona } from "../services/auth";
import { cognitoEnabled, cognitoHostedEnabled, refreshCognitoSession } from "../services/cognito";
import { decodeToken } from "../auth/claims";
import { ApiError } from "../services/http";

type AuthState = {
  token: string | null;
  persona: Persona | null;
  me: Me | null;
  /** The effective principal's role, derived synchronously from the bearer token's claims
   * (`custom:role`) so coarse role gating recalibrates atomically with the token. */
  role: string | null;
  /** The current user id (`sub`), for identifying "your own" content (e.g. click-to-edit). */
  userId: string | null;
  /** Resource-level permission check for the *effective* principal (recalibrates the UI). */
  can: (resource: string, level?: "read" | "write" | "admin") => boolean;
  /** True while /api/me is loading (so consumers can avoid flicker). */
  meLoading: boolean;
  /** True when the current session is an admin acting-as another user. */
  impersonating: boolean;
  signIn: (p: Persona) => Promise<void>;
  signOut: () => void;
  /** Admin act-as: swap the bearer to an impersonation token for `email`; re-fetches /api/me. */
  impersonate: (email: string) => Promise<void>;
  /** Restore the real admin's session. */
  stopImpersonating: () => void;
  setToken: (t: string | null) => void;
  /** Re-fetch `/api/me` after updating profile attributes (photo/colour). */
  refreshMe: () => Promise<void>;
};

const TOKEN_KEY = "kanzen.token";
const PERSONA_KEY = "kanzen.persona";
const ADMIN_KEY = "kanzen.adminToken"; // the real admin's token, stashed during impersonation

const AuthCtx = createContext<AuthState | null>(null);

/** Holds the session: the bearer token + signed-in persona (localStorage), plus the *effective*
  * principal's permission set from /api/me. The whole UI recalibrates to whoever is authenticated
  * (or impersonated) via `can(...)`. */
export function AuthProvider({ children }: { children: ReactNode }) {
  const [token, setTokenState] = useState<string | null>(() => localStorage.getItem(TOKEN_KEY));
  const [persona, setPersona] = useState<Persona | null>(() => {
    const raw = localStorage.getItem(PERSONA_KEY);
    return raw ? (JSON.parse(raw) as Persona) : null;
  });
  const [me, setMe] = useState<Me | null>(null);
  const [meLoading, setMeLoading] = useState<boolean>(() => Boolean(localStorage.getItem(TOKEN_KEY)));

  const clearSession = useCallback(() => {
    localStorage.removeItem(TOKEN_KEY);
    localStorage.removeItem(PERSONA_KEY);
    localStorage.removeItem(ADMIN_KEY);
    setTokenState(null);
    setPersona(null);
    setMe(null);
    setMeLoading(false);
  }, []);

  // On any token change (sign-in, impersonation swap, reload) resolve the effective principal +
  // its permissions. Failure (no backend / bad token) leaves `me` null = default-deny.
  useEffect(() => {
    if (!token) {
      setMe(null);
      setMeLoading(false);
      return;
    }
    let live = true;
    setMeLoading(true);
    getMe(token)
      .then((m) => { if (live) setMe(m); })
      .catch(async (e) => {
        if (!live) return;
        setMe(null);
        // A stale/expired/revoked token → attempt silent Cognito refresh once if configured;
        // otherwise drop the session so the user lands cleanly on sign-in.
        if (e instanceof ApiError && e.unauthorized) {
          if (cognitoEnabled || cognitoHostedEnabled) {
            const refreshed = await refreshCognitoSession();
            if (!live) return;
            if (refreshed && refreshed !== token) {
              localStorage.setItem(TOKEN_KEY, refreshed);
              setTokenState(refreshed);
              return;
            }
          }
          clearSession();
        }
      })
      .finally(() => { if (live) setMeLoading(false); });
    return () => { live = false; };
  }, [token, clearSession]);

  const claims = useMemo(() => decodeToken(token), [token]);

  // Proactive token expiry & silent refresh lifecycle (#11): refresh 2 minutes before `exp`,
  // or sign out cleanly if already expired and unrefreshable.
  useEffect(() => {
    if (!token || !claims?.exp) return;
    let cancelled = false;
    const msUntilRefresh = claims.exp * 1000 - Date.now() - 120_000;
    const runRefreshOrExpire = async () => {
      if (cancelled) return;
      if (cognitoEnabled || cognitoHostedEnabled) {
        const refreshed = await refreshCognitoSession();
        if (cancelled) return;
        if (refreshed) {
          localStorage.setItem(TOKEN_KEY, refreshed);
          setTokenState(refreshed);
          return;
        }
      }
      if (claims.exp! * 1000 <= Date.now()) {
        clearSession();
      }
    };
    if (claims.exp * 1000 <= Date.now()) {
      void runRefreshOrExpire();
      return () => { cancelled = true; };
    }
    const timer = setTimeout(() => { void runRefreshOrExpire(); }, Math.max(1_000, msUntilRefresh));
    return () => {
      cancelled = true;
      clearTimeout(timer);
    };
  }, [token, claims?.exp, clearSession]);

  const setToken = useCallback((t: string | null) => {
    if (t) {
      localStorage.setItem(TOKEN_KEY, t);
      if (!localStorage.getItem(ADMIN_KEY)) {
        localStorage.removeItem(PERSONA_KEY);
        setPersona(null);
      }
    } else {
      localStorage.removeItem(TOKEN_KEY);
      localStorage.removeItem(PERSONA_KEY);
      setPersona(null);
    }
    setMe(null);
    setMeLoading(Boolean(t));
    setTokenState(t);
  }, []);

  const refreshMe = useCallback(async () => {
    if (!token) return;
    const m = await getMe(token);
    setMe(m);
  }, [token]);

  const signIn = useCallback(async (p: Persona) => {
    const t = await devToken(p.email, p.role);
    localStorage.setItem(TOKEN_KEY, t);
    localStorage.setItem(PERSONA_KEY, JSON.stringify(p));
    setTokenState(t);
    setPersona(p);
  }, []);

  const signOut = useCallback(() => {
    clearSession();
  }, [clearSession]);

  const impersonate = useCallback(async (email: string) => {
    const current = localStorage.getItem(TOKEN_KEY);
    const t = await impersonateSvc(current, email);
    if (current && !localStorage.getItem(ADMIN_KEY)) localStorage.setItem(ADMIN_KEY, current); // stash the real admin token once
    setToken(t);
  }, [setToken]);

  const stopImpersonating = useCallback(() => {
    const admin = localStorage.getItem(ADMIN_KEY);
    localStorage.removeItem(ADMIN_KEY);
    if (admin) setToken(admin);
  }, [setToken]);

  const can = useCallback(
    (resource: string, level: "read" | "write" | "admin" = "read") => (me ? canFor(me.permissions, resource, level) : false),
    [me],
  );

  // Federated Cognito ID tokens (Google / Apple / OIDC / SAML) omit `custom:role`, so `me?.role`
  // supplies the authoritative DB role; native/impersonation tokens carrying `custom:role` resolve synchronously.
  const role = claims?.role ?? me?.role ?? null;
  // userId comes from /api/me (authoritative resolution); the JWT's sub is the email in dev tokens.
  const userId = me?.userId ?? null;
  const impersonating = !!(claims?.impersonatedBy ?? me?.impersonatedBy);

  const value = useMemo<AuthState>(
    () => ({ token, persona, me, role, userId, can, meLoading, impersonating, signIn, signOut, impersonate, stopImpersonating, setToken, refreshMe }),
    [token, persona, me, role, userId, can, meLoading, impersonating, signIn, signOut, impersonate, stopImpersonating, setToken, refreshMe],
  );
  return <AuthCtx.Provider value={value}>{children}</AuthCtx.Provider>;
}

export function useAuth(): AuthState {
  const c = useContext(AuthCtx);
  if (!c) throw new Error("useAuth must be used within AuthProvider");
  return c;
}
