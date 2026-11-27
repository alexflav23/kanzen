import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Card } from "../../components/Card";
import { Pill } from "../../components/Pill";
import { Loading, ErrorState } from "../../components/states";
import { Mail } from "../../components/icons";
import { useAuth } from "../../state/AuthContext";
import { buildHostedAuthorizeUrl, cognitoHostedEnabled } from "../../services/cognito";
import {
  getMyIdentities,
  linkMyIdentity,
  unlinkMyIdentity,
  type IdentityView,
} from "../../services/identities";
import { ApiError } from "../../services/http";
import { FederatedPromptModal, type FederatedModalConfig } from "../../auth/FederatedPromptModal";
import { AppleMark, GoogleMark, SsoKeyMark } from "../../auth/ProviderIcons";

const styles = stylex.create({
  pad: { padding: "22px 24px" },
  compactWrap: {
    border: `1px solid ${colors.line}`,
    borderRadius: radius.md,
    backgroundColor: colors.bgSunken,
    padding: "16px 18px",
    marginTop: "14px",
  },
  eyebrow: {
    fontSize: "11px",
    letterSpacing: "0.08em",
    textTransform: "uppercase",
    color: colors.ink3,
    fontWeight: 600,
    marginBottom: "4px",
  },
  title: {
    fontSize: "16px",
    fontWeight: 600,
    color: colors.ink,
    marginBottom: "4px",
  },
  desc: {
    fontSize: "13px",
    color: colors.ink3,
    lineHeight: 1.45,
    marginBottom: "14px",
  },
  list: {
    display: "flex",
    flexDirection: "column",
    gap: "8px",
    marginBottom: "14px",
  },
  row: {
    display: "flex",
    alignItems: "center",
    gap: "12px",
    padding: "11px 13px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
  },
  iconWrap: {
    width: "32px",
    height: "32px",
    borderRadius: "9px",
    backgroundColor: colors.bgElev,
    border: `1px solid ${colors.line}`,
    display: "grid",
    placeItems: "center",
    color: colors.ink,
    flexShrink: 0,
  },
  rowMain: {
    flex: 1,
    minWidth: 0,
  },
  rowHead: {
    display: "flex",
    alignItems: "center",
    gap: "7px",
    flexWrap: "wrap",
  },
  providerTitle: {
    fontSize: "13.5px",
    fontWeight: 600,
    color: colors.ink,
  },
  rowSub: {
    fontSize: "12px",
    color: colors.ink3,
    marginTop: "2px",
    overflow: "hidden",
    textOverflow: "ellipsis",
  },
  removeBtn: {
    padding: "6px 11px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.danger,
    fontSize: "12px",
    fontWeight: 500,
    cursor: "pointer",
    flexShrink: 0,
    ":disabled": {
      opacity: 0.45,
      color: colors.ink3,
      cursor: "not-allowed",
    },
  },
  actionsRow: {
    display: "flex",
    flexWrap: "wrap",
    gap: "8px",
  },
  linkBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "8px",
    padding: "8px 13px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "13px",
    fontWeight: 500,
    cursor: "pointer",
    ":hover": {
      borderColor: colors.lineStrong,
      backgroundColor: colors.bgElev,
    },
  },
  bannerOk: {
    marginBottom: "12px",
    padding: "8px 12px",
    borderRadius: radius.sm,
    backgroundColor: colors.accentSoft,
    color: colors.accent,
    fontSize: "12.5px",
    fontWeight: 500,
  },
  bannerErr: {
    marginTop: "10px",
    padding: "8px 12px",
    borderRadius: radius.sm,
    backgroundColor: colors.dangerSoft,
    color: colors.danger,
    fontSize: "12.5px",
  },
});

function providerIcon(provider: string) {
  const p = provider.toLowerCase();
  if (p === "google") return <GoogleMark size={16} />;
  if (p === "apple" || p === "signinwithapple") return <AppleMark size={16} />;
  if (p === "cognito_native" || p === "cognito") return <Mail size={15} />;
  return <SsoKeyMark size={15} />;
}

function fmtShortDate(iso: string | null): string {
  if (!iso) return "Never";
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return "Recently";
  return d.toLocaleDateString("en-GB", { day: "numeric", month: "short", year: "numeric" });
}

export function SignInMethodsCard({ compact = false }: { compact?: boolean }) {
  const { token, impersonating } = useAuth();
  const qc = useQueryClient();
  const [modalCfg, setModalCfg] = useState<FederatedModalConfig | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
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
    if (cognitoHostedEnabled && cognitoProvider !== "SSO") {
      const returnTo = typeof window !== "undefined" ? window.location.pathname : "/account";
      const url = await buildHostedAuthorizeUrl(cognitoProvider, { mode: "link", returnTo });
      if (url) {
        window.location.assign(url);
        return;
      }
    }
    setModalCfg({ initialProvider: cognitoProvider, mode: "link" });
  };

  const handleLocalLink = async (
    idToken: string,
    meta: { provider: string; email: string; displayLabel?: string },
  ) => {
    const linked = await linkMyIdentity(token, {
      idToken,
      displayLabel: meta.displayLabel ?? null,
    });
    setModalCfg(null);
    setNotice(`Connected ${linked.providerLabel} (${linked.emailAtLink ?? meta.email}).`);
    await qc.invalidateQueries({ queryKey: ["me-identities"] });
    await qc.invalidateQueries({ queryKey: ["workspace-users"] });
  };

  const identities: IdentityView[] = idsQ.data?.identities ?? [];
  const canUnlink = Boolean(idsQ.data?.canUnlink) && !impersonating;

  const content = (
    <div data-testid="signin-methods-card">
      <div {...stylex.props(styles.eyebrow)}>Multi-login security</div>
      {!compact && <div {...stylex.props(styles.title)}>Connected sign-in methods</div>}
      <div {...stylex.props(styles.desc)}>
        Attach Google, Apple, or enterprise SSO logins to your Kanzen profile — even if they use a personal Gmail or
        Apple Hide My Email address — so you can sign in to your workspace with one click.
      </div>

      {notice && (
        <div {...stylex.props(styles.bannerOk)} role="status" data-testid="identity-notice">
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
                {...stylex.props(styles.row)}
                data-testid={`connected-identity-${item.provider}`}
              >
                <span {...stylex.props(styles.iconWrap)}>{providerIcon(item.provider)}</span>
                <div {...stylex.props(styles.rowMain)}>
                  <div {...stylex.props(styles.rowHead)}>
                    <span {...stylex.props(styles.providerTitle)}>
                      {item.displayLabel ? `${item.providerLabel} · ${item.displayLabel}` : item.providerLabel}
                    </span>
                    {item.isCurrent && <Pill tone="accent">Current session</Pill>}
                  </div>
                  <div {...stylex.props(styles.rowSub)}>
                    {item.emailAtLink ?? "Verified subject"} · Last used {fmtShortDate(item.lastUsedAt)}
                  </div>
                </div>
                <button
                  type="button"
                  {...stylex.props(styles.removeBtn)}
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
                {...stylex.props(styles.linkBtn)}
                data-testid="link-google"
                onClick={() => void startLinkProvider("Google")}
              >
                <GoogleMark size={15} />
                <span>+ Connect Google</span>
              </button>
              <button
                type="button"
                {...stylex.props(styles.linkBtn)}
                data-testid="link-apple"
                onClick={() => void startLinkProvider("SignInWithApple")}
              >
                <AppleMark size={15} />
                <span>+ Connect Apple</span>
              </button>
              <button
                type="button"
                {...stylex.props(styles.linkBtn)}
                data-testid="link-sso"
                onClick={() => void startLinkProvider("SSO")}
              >
                <SsoKeyMark size={15} />
                <span>+ Connect SSO provider</span>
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

      {modalCfg && (
        <FederatedPromptModal
          config={modalCfg}
          onClose={() => setModalCfg(null)}
          onTokenMinted={handleLocalLink}
        />
      )}
    </div>
  );

  if (compact) {
    return <div {...stylex.props(styles.compactWrap)}>{content}</div>;
  }

  return <Card style={styles.pad}>{content}</Card>;
}
