import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Card } from "../../components/Card";
import { Pill } from "../../components/Pill";
import { Loading, ErrorState } from "../../components/states";
import { Mail } from "../../components/icons";
import { useAuth } from "../../state/AuthContext";
import { buildHostedAuthorizeUrl } from "../../services/cognito";
import {
  getMyIdentities,
  unlinkMyIdentity,
  type IdentityView,
} from "../../services/identities";
import { ApiError } from "../../services/http";
import { AppleMark, GoogleMark, SsoKeyMark } from "../../auth/ProviderIcons";

const styles = stylex.create({
  pad: { padding: "24px 26px" },
  glassWrap: {
    border: "1px solid rgba(255, 255, 255, 0.12)",
    borderRadius: "20px",
    backgroundColor: "rgba(255, 255, 255, 0.045)",
    padding: "24px 26px",
  },
  eyebrow: {
    fontSize: "11px",
    letterSpacing: "0.1em",
    textTransform: "uppercase",
    color: colors.ink3,
    fontWeight: 600,
    marginBottom: "6px",
  },
  eyebrowGlass: {
    color: "#9EA7BA",
  },
  title: {
    fontSize: "17px",
    fontWeight: 600,
    color: colors.ink,
    marginBottom: "6px",
  },
  desc: {
    fontSize: "13.5px",
    color: colors.ink3,
    lineHeight: 1.5,
    marginBottom: "18px",
  },
  descGlass: {
    fontSize: "14.5px",
    color: "#BAC2D2",
    lineHeight: 1.55,
    marginBottom: "20px",
  },
  list: {
    display: "flex",
    flexDirection: "column",
    gap: "10px",
    marginBottom: "18px",
  },
  row: {
    display: "flex",
    alignItems: "center",
    gap: "14px",
    padding: "13px 16px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
  },
  rowGlass: {
    borderRadius: "15px",
    border: "1px solid rgba(255, 255, 255, 0.13)",
    backgroundColor: "rgba(255, 255, 255, 0.06)",
    padding: "15px 18px",
  },
  iconWrap: {
    width: "36px",
    height: "36px",
    borderRadius: "10px",
    backgroundColor: colors.bgElev,
    border: `1px solid ${colors.line}`,
    display: "grid",
    placeItems: "center",
    color: colors.ink,
    flexShrink: 0,
  },
  iconWrapGlass: {
    backgroundColor: "rgba(255, 255, 255, 0.1)",
    border: "1px solid rgba(255, 255, 255, 0.14)",
    color: "#F5F5F7",
  },
  rowMain: {
    flex: 1,
    minWidth: 0,
  },
  rowHead: {
    display: "flex",
    alignItems: "center",
    gap: "8px",
    flexWrap: "wrap",
  },
  providerTitle: {
    fontSize: "14.5px",
    fontWeight: 600,
    color: colors.ink,
  },
  providerTitleGlass: {
    color: "#F5F5F7",
  },
  glassCurrentBadge: {
    fontSize: "11px",
    fontWeight: 600,
    padding: "3px 9px",
    borderRadius: "999px",
    backgroundColor: "rgba(255, 255, 255, 0.14)",
    color: "#F5F5F7",
  },
  rowSub: {
    fontSize: "12.5px",
    color: colors.ink3,
    marginTop: "3px",
    overflow: "hidden",
    textOverflow: "ellipsis",
  },
  rowSubGlass: {
    color: "#A7B0C2",
  },
  removeBtn: {
    padding: "7px 13px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.danger,
    fontSize: "12.5px",
    fontWeight: 500,
    cursor: "pointer",
    flexShrink: 0,
    ":disabled": {
      opacity: 0.45,
      color: colors.ink3,
      cursor: "not-allowed",
    },
  },
  removeBtnGlass: {
    borderRadius: "10px",
    border: "1px solid rgba(255, 255, 255, 0.14)",
    backgroundColor: "rgba(255, 255, 255, 0.06)",
    color: "#FCA5A5",
    ":disabled": {
      opacity: 0.42,
      color: "#8E96A8",
      cursor: "not-allowed",
    },
  },
  actionsRow: {
    display: "grid",
    gridTemplateColumns: "repeat(3, minmax(0, 1fr))",
    gap: "10px",
    "@media (max-width: 680px)": {
      gridTemplateColumns: "1fr",
    },
  },
  linkBtn: {
    display: "inline-flex",
    alignItems: "center",
    justifyContent: "center",
    gap: "9px",
    height: "48px",
    padding: "0 16px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "13.5px",
    fontWeight: 600,
    cursor: "pointer",
    ":hover": {
      borderColor: colors.lineStrong,
      backgroundColor: colors.bgElev,
    },
    ":disabled": {
      opacity: 0.55,
      cursor: "wait",
    },
  },
  linkBtnGlass: {
    height: "52px",
    borderRadius: "14px",
    border: "1px solid rgba(255, 255, 255, 0.16)",
    backgroundColor: "rgba(255, 255, 255, 0.08)",
    color: "#F5F5F7",
    fontSize: "14px",
    ":hover": {
      borderColor: "rgba(255, 255, 255, 0.34)",
      backgroundColor: "rgba(255, 255, 255, 0.14)",
    },
  },
  bannerOk: {
    marginBottom: "14px",
    padding: "10px 14px",
    borderRadius: radius.sm,
    backgroundColor: colors.accentSoft,
    color: colors.accent,
    fontSize: "13px",
    fontWeight: 500,
  },
  bannerOkGlass: {
    backgroundColor: "rgba(52, 211, 153, 0.16)",
    border: "1px solid rgba(52, 211, 153, 0.35)",
    color: "#A7F3D0",
    borderRadius: "12px",
  },
  bannerErr: {
    marginTop: "12px",
    padding: "10px 14px",
    borderRadius: radius.sm,
    backgroundColor: colors.dangerSoft,
    color: colors.danger,
    fontSize: "13px",
  },
});

function providerIcon(provider: string) {
  const p = provider.toLowerCase();
  if (p === "google") return <GoogleMark size={17} />;
  if (p === "apple" || p === "signinwithapple") return <AppleMark size={17} />;
  if (p === "cognito_native" || p === "cognito") return <Mail size={16} />;
  return <SsoKeyMark size={16} />;
}

function fmtShortDate(iso: string | null): string {
  if (!iso) return "Never";
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return "Recently";
  return d.toLocaleDateString("en-GB", { day: "numeric", month: "short", year: "numeric" });
}

export function SignInMethodsCard({
  compact = false,
  variant = "card",
}: {
  compact?: boolean;
  variant?: "card" | "glass";
}) {
  const { token, impersonating } = useAuth();
  const qc = useQueryClient();
  const isGlass = variant === "glass";
  const [redirecting, setRedirecting] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(() => {
    if (typeof window !== "undefined" && new URLSearchParams(window.location.search).get("linked") === "1") {
      return "Sign-in method connected.";
    }
    return null;
  });
  const [errMsg, setErrMsg] = useState<string | null>(null);

  const idsQ = useQuery({
    queryKey: ["me-identities", token],
    queryFn: () => getMyIdentities(token),
    enabled: !!token,
  });

  const unlinkMut = useMutation({
    mutationFn: (id: string) => unlinkMyIdentity(token, id),
    onSuccess: () => {
      setErrMsg(null);
      setNotice("Sign-in method removed.");
      void qc.invalidateQueries({ queryKey: ["me-identities"] });
    },
    onError: (err) => {
      setErrMsg(err instanceof ApiError ? err.detail : "Could not remove sign-in method.");
    },
  });

  const startLinkProvider = async (cognitoProvider: "Google" | "SignInWithApple" | "SSO") => {
    setErrMsg(null);
    setNotice(null);
    setRedirecting(cognitoProvider);
    const returnTo = typeof window !== "undefined" ? window.location.pathname : "/account";
    const url = await buildHostedAuthorizeUrl(cognitoProvider, { mode: "link", returnTo });
    if (url) {
      window.location.assign(url);
      return;
    }
    setRedirecting(null);
    setErrMsg(
      cognitoProvider === "Google"
        ? "Google OAuth client is not set yet: add GOOGLE_OAUTH_CLIENT_ID and GOOGLE_OAUTH_CLIENT_SECRET to .env (with Authorized Redirect URI http://localhost:23020/auth/callback in Google Cloud Console), or set COGNITO_HOSTED_DOMAIN + COGNITO_CLIENT_ID."
        : "OAuth provider is not configured yet: set COGNITO_HOSTED_DOMAIN + COGNITO_CLIENT_ID (or APPLE_SERVICES_ID) in .env.",
    );
  };

  const identities: IdentityView[] = idsQ.data?.identities ?? [];
  const canUnlink = Boolean(idsQ.data?.canUnlink) && !impersonating;

  const content = (
    <div data-testid="signin-methods-card">
      <div {...stylex.props(styles.eyebrow, isGlass && styles.eyebrowGlass)}>Multi-login security</div>
      {!compact && !isGlass && <div {...stylex.props(styles.title)}>Connected sign-in methods</div>}
      <div {...stylex.props(styles.desc, isGlass && styles.descGlass)}>
        Connect Google, Apple, or enterprise SSO directly via OAuth — clicking opens the provider's account chooser so
        you can sign in to this workspace with one click from any device.
      </div>

      {notice && (
        <div {...stylex.props(styles.bannerOk, isGlass && styles.bannerOkGlass)} role="status" data-testid="identity-notice">
          {notice}
        </div>
      )}

      {idsQ.isPending ? (
        <Loading label="Loading sign-in methods…" />
      ) : idsQ.isError ? (
        <ErrorState error={idsQ.error} />
      ) : (
        <>
          <div {...stylex.props(styles.list)}>
            {identities.map((item) => (
              <div
                key={item.id}
                {...stylex.props(styles.row, isGlass && styles.rowGlass)}
                data-testid={`connected-identity-${item.provider}`}
              >
                <span {...stylex.props(styles.iconWrap, isGlass && styles.iconWrapGlass)}>
                  {providerIcon(item.provider)}
                </span>
                <div {...stylex.props(styles.rowMain)}>
                  <div {...stylex.props(styles.rowHead)}>
                    <span {...stylex.props(styles.providerTitle, isGlass && styles.providerTitleGlass)}>
                      {item.displayLabel ? `${item.providerLabel} · ${item.displayLabel}` : item.providerLabel}
                    </span>
                    {item.isCurrent &&
                      (isGlass ? (
                        <span {...stylex.props(styles.glassCurrentBadge)}>Current session</span>
                      ) : (
                        <Pill tone="accent">Current session</Pill>
                      ))}
                  </div>
                  <div {...stylex.props(styles.rowSub, isGlass && styles.rowSubGlass)}>
                    {item.emailAtLink ?? "Verified subject"} · Last used {fmtShortDate(item.lastUsedAt)}
                  </div>
                </div>
                <button
                  type="button"
                  {...stylex.props(styles.removeBtn, isGlass && styles.removeBtnGlass)}
                  disabled={!canUnlink || unlinkMut.isPending}
                  title={
                    canUnlink
                      ? `Remove ${item.providerLabel} sign-in`
                      : "Keep at least one sign-in method active on your account"
                  }
                  data-testid={`unlink-identity-${item.provider}`}
                  onClick={() => unlinkMut.mutate(item.id)}
                >
                  Remove
                </button>
              </div>
            ))}
          </div>

          {!impersonating && (
            <div {...stylex.props(styles.actionsRow)}>
              <button
                type="button"
                disabled={redirecting !== null}
                {...stylex.props(styles.linkBtn, isGlass && styles.linkBtnGlass)}
                data-testid="link-google"
                onClick={() => void startLinkProvider("Google")}
              >
                <GoogleMark size={16} />
                <span>{redirecting === "Google" ? "Opening Google…" : "Connect Google"}</span>
              </button>
              <button
                type="button"
                disabled={redirecting !== null}
                {...stylex.props(styles.linkBtn, isGlass && styles.linkBtnGlass)}
                data-testid="link-apple"
                onClick={() => void startLinkProvider("SignInWithApple")}
              >
                <AppleMark size={16} />
                <span>{redirecting === "SignInWithApple" ? "Opening Apple…" : "Connect Apple"}</span>
              </button>
              <button
                type="button"
                disabled={redirecting !== null}
                {...stylex.props(styles.linkBtn, isGlass && styles.linkBtnGlass)}
                data-testid="link-sso"
                onClick={() => void startLinkProvider("SSO")}
              >
                <SsoKeyMark size={16} />
                <span>{redirecting === "SSO" ? "Opening SSO…" : "Connect SSO"}</span>
              </button>
            </div>
          )}
        </>
      )}

      {errMsg && (
        <div {...stylex.props(styles.bannerErr)} role="alert">
          {errMsg}
        </div>
      )}
    </div>
  );

  if (isGlass || compact) {
    return <div {...stylex.props(styles.glassWrap)}>{content}</div>;
  }

  return <Card style={styles.pad}>{content}</Card>;
}
