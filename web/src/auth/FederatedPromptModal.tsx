import * as stylex from "@stylexjs/stylex";
import { useEffect, useState } from "react";
import { colors, radius } from "../styles/tokens.stylex";
import { Pill } from "../components/Pill";
import { devToken } from "../services/auth";
import { getConfiguredProviders } from "../services/cognito";
import { ApiError } from "../services/http";
import { AppleMark, GoogleMark, SsoKeyMark } from "./ProviderIcons";

const styles = stylex.create({
  overlay: {
    position: "fixed",
    inset: 0,
    backgroundColor: colors.scrim,
    display: "grid",
    placeItems: "center",
    padding: "20px",
    zIndex: 80,
  },
  modal: {
    width: "min(440px, 100%)",
    backgroundColor: colors.bgElev,
    border: `1px solid ${colors.line}`,
    borderRadius: radius.lg,
    padding: "26px 24px",
    boxShadow: colors.shadowPop,
    boxSizing: "border-box",
    color: colors.ink,
  },
  topRow: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    gap: "10px",
    marginBottom: "8px",
  },
  providerHead: {
    display: "inline-flex",
    alignItems: "center",
    gap: "8px",
    fontSize: "17px",
    fontWeight: 600,
    color: colors.ink,
  },
  sub: {
    fontSize: "13px",
    color: colors.ink3,
    lineHeight: 1.45,
    marginBottom: "16px",
  },
  field: { marginBottom: "12px" },
  label: {
    display: "block",
    fontSize: "12px",
    color: colors.ink3,
    marginBottom: "5px",
    fontWeight: 500,
  },
  input: {
    width: "100%",
    boxSizing: "border-box",
    padding: "10px 12px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "13.5px",
    outline: "none",
    ":focus": { borderColor: colors.accent },
  },
  hint: {
    fontSize: "11.5px",
    color: colors.ink3,
    marginTop: "5px",
    lineHeight: 1.4,
  },
  err: {
    marginTop: "10px",
    fontSize: "12.5px",
    color: colors.danger,
    backgroundColor: colors.dangerSoft,
    borderRadius: radius.sm,
    padding: "8px 10px",
  },
  actions: {
    display: "flex",
    justifyContent: "flex-end",
    gap: "10px",
    marginTop: "18px",
  },
  ghost: {
    padding: "9px 14px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink2,
    fontSize: "13px",
    fontWeight: 500,
    cursor: "pointer",
  },
  submit: {
    padding: "9px 16px",
    borderRadius: radius.md,
    border: 0,
    backgroundColor: colors.accent,
    color: colors.accentInk,
    fontSize: "13.5px",
    fontWeight: 600,
    cursor: "pointer",
    ":disabled": { opacity: 0.55, cursor: "not-allowed" },
  },
});

export type FederatedModalConfig = {
  initialProvider: string; // "Google" | "SignInWithApple" | "SSO" | custom Cognito provider name
  mode: "signin" | "link" | "invite";
  defaultEmail?: string;
};

type Props = {
  config: FederatedModalConfig;
  onClose: () => void;
  onTokenMinted: (idToken: string, meta: { provider: string; email: string; displayLabel?: string }) => Promise<void>;
};

/**
 * Local-dev federated Cognito simulator modal.
 * When `VITE_COGNITO_HOSTED_DOMAIN` is unset (`env=local`), mints a real RS256 JWT carrying AWS Cognito's
 * federated `identities` claim (`Google`, `SignInWithApple`, `Microsoft`, `Okta`, or any custom OIDC/SAML IdP)
 * so Google/Apple/SSO sign-in, invite acceptance, and multi-login account linking run end-to-end locally.
 */
export function FederatedPromptModal({ config, onClose, onTokenMinted }: Props) {
  const ssoOptions = getConfiguredProviders().filter(
    (p) => p.cognitoName !== "Google" && p.cognitoName !== "SignInWithApple",
  );
  const isCustomSso = config.initialProvider === "SSO";

  const [providerName, setProviderName] = useState<string>(() =>
    isCustomSso ? (ssoOptions[0]?.cognitoName ?? "Okta") : config.initialProvider,
  );
  const [customProvider, setCustomProvider] = useState("");
  const [email, setEmail] = useState<string>(() => {
    if (config.defaultEmail) return config.defaultEmail;
    if (config.initialProvider === "Google") return "";
    return "";
  });
  const [displayLabel, setDisplayLabel] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [onClose]);

  const effectiveProvider = providerName === "__custom__" ? customProvider.trim() : providerName;
  const friendlyProvider =
    effectiveProvider === "Google"
      ? "Google"
      : effectiveProvider === "SignInWithApple"
        ? "Apple"
        : effectiveProvider || "SSO Provider";

  const placeholderEmail =
    effectiveProvider === "Google"
      ? "you@gmail.com"
      : effectiveProvider === "SignInWithApple"
        ? "privaterelay@appleid.com"
        : "you@company.com";

  const canSubmit = email.trim().includes("@") && effectiveProvider.length > 0 && !busy;

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!canSubmit) return;
    setBusy(true);
    setError(null);
    try {
      const cleanEmail = email.trim().toLowerCase();
      const tok = await devToken(cleanEmail, "staff", { provider: effectiveProvider });
      await onTokenMinted(tok, {
        provider: effectiveProvider,
        email: cleanEmail,
        displayLabel: displayLabel.trim() || undefined,
      });
    } catch (err) {
      setError(
        err instanceof ApiError
          ? err.detail
          : err instanceof Error
            ? err.message
            : "Could not complete federated authentication.",
      );
      setBusy(false);
    }
  };

  return (
    <div {...stylex.props(styles.overlay)} onClick={onClose}>
      <form
        {...stylex.props(styles.modal)}
        role="dialog"
        aria-modal="true"
        aria-label={`Continue with ${friendlyProvider}`}
        data-testid="federated-sso-modal"
        onClick={(e) => e.stopPropagation()}
        onSubmit={handleSubmit}
      >
        <div {...stylex.props(styles.topRow)}>
          <span {...stylex.props(styles.providerHead)}>
            {effectiveProvider === "Google" ? (
              <GoogleMark size={18} />
            ) : effectiveProvider === "SignInWithApple" ? (
              <AppleMark size={18} />
            ) : (
              <SsoKeyMark size={18} />
            )}
            <span>
              {config.mode === "link"
                ? `Connect ${friendlyProvider}`
                : config.mode === "invite"
                  ? `Accept with ${friendlyProvider}`
                  : `Continue with ${friendlyProvider}`}
            </span>
          </span>
          <Pill tone="accent">Local Cognito IdP</Pill>
        </div>

        <div {...stylex.props(styles.sub)}>
          {config.mode === "link"
            ? `Associate a ${friendlyProvider} login with your Kanzen account. It can use the same email or a separate personal/relay address.`
            : config.mode === "invite"
              ? `Sign in with ${friendlyProvider} to activate your workspace invitation and bind this login to your account.`
              : `Enter the ${friendlyProvider} account email linked to your Kanzen profile.`}
        </div>

        {isCustomSso && (
          <div {...stylex.props(styles.field)}>
            <label htmlFor="fed-idp" {...stylex.props(styles.label)}>
              Cognito identity provider
            </label>
            <select
              id="fed-idp"
              {...stylex.props(styles.input)}
              value={providerName}
              onChange={(e) => setProviderName(e.target.value)}
            >
              {ssoOptions.map((opt) => (
                <option key={opt.cognitoName} value={opt.cognitoName}>
                  {opt.label} ({opt.cognitoName})
                </option>
              ))}
              <option value="__custom__">Custom Cognito OIDC / SAML provider…</option>
            </select>
          </div>
        )}

        {isCustomSso && providerName === "__custom__" && (
          <div {...stylex.props(styles.field)}>
            <label htmlFor="fed-custom-idp" {...stylex.props(styles.label)}>
              Provider name in Cognito
            </label>
            <input
              id="fed-custom-idp"
              {...stylex.props(styles.input)}
              value={customProvider}
              onChange={(e) => setCustomProvider(e.target.value)}
              placeholder="e.g. GoogleWorkspace or saml:AzureAD"
            />
          </div>
        )}

        <div {...stylex.props(styles.field)}>
          <label htmlFor="fed-email" {...stylex.props(styles.label)}>
            {friendlyProvider} email
          </label>
          <input
            id="fed-email"
            type="email"
            autoFocus
            {...stylex.props(styles.input)}
            value={email}
            onChange={(e) => setEmail(e.target.value)}
            placeholder={placeholderEmail}
            data-testid="federated-email-input"
          />
          {effectiveProvider === "SignInWithApple" && (
            <div {...stylex.props(styles.hint)}>
              Supports Hide My Email (`@privaterelay.appleid.com`) once linked to your Kanzen user.
            </div>
          )}
        </div>

        {config.mode === "link" && (
          <div {...stylex.props(styles.field)}>
            <label htmlFor="fed-label" {...stylex.props(styles.label)}>
              Label (optional)
            </label>
            <input
              id="fed-label"
              {...stylex.props(styles.input)}
              value={displayLabel}
              onChange={(e) => setDisplayLabel(e.target.value)}
              placeholder={`e.g. Personal ${friendlyProvider}`}
              data-testid="federated-label-input"
            />
          </div>
        )}

        {error && (
          <div {...stylex.props(styles.err)} role="alert" data-testid="federated-error">
            {error}
          </div>
        )}

        <div {...stylex.props(styles.actions)}>
          <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>
            Cancel
          </button>
          <button
            type="submit"
            disabled={!canSubmit}
            {...stylex.props(styles.submit)}
            data-testid="federated-submit"
          >
            {busy ? "Verifying…" : `Continue with ${friendlyProvider}`}
          </button>
        </div>
      </form>
    </div>
  );
}
