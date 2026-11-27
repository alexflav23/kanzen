import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Pill } from "../../components/Pill";
import { Loading } from "../../components/states";
import { useAuth } from "../../state/AuthContext";
import { listProperties } from "../../services/properties";
import {
  inviteWorkspaceUser,
  listWorkspaceUsers,
  resendWorkspaceInvite,
  revokeWorkspaceInvite,
  type WorkspaceUser,
} from "../../services/workspaceUsers";
import { ApiError } from "../../services/http";

const styles = stylex.create({
  wrap: {
    display: "flex",
    flexDirection: "column",
    gap: "18px",
  },
  formBox: {
    padding: "20px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgSunken,
    display: "flex",
    flexDirection: "column",
    gap: "14px",
  },
  formBoxGlass: {
    padding: "26px 28px",
    borderRadius: "20px",
    border: "1px solid rgba(255, 255, 255, 0.12)",
    backgroundColor: "rgba(255, 255, 255, 0.045)",
    gap: "18px",
  },
  grid2: {
    display: "grid",
    gridTemplateColumns: "1fr 1fr",
    gap: "16px",
    "@media (max-width: 680px)": {
      gridTemplateColumns: "1fr",
    },
  },
  field: {
    display: "flex",
    flexDirection: "column",
    gap: "6px",
  },
  label: {
    fontSize: "12.5px",
    color: colors.ink3,
    fontWeight: 500,
  },
  labelGlass: {
    fontSize: "13.5px",
    color: "#D5DAE4",
  },
  input: {
    width: "100%",
    boxSizing: "border-box",
    height: "44px",
    padding: "0 12px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "14px",
    outline: "none",
    ":focus": { borderColor: colors.accent },
  },
  inputGlass: {
    height: "54px",
    padding: "0 18px",
    borderRadius: "14px",
    border: "1px solid rgba(255, 255, 255, 0.16)",
    backgroundColor: "rgba(20, 23, 31, 0.85)",
    color: "#F5F5F7",
    fontSize: "16px",
    ":focus": {
      borderColor: "rgba(255, 255, 255, 0.54)",
      boxShadow: "0 0 0 4px rgba(255, 255, 255, 0.08)",
    },
  },
  checkRow: {
    display: "flex",
    alignItems: "center",
    gap: "10px",
    fontSize: "13px",
    color: colors.ink2,
    cursor: "pointer",
  },
  checkRowGlass: {
    fontSize: "14px",
    color: "#C8D0E0",
  },
  formFooter: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    gap: "14px",
    flexWrap: "wrap",
  },
  hint: {
    fontSize: "12.5px",
    color: colors.ink3,
    lineHeight: 1.45,
  },
  hintGlass: {
    color: "#9EA7BA",
    fontSize: "13px",
  },
  inviteBtn: {
    height: "44px",
    padding: "0 20px",
    borderRadius: radius.sm,
    border: 0,
    backgroundColor: colors.accent,
    color: colors.accentInk,
    fontSize: "13.5px",
    fontWeight: 600,
    cursor: "pointer",
    ":disabled": { opacity: 0.5, cursor: "not-allowed" },
  },
  inviteBtnGlass: {
    height: "50px",
    padding: "0 24px",
    borderRadius: "13px",
    backgroundColor: "rgba(255, 255, 255, 0.16)",
    border: "1px solid rgba(255, 255, 255, 0.24)",
    color: "#F5F5F7",
    fontSize: "14.5px",
    ":hover": {
      backgroundColor: "rgba(255, 255, 255, 0.24)",
    },
  },
  latestInviteBox: {
    padding: "14px 16px",
    borderRadius: radius.md,
    border: `1px solid ${colors.accent}`,
    backgroundColor: colors.accentSoft,
    display: "flex",
    flexDirection: "column",
    gap: "9px",
  },
  latestInviteBoxGlass: {
    padding: "16px 20px",
    borderRadius: "16px",
    border: "1px solid rgba(52, 211, 153, 0.35)",
    backgroundColor: "rgba(52, 211, 153, 0.13)",
  },
  latestHead: {
    fontSize: "13.5px",
    fontWeight: 600,
    color: colors.ink,
  },
  latestHeadGlass: {
    color: "#ECFDF5",
  },
  linkRow: {
    display: "flex",
    alignItems: "center",
    gap: "8px",
    flexWrap: "wrap",
  },
  codeUrl: {
    flex: 1,
    minWidth: "180px",
    padding: "8px 11px",
    borderRadius: radius.sm,
    backgroundColor: colors.bg,
    border: `1px solid ${colors.line}`,
    fontFamily: "monospace",
    fontSize: "12.5px",
    color: colors.ink,
    overflow: "hidden",
    textOverflow: "ellipsis",
    whiteSpace: "nowrap",
  },
  codeUrlGlass: {
    backgroundColor: "rgba(0, 0, 0, 0.38)",
    border: "1px solid rgba(255, 255, 255, 0.14)",
    color: "#F5F5F7",
    borderRadius: "10px",
  },
  smallBtn: {
    padding: "7px 13px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink,
    fontSize: "12.5px",
    fontWeight: 500,
    cursor: "pointer",
    textDecoration: "none",
  },
  smallBtnGlass: {
    borderRadius: "10px",
    border: "1px solid rgba(255, 255, 255, 0.16)",
    backgroundColor: "rgba(255, 255, 255, 0.1)",
    color: "#F5F5F7",
  },
  dangerBtn: {
    color: colors.danger,
  },
  dangerBtnGlass: {
    color: "#FCA5A5",
  },
  listTitle: {
    fontSize: "11px",
    letterSpacing: "0.1em",
    textTransform: "uppercase",
    color: colors.ink3,
    fontWeight: 600,
  },
  listTitleGlass: {
    color: "#9EA7BA",
  },
  memberList: {
    display: "flex",
    flexDirection: "column",
    gap: "9px",
  },
  memberRow: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    gap: "12px",
    padding: "12px 15px",
    borderRadius: radius.md,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    flexWrap: "wrap",
  },
  memberRowGlass: {
    padding: "14px 18px",
    borderRadius: "15px",
    border: "1px solid rgba(255, 255, 255, 0.12)",
    backgroundColor: "rgba(255, 255, 255, 0.05)",
  },
  memberInfo: {
    flex: 1,
    minWidth: "180px",
  },
  memberName: {
    fontSize: "14px",
    fontWeight: 600,
    color: colors.ink,
  },
  memberNameGlass: {
    color: "#F5F5F7",
  },
  memberEmail: {
    fontSize: "12.5px",
    color: colors.ink3,
    marginTop: "2px",
  },
  memberEmailGlass: {
    color: "#A7B0C2",
  },
  badges: {
    display: "flex",
    alignItems: "center",
    gap: "6px",
    flexWrap: "wrap",
  },
  glassChip: {
    fontSize: "11.5px",
    fontWeight: 600,
    padding: "3px 9px",
    borderRadius: "999px",
    backgroundColor: "rgba(255, 255, 255, 0.12)",
    color: "#F5F5F7",
  },
  err: {
    padding: "10px 12px",
    borderRadius: radius.sm,
    backgroundColor: colors.dangerSoft,
    color: colors.danger,
    fontSize: "13px",
  },
});

function shortProviderLabel(p: string): string {
  const lower = p.toLowerCase();
  if (lower === "google") return "Google";
  if (lower === "apple" || lower === "signinwithapple") return "Apple";
  if (lower === "cognito_native" || lower === "cognito") return "Email";
  if (lower.startsWith("oidc:")) return lower.slice(5).toUpperCase();
  if (lower.startsWith("saml:")) return lower.slice(5).toUpperCase();
  return p;
}

export function WorkspaceInvitePanel({ variant = "default" }: { variant?: "default" | "glass" }) {
  const { token, role, can } = useAuth();
  const qc = useQueryClient();
  const isGlass = variant === "glass";
  const canInvite = role === "principal" || can("*", "admin");

  const usersQ = useQuery({
    queryKey: ["workspace-users", token],
    queryFn: () => listWorkspaceUsers(token),
    enabled: !!token,
  });
  const propsQ = useQuery({
    queryKey: ["properties", token],
    queryFn: () => listProperties(token),
    enabled: !!token,
  });

  const [name, setName] = useState("");
  const [email, setEmail] = useState("");
  const [memberRole, setMemberRole] = useState<"manager" | "staff" | "principal">("manager");
  const [propertyId, setPropertyId] = useState("");
  const [createPerson, setCreatePerson] = useState(true);
  const [latestInvite, setLatestInvite] = useState<{ name: string; path: string } | null>(null);
  const [copied, setCopied] = useState(false);
  const [errMsg, setErrMsg] = useState<string | null>(null);

  const refreshAll = () => {
    void qc.invalidateQueries({ queryKey: ["workspace-users"] });
    void qc.invalidateQueries({ queryKey: ["people"] });
    void qc.invalidateQueries({ queryKey: ["rbac"] });
    void qc.invalidateQueries({ queryKey: ["rbac-users"] });
  };

  const inviteMut = useMutation({
    mutationFn: () =>
      inviteWorkspaceUser(token, {
        displayName: name.trim(),
        email: email.trim().toLowerCase(),
        role: memberRole,
        propertyIds: propertyId ? [propertyId] : [],
        createPersonRecord: createPerson,
      }),
    onSuccess: (res) => {
      setErrMsg(null);
      setLatestInvite({ name: res.user.displayName, path: res.invitePath });
      setCopied(false);
      setName("");
      setEmail("");
      setPropertyId("");
      refreshAll();
    },
    onError: (err) => {
      setErrMsg(err instanceof ApiError ? err.detail : "Could not send invitation.");
    },
  });

  const resendMut = useMutation({
    mutationFn: (u: WorkspaceUser) => resendWorkspaceInvite(token, u.id),
    onSuccess: (res) => {
      setErrMsg(null);
      setLatestInvite({ name: res.user.displayName, path: res.invitePath });
      setCopied(false);
      refreshAll();
    },
    onError: (err) => {
      setErrMsg(err instanceof ApiError ? err.detail : "Could not resend invitation.");
    },
  });

  const revokeMut = useMutation({
    mutationFn: (userId: string) => revokeWorkspaceInvite(token, userId),
    onSuccess: () => {
      setErrMsg(null);
      refreshAll();
    },
    onError: (err) => {
      setErrMsg(err instanceof ApiError ? err.detail : "Could not revoke invitation.");
    },
  });

  const fullInviteUrl =
    latestInvite && typeof window !== "undefined"
      ? `${window.location.origin}${latestInvite.path}`
      : latestInvite?.path ?? "";

  const copyLink = async () => {
    if (!fullInviteUrl) return;
    try {
      await navigator.clipboard.writeText(fullInviteUrl);
      setCopied(true);
    } catch {
      setCopied(true);
    }
  };

  const canSubmit = name.trim().length > 0 && email.trim().includes("@") && !inviteMut.isPending;

  return (
    <div {...stylex.props(styles.wrap)} data-testid="workspace-invite-panel">
      {canInvite && (
        <div {...stylex.props(styles.formBox, isGlass && styles.formBoxGlass)}>
          <div {...stylex.props(styles.grid2)}>
            <label {...stylex.props(styles.field)}>
              <span {...stylex.props(styles.label, isGlass && styles.labelGlass)}>Full name</span>
              <input
                {...stylex.props(styles.input, isGlass && styles.inputGlass)}
                aria-label="Member name"
                value={name}
                onChange={(e) => setName(e.target.value)}
                placeholder="e.g. Clara Vance"
                data-testid="invite-name-input"
              />
            </label>
            <label {...stylex.props(styles.field)}>
              <span {...stylex.props(styles.label, isGlass && styles.labelGlass)}>Email address</span>
              <input
                type="email"
                {...stylex.props(styles.input, isGlass && styles.inputGlass)}
                aria-label="Member email"
                value={email}
                onChange={(e) => setEmail(e.target.value)}
                placeholder="clara@household.family"
                data-testid="invite-email-input"
              />
            </label>
          </div>

          <div {...stylex.props(styles.grid2)}>
            <label {...stylex.props(styles.field)}>
              <span {...stylex.props(styles.label, isGlass && styles.labelGlass)}>Workspace role</span>
              <select
                {...stylex.props(styles.input, isGlass && styles.inputGlass)}
                aria-label="Workspace role"
                value={memberRole}
                onChange={(e) => setMemberRole(e.target.value as "manager" | "staff" | "principal")}
                data-testid="invite-role-select"
              >
                <option value="manager">Manager (operations &amp; approvals)</option>
                <option value="staff">Staff (property &amp; assigned tasks)</option>
                <option value="principal">Principal (full household &amp; wealth)</option>
              </select>
            </label>
            <label {...stylex.props(styles.field)}>
              <span {...stylex.props(styles.label, isGlass && styles.labelGlass)}>Property scope (optional)</span>
              <select
                {...stylex.props(styles.input, isGlass && styles.inputGlass)}
                aria-label="Property scope"
                value={propertyId}
                onChange={(e) => setPropertyId(e.target.value)}
              >
                <option value="">All properties</option>
                {(propsQ.data ?? []).map((p) => (
                  <option key={p.id} value={p.id}>
                    {p.name}
                  </option>
                ))}
              </select>
            </label>
          </div>

          <label {...stylex.props(styles.checkRow, isGlass && styles.checkRowGlass)}>
            <input
              type="checkbox"
              checked={createPerson}
              onChange={(e) => setCreatePerson(e.target.checked)}
            />
            <span>Also create linked People &amp; HR roster profile</span>
          </label>

          <div {...stylex.props(styles.formFooter)}>
            <span {...stylex.props(styles.hint, isGlass && styles.hintGlass)}>
              Invited users can sign in with Google, Apple, or SSO and attach extra logins anytime.
            </span>
            <button
              type="button"
              disabled={!canSubmit}
              {...stylex.props(styles.inviteBtn, isGlass && styles.inviteBtnGlass)}
              data-testid="send-workspace-invite"
              onClick={() => inviteMut.mutate()}
            >
              {inviteMut.isPending ? "Sending…" : "Send invite"}
            </button>
          </div>
        </div>
      )}

      {latestInvite && (
        <div
          {...stylex.props(styles.latestInviteBox, isGlass && styles.latestInviteBoxGlass)}
          role="status"
          data-testid="latest-invite-banner"
        >
          <div {...stylex.props(styles.latestHead, isGlass && styles.latestHeadGlass)}>
            Invitation ready for {latestInvite.name} (emailed + shareable link):
          </div>
          <div {...stylex.props(styles.linkRow)}>
            <code {...stylex.props(styles.codeUrl, isGlass && styles.codeUrlGlass)} data-testid="latest-invite-path">
              {fullInviteUrl}
            </code>
            <button
              type="button"
              {...stylex.props(styles.smallBtn, isGlass && styles.smallBtnGlass)}
              data-testid="copy-invite-link"
              onClick={() => void copyLink()}
            >
              {copied ? "Copied ✓" : "Copy link"}
            </button>
            <a
              href={latestInvite.path}
              {...stylex.props(styles.smallBtn, isGlass && styles.smallBtnGlass)}
              data-testid="open-invite-link"
            >
              Open link
            </a>
          </div>
        </div>
      )}

      {errMsg && (
        <div {...stylex.props(styles.err)} role="alert">
          {errMsg}
        </div>
      )}

      {usersQ.isPending ? (
        <Loading label="Loading workspace accounts…" />
      ) : usersQ.data && usersQ.data.length > 0 ? (
        <>
          <div {...stylex.props(styles.listTitle, isGlass && styles.listTitleGlass)}>
            Workspace members &amp; invitations · {usersQ.data.length}
          </div>
          <div {...stylex.props(styles.memberList)}>
            {usersQ.data.map((u) => (
              <div
                key={u.id}
                {...stylex.props(styles.memberRow, isGlass && styles.memberRowGlass)}
                data-testid={`workspace-member-${u.email}`}
              >
                <div {...stylex.props(styles.memberInfo)}>
                  <div {...stylex.props(styles.memberName, isGlass && styles.memberNameGlass)}>{u.displayName}</div>
                  <div {...stylex.props(styles.memberEmail, isGlass && styles.memberEmailGlass)}>{u.email}</div>
                </div>
                <div {...stylex.props(styles.badges)}>
                  {isGlass ? (
                    <>
                      <span {...stylex.props(styles.glassChip)}>{u.role}</span>
                      <span {...stylex.props(styles.glassChip)}>{u.status}</span>
                      {u.providers.map((prov) => (
                        <span key={prov} {...stylex.props(styles.glassChip)}>
                          {shortProviderLabel(prov)}
                        </span>
                      ))}
                    </>
                  ) : (
                    <>
                      <Pill tone="accent">{u.role}</Pill>
                      <Pill tone={u.status === "active" ? "positive" : "warn"}>{u.status}</Pill>
                      {u.providers.map((prov) => (
                        <Pill key={prov}>{shortProviderLabel(prov)}</Pill>
                      ))}
                    </>
                  )}
                  {canInvite && u.status === "invited" && (
                    <>
                      <button
                        type="button"
                        {...stylex.props(styles.smallBtn, isGlass && styles.smallBtnGlass)}
                        disabled={resendMut.isPending}
                        data-testid={`resend-invite-${u.email}`}
                        onClick={() => resendMut.mutate(u)}
                      >
                        Resend link
                      </button>
                      <button
                        type="button"
                        {...stylex.props(
                          styles.smallBtn,
                          isGlass ? styles.smallBtnGlass : null,
                          isGlass ? styles.dangerBtnGlass : styles.dangerBtn,
                        )}
                        disabled={revokeMut.isPending}
                        data-testid={`revoke-invite-${u.email}`}
                        onClick={() => revokeMut.mutate(u.id)}
                      >
                        Revoke
                      </button>
                    </>
                  )}
                </div>
              </div>
            ))}
          </div>
        </>
      ) : null}
    </div>
  );
}
