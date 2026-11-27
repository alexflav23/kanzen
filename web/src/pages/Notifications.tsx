import * as stylex from "@stylexjs/stylex";
import { useEffect, useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { Card, CardHeader, CardTitle } from "../components/Card";
import { Pill } from "../components/Pill";
import { useAuth } from "../state/AuthContext";
import { Loading, EmptyState, ErrorState } from "../components/states";
import * as notifService from "../services/notifications";
import {
  getDeliveryDlq,
  getNotifications,
  markRead,
  replayDeliveryDlq,
  type DlqItem,
} from "../services/notifications";

const TIMEZONES = [
  "Europe/London",
  "Asia/Singapore",
  "Europe/Zurich",
  "America/New_York",
  "UTC",
] as const;

const ALL_CHANNELS = ["in_app", "email", "push"] as const;

const styles = stylex.create({
  header: { marginBottom: "20px" },
  eyebrow: { fontSize: "11px", letterSpacing: "0.08em", textTransform: "uppercase", color: colors.ink3, marginBottom: "8px", fontWeight: 600 },
  title: { fontSize: "30px", fontWeight: 600, letterSpacing: "-0.02em", color: colors.ink },
  desc: { color: colors.ink3, marginTop: "6px", fontSize: "14px" },
  stack: { display: "flex", flexDirection: "column", gap: "20px" },
  row: { display: "flex", alignItems: "center", gap: "12px", padding: "14px 18px", borderBottom: `1px solid ${colors.line}` },
  unreadDot: { width: "8px", height: "8px", borderRadius: "999px", backgroundColor: colors.accent, flexShrink: 0 },
  readDot: { width: "8px", height: "8px", flexShrink: 0 },
  grow: { flex: 1, minWidth: 0 },
  nTitle: { fontSize: "14px", fontWeight: 500, color: colors.ink },
  nBody: { fontSize: "12.5px", color: colors.ink3, marginTop: "2px" },
  when: { fontSize: "11.5px", color: colors.ink3, whiteSpace: "nowrap" },
  btn: { padding: "5px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, cursor: "pointer", fontSize: "12.5px", color: colors.ink2 },
  primaryBtn: { padding: "6px 13px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "12.5px", fontWeight: 600 },
  headerRight: { display: "flex", alignItems: "center", gap: "8px", flexWrap: "wrap" },
  dlqHealthy: { padding: "14px 18px", fontSize: "13px", color: colors.ink3 },
  dlqError: { fontSize: "12px", color: colors.danger, marginTop: "3px" },
  dlqMeta: { fontSize: "12px", color: colors.ink3, marginTop: "2px" },
  pad: { padding: "16px 18px", display: "flex", flexDirection: "column", gap: "14px" },
  formGrid: { display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(180px, 1fr))", gap: "12px", alignItems: "end" },
  field: { display: "flex", flexDirection: "column", gap: "5px" },
  label: { fontSize: "12px", color: colors.ink3 },
  control: { padding: "7px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13px" },
  checkRow: { display: "inline-flex", alignItems: "center", gap: "8px", fontSize: "13px", color: colors.ink, cursor: "pointer" },
  matrixRow: { display: "flex", alignItems: "center", gap: "12px", padding: "10px 18px", borderBottom: `1px solid ${colors.line}`, flexWrap: "wrap" },
  chanGroup: { display: "inline-flex", alignItems: "center", gap: "12px" },
  chanCheck: { display: "inline-flex", alignItems: "center", gap: "5px", fontSize: "12.5px", color: colors.ink2, cursor: "pointer" },
  savedMsg: { fontSize: "12px", color: colors.positive, fontWeight: 500 },
  errMsg: { fontSize: "12px", color: colors.danger },
});

const ago = (iso: string) => {
  const mins = Math.max(0, Math.round((Date.now() - new Date(iso).getTime()) / 60000));
  if (mins < 60) return `${mins}m ago`;
  const hrs = Math.round(mins / 60);
  return hrs < 24 ? `${hrs}h ago` : `${Math.round(hrs / 24)}d ago`;
};

/** F34 / Issues #15 & #36 — Notification centre, per-channel/per-event preferences, IANA timezone quiet hours,
  * deferred delivery queue, Principal policy controls, and DLQ inspection & replay. */
export function Notifications() {
  const { token, role, can } = useAuth();
  const qc = useQueryClient();
  const isPrincipal = role === "principal" || can("*", "admin");
  let hasPrefsApi = false;
  try {
    hasPrefsApi = typeof (notifService as Record<string, unknown>).getNotificationPreferences === "function";
  } catch {
    hasPrefsApi = false;
  }

  const inbox = useQuery({
    queryKey: ["notifications", token],
    queryFn: () => getNotifications(token),
  });

  const read = useMutation({
    mutationFn: (id: string) => markRead(id, token),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["notifications"] }),
  });

  const prefsQ = useQuery({
    queryKey: ["notification-preferences", token],
    queryFn: () => notifService.getNotificationPreferences(token),
    enabled: Boolean(token && hasPrefsApi),
  });

  const [quietEnabled, setQuietEnabled] = useState(false);
  const [quietStart, setQuietStart] = useState("22:00");
  const [quietEnd, setQuietEnd] = useState("07:00");
  const [timeZone, setTimeZone] = useState("Europe/London");
  const [matrix, setMatrix] = useState<Record<string, string[]>>({});
  const [prefsSaved, setPrefsSaved] = useState(false);

  const [allowedChans, setAllowedChans] = useState<string[]>(["in_app", "email", "push"]);
  const [mandatoryInput, setMandatoryInput] = useState("");
  const [urgentInput, setUrgentInput] = useState("");
  const [policySaved, setPolicySaved] = useState(false);

  useEffect(() => {
    if (!prefsQ.data) return;
    const { preferences, policy } = prefsQ.data;
    setQuietEnabled(preferences.quietHoursEnabled);
    setQuietStart(preferences.quietStartLocal);
    setQuietEnd(preferences.quietEndLocal);
    setTimeZone(preferences.timeZone);
    setMatrix(preferences.channelMatrix);
    setAllowedChans(policy.allowedChannels);
    setMandatoryInput(policy.mandatoryEventTypes.join(", "));
    setUrgentInput(policy.urgentEventTypes.join(", "));
  }, [prefsQ.data]);

  const savePrefsM = useMutation({
    mutationFn: () =>
      notifService.updateNotificationPreferences(
        {
          timeZone,
          quietHoursEnabled: quietEnabled,
          quietStartLocal: quietStart,
          quietEndLocal: quietEnd,
          channelMatrix: matrix,
        },
        token,
      ),
    onSuccess: () => {
      setPrefsSaved(true);
      qc.invalidateQueries({ queryKey: ["notification-preferences"] });
      setTimeout(() => setPrefsSaved(false), 2000);
    },
  });

  const savePolicyM = useMutation({
    mutationFn: () =>
      notifService.updateNotificationPolicy(
        {
          allowedChannels: allowedChans,
          mandatoryEventTypes: mandatoryInput.split(",").map((s) => s.trim()).filter(Boolean),
          urgentEventTypes: urgentInput.split(",").map((s) => s.trim()).filter(Boolean),
        },
        token,
      ),
    onSuccess: () => {
      setPolicySaved(true);
      qc.invalidateQueries({ queryKey: ["notification-preferences"] });
      setTimeout(() => setPolicySaved(false), 2000);
    },
  });

  const releaseDeferredM = useMutation({
    mutationFn: () => notifService.releaseDeferredNotifications(token),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["notification-preferences"] });
      qc.invalidateQueries({ queryKey: ["notifications"] });
    },
  });

  const dlq = useQuery({
    queryKey: ["notifications-dlq", token],
    queryFn: () => getDeliveryDlq(token),
    enabled: Boolean(token && isPrincipal),
  });

  const replay = useMutation({
    mutationFn: (opts: { channel?: "email" | "push"; ids?: string[] }) => replayDeliveryDlq(opts, token),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["notifications-dlq"] });
      qc.invalidateQueries({ queryKey: ["notifications"] });
    },
  });

  const dlqItems: DlqItem[] = dlq.data ? [...dlq.data.emails, ...dlq.data.pushes] : [];
  const bundle = prefsQ.data;

  const toggleEventChannel = (evType: string, ch: string, allowed: string[]) => {
    setMatrix((prev) => {
      const current = prev[evType] ?? allowed;
      const next = current.includes(ch) ? current.filter((x) => x !== ch) : [...current, ch];
      return { ...prev, [evType]: next };
    });
  };

  return (
    <div>
      <header {...stylex.props(styles.header)}>
        <div {...stylex.props(styles.eyebrow)}>Notifications</div>
        <h1 {...stylex.props(styles.title)}>Notifications</h1>
        <div {...stylex.props(styles.desc)}>
          What the household and the agent did — pinged to you within your channel preferences and local quiet hours, never showing anything you can't see.
        </div>
      </header>

      <div {...stylex.props(styles.stack)}>
        <Card>
          <CardHeader>
            <CardTitle>Recent</CardTitle>
            {inbox.data && inbox.data.unread > 0 && <Pill tone="accent">{inbox.data.unread} unread</Pill>}
          </CardHeader>
          {inbox.isPending ? (
            <Loading />
          ) : inbox.isError ? (
            <ErrorState error={inbox.error} />
          ) : inbox.data.items.length === 0 ? (
            <EmptyState title="All caught up">No notifications.</EmptyState>
          ) : (
            inbox.data.items.map((n) => (
              <div key={n.id} {...stylex.props(styles.row)} data-testid="notification-row">
                <span
                  {...stylex.props(n.read ? styles.readDot : styles.unreadDot)}
                  role="img"
                  aria-label={n.read ? "read" : "unread"}
                />
                <div {...stylex.props(styles.grow)}>
                  <div {...stylex.props(styles.nTitle)}>{n.title}</div>
                  {n.body && <div {...stylex.props(styles.nBody)}>{n.body}</div>}
                </div>
                {n.channels.includes("push") && <Pill>push</Pill>}
                <span {...stylex.props(styles.when)}>{ago(n.createdAt)}</span>
                {!n.read && (
                  <button type="button" {...stylex.props(styles.btn)} onClick={() => read.mutate(n.id)}>
                    Mark read
                  </button>
                )}
              </div>
            ))
          )}
        </Card>

        {bundle && (
          <div data-testid="quiet-hours-card">
            <Card>
              <CardHeader>
                <CardTitle>Quiet hours &amp; timezone</CardTitle>
                <div {...stylex.props(styles.headerRight)}>
                  {prefsSaved && <span {...stylex.props(styles.savedMsg)}>Saved</span>}
                  <button
                    type="button"
                    {...stylex.props(styles.primaryBtn)}
                    data-testid="save-notif-prefs"
                    disabled={savePrefsM.isPending}
                    onClick={() => savePrefsM.mutate()}
                  >
                    {savePrefsM.isPending ? "Saving…" : "Save preferences"}
                  </button>
                </div>
              </CardHeader>
              <div {...stylex.props(styles.pad)}>
                <label {...stylex.props(styles.checkRow)}>
                  <input
                    type="checkbox"
                    aria-label="Enable quiet hours"
                    checked={quietEnabled}
                    onChange={(e) => setQuietEnabled(e.target.checked)}
                  />
                  <span>Defer non-urgent deliveries during quiet hours</span>
                </label>
                <div {...stylex.props(styles.formGrid)}>
                  <label {...stylex.props(styles.field)}>
                    <span {...stylex.props(styles.label)}>Start time (local)</span>
                    <input
                      {...stylex.props(styles.control)}
                      aria-label="Quiet start time"
                      type="time"
                      value={quietStart}
                      onChange={(e) => setQuietStart(e.target.value)}
                    />
                  </label>
                  <label {...stylex.props(styles.field)}>
                    <span {...stylex.props(styles.label)}>End time (local)</span>
                    <input
                      {...stylex.props(styles.control)}
                      aria-label="Quiet end time"
                      type="time"
                      value={quietEnd}
                      onChange={(e) => setQuietEnd(e.target.value)}
                    />
                  </label>
                  <label {...stylex.props(styles.field)}>
                    <span {...stylex.props(styles.label)}>IANA timezone</span>
                    <select
                      {...stylex.props(styles.control)}
                      aria-label="Notification timezone"
                      value={timeZone}
                      onChange={(e) => setTimeZone(e.target.value)}
                    >
                      {TIMEZONES.map((tz) => (
                        <option key={tz} value={tz}>{tz}</option>
                      ))}
                    </select>
                  </label>
                </div>
                <div {...stylex.props(styles.dlqMeta)}>
                  Urgent events bypass quiet hours immediately: {bundle.policy.urgentEventTypes.join(", ") || "none"}.
                </div>
                {savePrefsM.isError && (
                  <div {...stylex.props(styles.errMsg)} role="alert">
                    {savePrefsM.error instanceof Error ? savePrefsM.error.message : "Could not save preferences."}
                  </div>
                )}
              </div>
            </Card>
          </div>
        )}

        {bundle && (
          <div data-testid="channel-matrix-card">
            <Card>
              <CardHeader>
                <CardTitle>Per-event channel preferences</CardTitle>
                <Pill>{bundle.policy.allowedChannels.join(" · ")} enabled by policy</Pill>
              </CardHeader>
              {bundle.supportedEventTypes.map((evType) => {
                const isMandatory = bundle.policy.mandatoryEventTypes.includes(evType);
                const selected = matrix[evType] ?? bundle.policy.allowedChannels;
                return (
                  <div key={evType} {...stylex.props(styles.matrixRow)} data-testid={`pref-row-${evType}`}>
                    <div {...stylex.props(styles.grow)}>
                      <div {...stylex.props(styles.nTitle)}>{evType}</div>
                    </div>
                    {isMandatory && <Pill tone="warn">Mandatory</Pill>}
                    <div {...stylex.props(styles.chanGroup)}>
                      {bundle.policy.allowedChannels.map((ch) => (
                        <label key={ch} {...stylex.props(styles.chanCheck)}>
                          <input
                            type="checkbox"
                            aria-label={`${evType} ${ch}`}
                            checked={isMandatory && ch === "in_app" ? true : selected.includes(ch)}
                            disabled={isMandatory && ch === "in_app"}
                            onChange={() => toggleEventChannel(evType, ch, bundle.policy.allowedChannels)}
                          />
                          <span>{ch}</span>
                        </label>
                      ))}
                    </div>
                  </div>
                );
              })}
            </Card>
          </div>
        )}

        {bundle && bundle.deferred.length > 0 && (
          <div data-testid="deferred-queue-card">
            <Card>
              <CardHeader>
                <CardTitle>Quiet-hours deferred queue · {bundle.deferred.length}</CardTitle>
                <button
                  type="button"
                  {...stylex.props(styles.btn)}
                  data-testid="release-deferred-btn"
                  disabled={releaseDeferredM.isPending}
                  onClick={() => releaseDeferredM.mutate()}
                >
                  {releaseDeferredM.isPending ? "Releasing…" : "Release due now"}
                </button>
              </CardHeader>
              {bundle.deferred.map((d) => (
                <div key={d.id} {...stylex.props(styles.row)} data-testid="deferred-row">
                  <div {...stylex.props(styles.grow)}>
                    <div {...stylex.props(styles.nTitle)}>{d.title}</div>
                    <div {...stylex.props(styles.dlqMeta)}>
                      {d.eventType} · deliver after {new Date(d.deliverAfter).toLocaleTimeString("en-GB", { hour: "2-digit", minute: "2-digit" })}
                    </div>
                  </div>
                  <Pill tone="outline">{d.channel}</Pill>
                  <Pill tone={d.status === "delivered" ? "positive" : d.status === "queued" ? "accent" : "default"}>
                    {d.status}
                  </Pill>
                </div>
              ))}
            </Card>
          </div>
        )}

        {isPrincipal && bundle && (
          <div data-testid="admin-policy-card">
            <Card>
              <CardHeader>
                <CardTitle>Administrator notification policy</CardTitle>
                <div {...stylex.props(styles.headerRight)}>
                  {policySaved && <span {...stylex.props(styles.savedMsg)}>Policy updated</span>}
                  <button
                    type="button"
                    {...stylex.props(styles.primaryBtn)}
                    data-testid="save-notif-policy"
                    disabled={savePolicyM.isPending || allowedChans.length === 0}
                    onClick={() => savePolicyM.mutate()}
                  >
                    {savePolicyM.isPending ? "Saving…" : "Save policy"}
                  </button>
                </div>
              </CardHeader>
              <div {...stylex.props(styles.pad)}>
                <div {...stylex.props(styles.chanGroup)}>
                  <span {...stylex.props(styles.label)}>Allowed channels:</span>
                  {ALL_CHANNELS.map((ch) => (
                    <label key={ch} {...stylex.props(styles.chanCheck)}>
                      <input
                        type="checkbox"
                        aria-label={`Allow channel ${ch}`}
                        checked={allowedChans.includes(ch)}
                        onChange={() =>
                          setAllowedChans((prev) =>
                            prev.includes(ch) ? prev.filter((x) => x !== ch) : [...prev, ch],
                          )
                        }
                      />
                      <span>{ch}</span>
                    </label>
                  ))}
                </div>
                <div {...stylex.props(styles.formGrid)}>
                  <label {...stylex.props(styles.field)}>
                    <span {...stylex.props(styles.label)}>Mandatory event types (comma-separated)</span>
                    <input
                      {...stylex.props(styles.control)}
                      aria-label="Mandatory event types"
                      value={mandatoryInput}
                      onChange={(e) => setMandatoryInput(e.target.value)}
                    />
                  </label>
                  <label {...stylex.props(styles.field)}>
                    <span {...stylex.props(styles.label)}>Urgent quiet-hours bypass events</span>
                    <input
                      {...stylex.props(styles.control)}
                      aria-label="Urgent event types"
                      value={urgentInput}
                      onChange={(e) => setUrgentInput(e.target.value)}
                    />
                  </label>
                </div>
              </div>
            </Card>
          </div>
        )}

        {isPrincipal && dlq.data && (
          <div data-testid="dlq-card">
            <Card>
              <CardHeader>
                <CardTitle>Delivery health &amp; replay</CardTitle>
                <div {...stylex.props(styles.headerRight)}>
                  {dlq.data.totalCount === 0 ? (
                    <Pill tone="positive">Healthy</Pill>
                  ) : (
                    <>
                      <Pill tone="warn">{dlq.data.totalCount} dead-lettered</Pill>
                      <button
                        type="button"
                        {...stylex.props(styles.primaryBtn)}
                        data-testid="dlq-replay-all"
                        disabled={replay.isPending}
                        onClick={() => replay.mutate({})}
                      >
                        {replay.isPending ? "Replaying…" : "Replay all"}
                      </button>
                    </>
                  )}
                </div>
              </CardHeader>
              {dlqItems.length === 0 ? (
                <div {...stylex.props(styles.dlqHealthy)}>
                  All outbound SES email and APNs/FCM push deliveries are healthy with zero dead-lettered items.
                </div>
              ) : (
                dlqItems.map((item) => (
                  <div key={`${item.channel}:${item.id}`} {...stylex.props(styles.row)} data-testid="dlq-row">
                    <div {...stylex.props(styles.grow)}>
                      <div {...stylex.props(styles.nTitle)}>{item.title}</div>
                      <div {...stylex.props(styles.dlqMeta)}>
                        {item.recipient} · {item.attempts} attempts
                      </div>
                      {item.lastError && <div {...stylex.props(styles.dlqError)}>{item.lastError}</div>}
                    </div>
                    <Pill tone={item.channel === "email" ? "outline" : "default"}>{item.channel}</Pill>
                    <button
                      type="button"
                      {...stylex.props(styles.btn)}
                      data-testid="dlq-replay-item"
                      disabled={replay.isPending}
                      onClick={() =>
                        replay.mutate({
                          channel: item.channel === "email" ? "email" : "push",
                          ids: [item.id],
                        })
                      }
                    >
                      Replay
                    </button>
                  </div>
                ))
              )}
            </Card>
          </div>
        )}
      </div>
    </div>
  );
}
