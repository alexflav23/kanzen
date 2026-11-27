import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Card } from "../../components/Card";
import { Pill } from "../../components/Pill";
import { Loading } from "../../components/states";
import { useAuth } from "../../state/AuthContext";
import * as workspaceService from "../../services/workspace";
import {
  connectWorkspace,
  getWorkspaceStatus,
  setWorkspaceCalendar,
  type WorkspaceQueueItem,
} from "../../services/workspace";
import { ApiError } from "../../services/http";

const styles = stylex.create({
  pad: { padding: "22px 24px" },
  label: { fontSize: "11px", letterSpacing: "0.08em", textTransform: "uppercase", color: colors.ink3, fontWeight: 600, marginBottom: "4px" },
  blurb: { fontSize: "13px", color: colors.ink3, marginBottom: "16px", lineHeight: 1.5 },
  statusRow: { display: "flex", alignItems: "center", gap: "12px", padding: "12px 14px", backgroundColor: colors.bgSunken, borderRadius: radius.md, marginBottom: "16px" },
  statusName: { flex: 1, minWidth: 0 },
  statusTitle: { fontSize: "13px", fontWeight: 500, color: colors.ink },
  statusSub: { fontSize: "11.5px", color: colors.ink3, marginTop: "1px" },
  mbRow: { display: "flex", flexWrap: "wrap", gap: "6px", marginBottom: "16px" },
  form: { display: "flex", flexDirection: "column", gap: "12px" },
  fieldGroup: { display: "flex", flexDirection: "column", gap: "4px" },
  fieldLabel: { fontSize: "11px", color: colors.ink3 },
  input: { padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13px", width: "100%", boxSizing: "border-box" },
  textarea: { padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "12px", width: "100%", boxSizing: "border-box", minHeight: "80px", fontFamily: "monospace", resize: "vertical" },
  hint: { fontSize: "11.5px", color: colors.ink3 },
  btn: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "9px 16px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px", alignSelf: "flex-start" },
  ghostBtn: { display: "inline-flex", alignItems: "center", gap: "5px", padding: "6px 11px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink2, cursor: "pointer", fontSize: "12px", fontFamily: "inherit" },
  btnDisabled: { opacity: 0.5, cursor: "not-allowed" },
  err: { fontSize: "12.5px", color: colors.danger, marginTop: "4px" },
  calBlock: { marginTop: "20px", paddingTop: "18px", borderTop: `1px solid ${colors.line}` },
  calRow: { display: "flex", gap: "8px", alignItems: "stretch" },
  queueBlock: { marginTop: "20px", paddingTop: "18px", borderTop: `1px solid ${colors.line}`, display: "flex", flexDirection: "column", gap: "10px" },
  queueHead: { display: "flex", alignItems: "center", justifyContent: "space-between", gap: "10px" },
  queueGrid: { display: "grid", gridTemplateColumns: "1fr 1fr", gap: "10px" },
  queueTile: { padding: "10px 12px", borderRadius: radius.sm, backgroundColor: colors.bgSunken, border: `1px solid ${colors.line}` },
  queueTileTitle: { fontSize: "12px", fontWeight: 600, color: colors.ink, marginBottom: "4px" },
  queueStats: { fontSize: "11.5px", color: colors.ink3, fontVariantNumeric: "tabular-nums" },
  queueList: { display: "flex", flexDirection: "column", gap: "6px" },
  queueItem: { display: "flex", alignItems: "center", justifyContent: "space-between", gap: "10px", padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg },
  queueItemMain: { flex: 1, minWidth: 0 },
  queueItemTitle: { fontSize: "12px", fontWeight: 500, color: colors.ink },
  queueItemErr: { fontSize: "11.5px", color: colors.danger, marginTop: "2px", wordBreak: "break-word" },
});

/** F44 / Issue #12 — Settings → Integrations → Google Workspace.
  * Encrypts service-account JSON credentials at rest (`AES-256-GCM`), maps operational mailboxes, configures Calendar
  * sync, and surfaces Gmail/Calendar queue health (`pending`, `retrying`, `dead_letter`) + operator retry.
  */
export function WorkspaceCard() {
  const { token } = useAuth();
  const qc = useQueryClient();
  const statusQ = useQuery({ queryKey: ["workspace", token], queryFn: () => getWorkspaceStatus(token) });

  const [domain, setDomain] = useState("");
  const [email, setEmail] = useState("");
  const [json, setJson] = useState("");
  const [calendarId, setCalendarId] = useState("");

  const connectMut = useMutation({
    mutationFn: () => connectWorkspace({ domain: domain.trim(), serviceAccountEmail: email.trim(), serviceAccountJson: json }, token),
    onSuccess: () => {
      setJson(""); // never keep the pasted key in component state once it's been handed off
      qc.invalidateQueries({ queryKey: ["workspace"] });
    },
  });

  const calendarMut = useMutation({
    mutationFn: () => setWorkspaceCalendar(calendarId.trim(), token),
    onSuccess: () => { setCalendarId(""); qc.invalidateQueries({ queryKey: ["workspace"] }); },
  });

  const retryMut = useMutation({
    mutationFn: (itemId?: string) =>
      typeof workspaceService.retryWorkspaceQueues === "function"
        ? workspaceService.retryWorkspaceQueues({ queue: "all", itemId: itemId ?? null }, token)
        : Promise.reject(new Error("retry unavailable")),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["workspace"] }),
  });

  const s = statusQ.data;
  const canSubmit = domain.trim() !== "" && email.includes("@") && json.includes("private_key") && !connectMut.isPending;
  const queues = s?.queues;
  const hasRetryableItems =
    (queues?.items ?? []).some((i) => i.status === "retrying" || i.status === "dead_letter" || i.status === "failed");

  return (
    <Card style={styles.pad}>
      <div {...stylex.props(styles.label)}>Google Workspace</div>
      <p {...stylex.props(styles.blurb)}>
        Connect a domain-wide service account so Kanzen can send mail, sync calendars and file documents as your team.
        Credentials are sealed at rest with <strong>AES-256-GCM</strong> and never returned or logged.
      </p>

      {statusQ.isPending ? (
        <Loading />
      ) : (
        <div {...stylex.props(styles.statusRow)} data-testid="workspace-status">
          <div {...stylex.props(styles.statusName)}>
            <div {...stylex.props(styles.statusTitle)}>
              {s?.connected ? `Connected · ${s.domain}` : "Not connected"}
            </div>
            <div {...stylex.props(styles.statusSub)}>
              {s?.connected
                ? s.validated
                  ? "Service account validated"
                  : s.validationError ?? "Awaiting validation"
                : "Paste a service-account key below to connect"}
            </div>
          </div>
          {s?.connected && s.encryptedAtRest && <Pill tone="default">Encrypted</Pill>}
          {s?.connected ? (
            <Pill tone={s.validated ? "accent" : "warn"}>{s.validated ? "OK" : "Pending"}</Pill>
          ) : (
            <Pill tone="default">Off</Pill>
          )}
        </div>
      )}

      {s?.connected && s.operationalMailboxes && s.operationalMailboxes.length > 0 && (
        <div {...stylex.props(styles.mbRow)} data-testid="workspace-mailboxes">
          {s.operationalMailboxes.map((addr) => (
            <Pill key={addr} tone="default">{addr}</Pill>
          ))}
        </div>
      )}

      <div {...stylex.props(styles.form)}>
        <div {...stylex.props(styles.fieldGroup)}>
          <label {...stylex.props(styles.fieldLabel)} htmlFor="ws-domain">Workspace domain</label>
          <input id="ws-domain" {...stylex.props(styles.input)} placeholder="e.g. carter-household.com" value={domain} onChange={(e) => setDomain(e.target.value)} />
        </div>
        <div {...stylex.props(styles.fieldGroup)}>
          <label {...stylex.props(styles.fieldLabel)} htmlFor="ws-email">Service-account email</label>
          <input id="ws-email" {...stylex.props(styles.input)} placeholder="kanzen@project.iam.gserviceaccount.com" value={email} onChange={(e) => setEmail(e.target.value)} />
        </div>
        <div {...stylex.props(styles.fieldGroup)}>
          <label {...stylex.props(styles.fieldLabel)} htmlFor="ws-json">Service-account JSON key</label>
          <textarea id="ws-json" {...stylex.props(styles.textarea)} placeholder='{"type":"service_account", …}' value={json} onChange={(e) => setJson(e.target.value)} spellCheck={false} />
          <span {...stylex.props(styles.hint)}>Pasted once, sealed with AES-256-GCM, and wiped from the form — raw private keys are never exposed.</span>
        </div>
        <button
          type="button"
          {...stylex.props(styles.btn, !canSubmit && styles.btnDisabled)}
          disabled={!canSubmit}
          onClick={() => connectMut.mutate()}
        >
          {connectMut.isPending ? "Connecting…" : s?.connected ? "Reconnect" : "Connect Workspace"}
        </button>
        {connectMut.isError && (
          <div {...stylex.props(styles.err)} role="alert">
            {connectMut.error instanceof ApiError ? connectMut.error.detail : "Couldn't connect the Workspace."}
          </div>
        )}
      </div>

      {/* F07 Path B / #12 — once Workspace is connected, map a Google calendar for bidirectional sync. */}
      {s?.connected && (
        <div {...stylex.props(styles.calBlock)} data-testid="calendar-map">
          <div {...stylex.props(styles.fieldGroup)}>
            <label {...stylex.props(styles.fieldLabel)} htmlFor="ws-cal">Google Calendar sync</label>
            <div {...stylex.props(styles.calRow)}>
              <input
                id="ws-cal"
                {...stylex.props(styles.input)}
                placeholder={s.calendarId ?? "household@group.calendar.google.com"}
                value={calendarId}
                onChange={(e) => setCalendarId(e.target.value)}
              />
              <button
                type="button"
                {...stylex.props(styles.btn, (calendarId.trim() === "" || calendarMut.isPending) && styles.btnDisabled)}
                disabled={calendarId.trim() === "" || calendarMut.isPending}
                onClick={() => calendarMut.mutate()}
              >
                {calendarMut.isPending ? "Saving…" : s.calendarId ? "Update" : "Connect calendar"}
              </button>
            </div>
            <span {...stylex.props(styles.hint)}>
              {s.calendarId
                ? `Syncing household events (${s.calendarDirection ?? "two_way"}) with ${s.calendarId}.`
                : "Household calendar events sync bidirectionally with this Google calendar."}
            </span>
            {calendarMut.isError && (
              <div {...stylex.props(styles.err)} role="alert">
                {calendarMut.error instanceof ApiError ? calendarMut.error.detail : "Couldn't map the calendar."}
              </div>
            )}
          </div>
        </div>
      )}

      {/* #12 — Outbound Gmail & Calendar queue health + operator recovery */}
      {s?.connected && queues && (
        <div {...stylex.props(styles.queueBlock)} data-testid="workspace-queues">
          <div {...stylex.props(styles.queueHead)}>
            <span {...stylex.props(styles.fieldLabel)}>Sync &amp; dispatch queues</span>
            {hasRetryableItems && (
              <button
                type="button"
                {...stylex.props(styles.ghostBtn)}
                data-testid="workspace-retry-all"
                disabled={retryMut.isPending}
                onClick={() => retryMut.mutate(undefined)}
              >
                {retryMut.isPending ? "Retrying…" : "Retry failed & dead-letter"}
              </button>
            )}
          </div>
          <div {...stylex.props(styles.queueGrid)}>
            <div {...stylex.props(styles.queueTile)} data-testid="gmail-queue-summary">
              <div {...stylex.props(styles.queueTileTitle)}>Gmail Send</div>
              <div {...stylex.props(styles.queueStats)}>
                {queues.gmail.pending} pending · {queues.gmail.retrying} retrying · {queues.gmail.deadLetter} dead-letter
              </div>
            </div>
            <div {...stylex.props(styles.queueTile)} data-testid="calendar-queue-summary">
              <div {...stylex.props(styles.queueTileTitle)}>Calendar Sync</div>
              <div {...stylex.props(styles.queueStats)}>
                {queues.calendar.pending} pending · {queues.calendar.retrying} retrying · {queues.calendar.deadLetter} dead-letter
              </div>
            </div>
          </div>

          {queues.items.length > 0 && (
            <div {...stylex.props(styles.queueList)} data-testid="workspace-queue-items">
              {queues.items.map((item: WorkspaceQueueItem) => (
                <div key={item.id} {...stylex.props(styles.queueItem)} data-testid="workspace-queue-item">
                  <div {...stylex.props(styles.queueItemMain)}>
                    <div {...stylex.props(styles.queueItemTitle)}>
                      {item.queue} · {item.op} · attempt {item.attempts}/{item.maxAttempts}
                      {item.status === "retrying" ? ` · next ${item.nextAttemptAt.slice(11, 19)}` : ""}
                    </div>
                    {item.lastError && <div {...stylex.props(styles.queueItemErr)}>{item.lastError}</div>}
                  </div>
                  <Pill tone={item.status === "dead_letter" || item.status === "failed" ? "danger" : item.status === "retrying" ? "warn" : "default"}>
                    {item.status}
                  </Pill>
                  {(item.status === "retrying" || item.status === "dead_letter" || item.status === "failed") && (
                    <button
                      type="button"
                      {...stylex.props(styles.ghostBtn)}
                      data-testid={`retry-queue-item-${item.id}`}
                      disabled={retryMut.isPending}
                      onClick={() => retryMut.mutate(item.id)}
                    >
                      Retry
                    </button>
                  )}
                </div>
              ))}
            </div>
          )}
        </div>
      )}
    </Card>
  );
}
