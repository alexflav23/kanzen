import * as stylex from "@stylexjs/stylex";
import { useEffect, useMemo, useState, type KeyboardEvent as ReactKeyboardEvent } from "react";
import { useNavigate } from "react-router-dom";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { Card, CardHeader, CardTitle } from "../components/Card";
import { Pill } from "../components/Pill";
import { Plus } from "../components/icons";
import { useAuth } from "../state/AuthContext";
import { Loading, EmptyState, ErrorState } from "../components/states";
import * as calService from "../services/calendar";
import {
  createEvent,
  deleteEvent,
  getCalendarFeed,
  listEvents,
  updateEvent,
  type CalEvent,
  type RecurrenceScope,
} from "../services/calendar";
import { useRealtime } from "../realtime/RealtimeProvider";

const TIMEZONES = [
  "Europe/London",
  "Asia/Singapore",
  "Europe/Zurich",
  "America/New_York",
  "UTC",
] as const;

const RRULE_PRESETS: [string, string][] = [
  ["Does not repeat", ""],
  ["Daily", "FREQ=DAILY"],
  ["Weekly", "FREQ=WEEKLY"],
  ["Weekdays (Mon–Fri)", "FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR"],
  ["Monthly", "FREQ=MONTHLY"],
  ["Yearly", "FREQ=YEARLY"],
  ["Custom RRULE…", "__custom__"],
];

const styles = stylex.create({
  errorText: { color: colors.danger, fontSize: "12.5px" },
  header: { display: "flex", alignItems: "flex-end", justifyContent: "space-between", marginBottom: "20px", gap: "16px", flexWrap: "wrap" },
  eyebrow: { fontSize: "11px", letterSpacing: "0.08em", textTransform: "uppercase", color: colors.ink3, marginBottom: "8px", fontWeight: 600 },
  title: { fontSize: "30px", fontWeight: 600, letterSpacing: "-0.02em", color: colors.ink },
  desc: { color: colors.ink3, marginTop: "6px", fontSize: "14px", maxWidth: "620px" },
  filters: { display: "flex", gap: "4px", borderBottom: `1px solid ${colors.line}`, marginBottom: "24px", flexWrap: "wrap" },
  tab: { padding: "10px 14px", border: 0, background: "transparent", cursor: "pointer", fontSize: "13.5px", color: colors.ink3, borderBottom: "2px solid transparent", marginBottom: "-1px" },
  tabActive: { color: colors.ink, borderBottomColor: colors.accent, fontWeight: 500 },
  row: { display: "flex", alignItems: "center", gap: "14px", padding: "14px 18px", borderBottom: `1px solid ${colors.line}` },
  rowBtn: { width: "100%", textAlign: "left", border: 0, borderBottom: `1px solid ${colors.line}`, background: "transparent", cursor: "pointer", fontFamily: "inherit", ":hover": { backgroundColor: colors.bgSunken } },
  date: { width: "110px", flexShrink: 0, fontSize: "12.5px", color: colors.ink3, fontVariantNumeric: "tabular-nums" },
  grow: { flex: 1, minWidth: 0 },
  evTitle: { fontSize: "14px", fontWeight: 500, color: colors.ink },
  ro: { fontSize: "11px", color: colors.ink3, marginTop: "2px" },
  btn: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "8px 14px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px", flexShrink: 0 },
  ghostBtn: { display: "inline-flex", alignItems: "center", padding: "8px 14px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "13px", flexShrink: 0, fontFamily: "inherit" },
  overlay: { position: "fixed", inset: 0, backgroundColor: "rgba(0,0,0,0.4)", display: "grid", placeItems: "center", zIndex: 50, animationName: stylex.keyframes({ from: { opacity: 0 }, to: { opacity: 1 } }), animationDuration: "120ms" },
  modal: { width: "450px", maxWidth: "92vw", maxHeight: "90vh", overflowY: "auto", backgroundColor: colors.bgElev, borderRadius: radius.lg, border: `1px solid ${colors.line}`, padding: "26px", animationName: stylex.keyframes({ from: { opacity: 0, transform: "translateY(6px) scale(0.97)" }, to: { opacity: 1, transform: "translateY(0) scale(1)" } }), animationDuration: "160ms", animationTimingFunction: "ease-out" },
  modalTitle: { fontSize: "18px", fontWeight: 600, marginBottom: "18px", color: colors.ink },
  feedUrl: { fontFamily: "monospace", fontSize: "12px", color: colors.ink2, backgroundColor: colors.bgSunken, border: `1px solid ${colors.line}`, borderRadius: radius.sm, padding: "10px 12px", margin: "14px 0", wordBreak: "break-all", userSelect: "all" },
  field: { display: "block", marginBottom: "12px" },
  checkField: { display: "inline-flex", alignItems: "center", gap: "8px", marginBottom: "12px", fontSize: "13px", color: colors.ink2, cursor: "pointer" },
  twoCol: { display: "grid", gridTemplateColumns: "1fr 1fr", gap: "10px" },
  label: { display: "block", fontSize: "12px", color: colors.ink3, marginBottom: "5px" },
  control: { width: "100%", padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13.5px", boxSizing: "border-box" },
  actions: { display: "flex", alignItems: "center", justifyContent: "flex-end", gap: "10px", marginTop: "20px", flexWrap: "wrap" },
  spacer: { flex: 1 },
  ghost: { padding: "8px 16px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "13px", fontFamily: "inherit" },
  primary: { padding: "8px 16px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px", fontFamily: "inherit" },
  danger: { padding: "8px 16px", borderRadius: radius.sm, border: `1px solid ${colors.dangerSoft}`, backgroundColor: colors.dangerSoft, color: colors.danger, cursor: "pointer", fontSize: "13px", fontWeight: 500, fontFamily: "inherit" },
  confirmText: { fontSize: "13px", color: colors.ink2 },
  scopeBox: { marginTop: "14px", padding: "10px 12px", borderRadius: radius.sm, border: `1px solid ${colors.lineStrong}`, backgroundColor: colors.bgSunken, display: "flex", flexDirection: "column", gap: "8px" },
  scopeTitle: { fontSize: "11.5px", fontWeight: 600, color: colors.ink2, textTransform: "uppercase", letterSpacing: "0.04em" },
  scopeRow: { display: "flex", gap: "6px", flexWrap: "wrap" },
  scopeChip: { padding: "5px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, fontSize: "12px", cursor: "pointer" },
  scopeChipOn: { backgroundColor: colors.accent, color: colors.accentInk, borderColor: colors.accent },
  rescheduleBar: { marginTop: "14px", padding: "10px 12px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, display: "flex", flexDirection: "column", gap: "8px" },
  rescheduleBtns: { display: "flex", gap: "6px", flexWrap: "wrap" },
  miniBtn: { padding: "4px 9px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, fontSize: "11.5px", cursor: "pointer", fontFamily: "inherit" },
  headRight: { display: "flex", alignItems: "center", gap: "10px", flexWrap: "wrap" },
  seg: { display: "inline-flex", gap: "2px", padding: "3px", borderRadius: radius.md, backgroundColor: colors.bgSunken },
  segBtn: { padding: "5px 12px", borderRadius: radius.sm, border: 0, background: "transparent", color: colors.ink3, cursor: "pointer", fontSize: "12.5px", fontWeight: 500 },
  segBtnOn: { backgroundColor: colors.bgElev, color: colors.ink, boxShadow: "0 1px 2px rgba(0,0,0,0.08)" },
  navRow: { display: "flex", alignItems: "center", gap: "12px", marginBottom: "14px" },
  navBtn: { width: "30px", height: "30px", display: "grid", placeItems: "center", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "15px", lineHeight: 1 },
  todayBtn: { padding: "6px 12px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "12.5px" },
  monthLabel: { fontSize: "15px", fontWeight: 600, color: colors.ink, minWidth: "160px" },
  weekHead: { display: "grid", gridTemplateColumns: "repeat(7, 1fr)", borderBottom: `1px solid ${colors.line}` },
  weekHeadCell: { padding: "8px 10px", fontSize: "11px", letterSpacing: "0.04em", textTransform: "uppercase", color: colors.ink3, fontWeight: 600 },
  grid: { display: "grid", gridTemplateColumns: "repeat(7, 1fr)" },
  cellBox: { position: "relative", minHeight: "104px", borderRight: `1px solid ${colors.line}`, borderBottom: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, overflow: "hidden" },
  cellOut: { backgroundColor: colors.bgSunken },
  cellToday: { boxShadow: `inset 0 0 0 2px ${colors.accent}` },
  cellAdd: { position: "absolute", inset: 0, width: "100%", height: "100%", border: 0, background: "transparent", cursor: "pointer", padding: 0 },
  cellContent: { position: "relative", zIndex: 1, pointerEvents: "none", display: "flex", flexDirection: "column", gap: "3px", padding: "6px 7px", height: "100%", boxSizing: "border-box" },
  dayNum: { fontSize: "12px", color: colors.ink3, fontVariantNumeric: "tabular-nums" },
  dayNumToday: { color: colors.accent, fontWeight: 700 },
  chip: (bg: string, fg: string) => ({ fontSize: "11px", lineHeight: 1.25, padding: "2px 6px", borderRadius: "5px", backgroundColor: bg, color: fg, whiteSpace: "nowrap", overflow: "hidden", textOverflow: "ellipsis" }),
  chipBtn: { pointerEvents: "auto", display: "block", width: "100%", textAlign: "left", border: 0, margin: 0, fontFamily: "inherit", cursor: "pointer" },
  more: { pointerEvents: "auto", display: "block", textAlign: "left", border: 0, background: "transparent", fontSize: "10.5px", color: colors.ink3, paddingLeft: "2px", cursor: "pointer" },
  dl: { display: "grid", gridTemplateColumns: "1fr 1fr", gap: "14px 18px" },
  dt: { fontSize: "12px", color: colors.ink3, marginBottom: "4px" },
  dd: { fontSize: "14px", color: colors.ink, fontVariantNumeric: "tabular-nums" },
  note: { marginTop: "16px", fontSize: "12.5px", color: colors.ink3, backgroundColor: colors.bgSunken, borderRadius: radius.sm, padding: "10px 12px", lineHeight: 1.4 },
  tgHead: (cols: number) => ({ display: "grid", gridTemplateColumns: `56px repeat(${cols}, 1fr)`, borderBottom: `1px solid ${colors.line}` }),
  tgGutterCell: { padding: "8px 6px" },
  tgDayHead: { padding: "8px 10px", fontSize: "12px", color: colors.ink3, borderLeft: `1px solid ${colors.line}`, textTransform: "uppercase", letterSpacing: "0.03em" },
  tgDayHeadToday: { color: colors.accent, fontWeight: 700 },
  tgDayNum: { fontVariantNumeric: "tabular-nums" },
  tgAllDayLabel: { fontSize: "10px", color: colors.ink4, textTransform: "uppercase", letterSpacing: "0.06em", display: "flex", alignItems: "center" },
  tgAllDayCell: { padding: "5px 6px", borderLeft: `1px solid ${colors.line}`, display: "flex", flexDirection: "column", gap: "3px", minHeight: "26px" },
  tgBody: (cols: number) => ({ display: "grid", gridTemplateColumns: `56px repeat(${cols}, 1fr)`, maxHeight: "620px", overflowY: "auto" }),
  tgGutter: { display: "flex", flexDirection: "column" },
  tgHourLabel: { height: "48px", fontSize: "11px", color: colors.ink3, textAlign: "right", paddingRight: "8px", paddingTop: "2px", fontVariantNumeric: "tabular-nums", boxSizing: "border-box" },
  tgDayCol: { position: "relative", borderLeft: `1px solid ${colors.line}` },
  tgSlot: { display: "block", width: "100%", height: "48px", borderTop: `1px solid ${colors.line}`, border: 0, borderTopWidth: "1px", borderTopStyle: "solid", borderTopColor: colors.line, background: "transparent", cursor: "pointer", boxSizing: "border-box" },
  tgEvent: (top: number, height: number, bg: string, fg: string) => ({
    position: "absolute", left: "3px", right: "3px", top: `${top}px`, height: `${height}px`,
    backgroundColor: bg, color: fg, borderRadius: "6px", padding: "3px 7px", fontSize: "11px", lineHeight: 1.3,
    overflow: "hidden", boxShadow: "0 1px 2px rgba(0,0,0,0.10)",
    border: 0, textAlign: "left", fontFamily: "inherit", cursor: "pointer",
  }),
  tgEventTime: { fontWeight: 600, fontVariantNumeric: "tabular-nums" },
});

const chipColors = (c: string): [string, string] => {
  const bg = c === "maintenance" ? colors.warnSoft : c === "task" ? colors.bgSunken : c === "delivery" ? colors.infoSoft : colors.accentSoft;
  return [bg, colors.ink];
};

const iso = (d: Date) => d.toISOString().slice(0, 10);
const fmtDate = (s: string | null) => (s ? new Date(`${s}T00:00:00`).toLocaleDateString("en-GB", { weekday: "short", day: "numeric", month: "short" }) : "—");
const catTone = (c: string): "default" | "accent" | "warn" => (c === "maintenance" ? "warn" : c === "task" ? "default" : "accent");
const pad = (n: number) => String(n).padStart(2, "0");
const ymd = (d: Date) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
const addDays = (d: Date, n: number) => { const r = new Date(d); r.setDate(r.getDate() + n); return r; };
const shiftYmd = (dateStr: string, deltaDays: number): string => {
  const [y, m, d] = dateStr.split("-").map(Number);
  const dt = new Date(y, (m || 1) - 1, (d || 1) + deltaDays);
  return ymd(dt);
};
const startOfWeekMon = (d: Date) => addDays(d, -((d.getDay() + 6) % 7));
const WEEKDAYS = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"];
type View = "month" | "week" | "day" | "agenda";

const START_HOUR = 7, END_HOUR = 22, HOUR_H = 48;
const HOURS = Array.from({ length: END_HOUR - START_HOUR }, (_, i) => START_HOUR + i);
const parseMin = (t: string) => { const [h, m] = t.split(":").map(Number); return h * 60 + (m || 0); };
const minToHm = (mins: number): string => {
  const clamped = Math.max(0, Math.min(23 * 60 + 59, mins));
  return `${pad(Math.floor(clamped / 60))}:${pad(clamped % 60)}`;
};
const fmtTime = (t: string) => t.slice(0, 5);
const isRecurringEvent = (e: CalEvent): boolean => Boolean(e.rrule || e.recurrenceMasterId);

const CATS: [string, string | null][] = [["All", null], ["Delivery", "delivery"], ["Maintenance", "maintenance"], ["Booking", "booking"], ["Tasks", "task"]];
const NEW_CATS = ["manual", "delivery", "booking", "maintenance"];

function performReschedule(
  token: string | null,
  event: CalEvent,
  next: { on: string; startTime: string | null; endTime: string | null; scope?: RecurrenceScope },
): Promise<unknown> {
  const occurrenceAt = event.occurrenceAt ?? event.startOn ?? null;
  let hasRescheduleEndpoint = false;
  try {
    hasRescheduleEndpoint = typeof (calService as Record<string, unknown>).rescheduleEvent === "function";
  } catch {
    hasRescheduleEndpoint = false;
  }
  if (hasRescheduleEndpoint) {
    return calService.rescheduleEvent(token, event.id, {
      on: next.on,
      startTime: next.startTime,
      endTime: next.endTime,
      allDay: next.startTime == null,
      timeZone: event.timeZone ?? event.timezone,
      scope: next.scope,
      occurrenceAt,
    });
  }
  return updateEvent(
    token,
    event.id,
    {
      title: event.title,
      on: next.on,
      category: event.category,
      startTime: next.startTime,
      endTime: next.endTime,
      ...(next.scope ? { scope: next.scope, occurrenceAt } : {}),
    },
    next.scope ? { scope: next.scope, occurrenceAt } : undefined,
  );
}

function ScopeSelector({ scope, onChange }: { scope: RecurrenceScope; onChange: (s: RecurrenceScope) => void }) {
  const options: [RecurrenceScope, string][] = [
    ["this", "This occurrence"],
    ["future", "This & future"],
    ["series", "All in series"],
  ];
  return (
    <div {...stylex.props(styles.scopeBox)} data-testid="recurrence-scope-prompt" role="radiogroup" aria-label="Recurring event scope">
      <div {...stylex.props(styles.scopeTitle)}>Apply to recurring series</div>
      <div {...stylex.props(styles.scopeRow)}>
        {options.map(([val, label]) => (
          <button
            key={val}
            type="button"
            role="radio"
            aria-checked={scope === val}
            data-testid={`scope-${val}`}
            {...stylex.props(styles.scopeChip, scope === val && styles.scopeChipOn)}
            onClick={() => onChange(val)}
          >
            {label}
          </button>
        ))}
      </div>
    </div>
  );
}

function NewEventModal({ token, date, time, onClose }: { token: string | null; date?: string; time?: string; onClose: () => void }) {
  const qc = useQueryClient();
  const [title, setTitle] = useState("");
  const [on, setOn] = useState(date ?? iso(new Date()));
  const [category, setCategory] = useState("manual");
  const [startTime, setStartTime] = useState(time ?? "");
  const [endTime, setEndTime] = useState("");
  const [allDayToggled, setAllDayToggled] = useState(false);
  const [timeZone, setTimeZone] = useState("");
  const [rrulePreset, setRrulePreset] = useState("");
  const [customRRule, setCustomRRule] = useState("FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,TH");
  const [errMsg, setErrMsg] = useState<string | null>(null);

  const effectiveRRule = rrulePreset === "__custom__" ? customRRule.trim() : rrulePreset;

  const mutation = useMutation({
    mutationFn: () => {
      setErrMsg(null);
      const isTimed = Boolean(startTime) && !allDayToggled;
      return createEvent(token, {
        title: title.trim(),
        on,
        category,
        propertyId: null,
        ...(isTimed ? { startTime, endTime: endTime || null } : {}),
        ...(allDayToggled ? { allDay: true } : {}),
        ...(timeZone ? { timeZone } : {}),
        ...(effectiveRRule ? { rrule: effectiveRRule } : {}),
      });
    },
    onSuccess: () => { qc.invalidateQueries({ queryKey: ["calendar"] }); onClose(); },
    onError: (err: unknown) => {
      setErrMsg(err instanceof Error ? err.message : "Couldn't create the event.");
    },
  });
  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" onClick={onClose}>
      <form {...stylex.props(styles.modal)} data-testid="new-event" onClick={(e) => e.stopPropagation()}
            onSubmit={(e) => { e.preventDefault(); if (title.trim()) mutation.mutate(); }}>
        <div {...stylex.props(styles.modalTitle)}>New event</div>
        <label {...stylex.props(styles.field)}><span {...stylex.props(styles.label)}>Title</span>
          <input {...stylex.props(styles.control)} aria-label="Title" value={title} onChange={(e) => setTitle(e.target.value)} placeholder="e.g. Window cleaners" autoFocus /></label>
        <div {...stylex.props(styles.field, styles.twoCol)}>
          <label><span {...stylex.props(styles.label)}>Date</span>
            <input {...stylex.props(styles.control)} aria-label="Date" type="date" value={on} onChange={(e) => setOn(e.target.value)} /></label>
          <label><span {...stylex.props(styles.label)}>Timezone</span>
            <select {...stylex.props(styles.control)} aria-label="Timezone" value={timeZone} onChange={(e) => setTimeZone(e.target.value)}>
              <option value="">Europe/London (default)</option>
              {TIMEZONES.map((tz) => <option key={tz} value={tz}>{tz}</option>)}
            </select></label>
        </div>
        <label {...stylex.props(styles.checkField)}>
          <input
            type="checkbox"
            aria-label="All-day event"
            checked={allDayToggled}
            onChange={(e) => {
              setAllDayToggled(e.target.checked);
              if (e.target.checked) { setStartTime(""); setEndTime(""); }
            }}
          />
          <span>All-day event (fixed calendar date across timezones)</span>
        </label>
        {!allDayToggled && (
          <div {...stylex.props(styles.field, styles.twoCol)}>
            <label><span {...stylex.props(styles.label)}>Start time</span>
              <input {...stylex.props(styles.control)} aria-label="Start time" type="time" value={startTime} onChange={(e) => setStartTime(e.target.value)} /></label>
            <label><span {...stylex.props(styles.label)}>End time</span>
              <input {...stylex.props(styles.control)} aria-label="End time" type="time" value={endTime} onChange={(e) => setEndTime(e.target.value)} /></label>
          </div>
        )}
        <div {...stylex.props(styles.field, styles.twoCol)}>
          <label><span {...stylex.props(styles.label)}>Category</span>
            <select {...stylex.props(styles.control)} aria-label="Category" value={category} onChange={(e) => setCategory(e.target.value)}>
              {NEW_CATS.map((c) => <option key={c} value={c}>{c}</option>)}
            </select></label>
          <label><span {...stylex.props(styles.label)}>Repeat (RFC 5545)</span>
            <select {...stylex.props(styles.control)} aria-label="Repeat" value={rrulePreset} onChange={(e) => setRrulePreset(e.target.value)}>
              {RRULE_PRESETS.map(([lbl, val]) => <option key={lbl} value={val}>{lbl}</option>)}
            </select></label>
        </div>
        {rrulePreset === "__custom__" && (
          <label {...stylex.props(styles.field)}><span {...stylex.props(styles.label)}>Custom RRULE</span>
            <input {...stylex.props(styles.control)} aria-label="Custom RRULE" value={customRRule} onChange={(e) => setCustomRRule(e.target.value)} placeholder="FREQ=MONTHLY;BYDAY=1MO" /></label>
        )}
        {(mutation.isError || errMsg) && (
          <div {...stylex.props(styles.errorText)} role="alert">{errMsg ?? "Couldn't create the event."}</div>
        )}
        <div {...stylex.props(styles.actions)}>
          <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>Cancel</button>
          <button type="submit" {...stylex.props(styles.primary)} disabled={mutation.isPending || !title.trim()}>
            {mutation.isPending ? "Adding…" : "Add event"}
          </button>
        </div>
      </form>
    </div>
  );
}

function SubscribeModal({ token, onClose }: { token: string | null; onClose: () => void }) {
  const feedQ = useQuery({ queryKey: ["calendar-feed", token], queryFn: () => getCalendarFeed(token) });
  const [copied, setCopied] = useState(false);
  const copy = async () => {
    if (!feedQ.data) return;
    await navigator.clipboard?.writeText(feedQ.data.httpUrl).catch(() => {});
    setCopied(true);
    setTimeout(() => setCopied(false), 1800);
  };
  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" aria-label="Subscribe to calendar" onClick={onClose}>
      <div {...stylex.props(styles.modal)} data-testid="subscribe-modal" onClick={(e) => e.stopPropagation()}>
        <div {...stylex.props(styles.modalTitle)}>Subscribe to this calendar</div>
        <p {...stylex.props(styles.desc)}>
          A live, read-only iCal feed including RFC 5545 recurring series, exceptions, and IANA timezones. The link is private to you; treat it like a password.
        </p>
        {feedQ.isPending ? <Loading /> : feedQ.isError ? <ErrorState error={feedQ.error} /> : (
          <>
            <div {...stylex.props(styles.feedUrl)} data-testid="feed-url">{feedQ.data.httpUrl}</div>
            <div {...stylex.props(styles.actions)}>
              <a {...stylex.props(styles.ghost)} href={feedQ.data.webcalUrl} data-testid="feed-webcal">Add to Apple Calendar</a>
              <button type="button" {...stylex.props(styles.primary)} onClick={copy} data-testid="feed-copy">
                {copied ? "Copied ✓" : "Copy link"}
              </button>
            </div>
          </>
        )}
      </div>
    </div>
  );
}

const sourceHome = (s: string): { label: string; route: string } | null =>
  s === "task" ? { label: "Tasks", route: "/tasks" }
  : s === "maintenance" ? { label: "Maintenance", route: "/maintenance" }
  : s === "leave" ? { label: "People", route: "/people" }
  : null;

function EventDetailModal({ event, onClose }: { event: CalEvent; onClose: () => void }) {
  const { token } = useAuth();
  const navigate = useNavigate();
  const qc = useQueryClient();
  const [mode, setMode] = useState<"view" | "edit">("view");
  const [confirmingDelete, setConfirmingDelete] = useState(false);
  const recurring = isRecurringEvent(event);
  const [scope, setScope] = useState<RecurrenceScope>(recurring ? "this" : "series");
  const home = sourceHome(event.source);

  const [title, setTitle] = useState(event.title);
  const [on, setOn] = useState(event.startOn ?? iso(new Date()));
  const [category, setCategory] = useState(event.category);
  const [startTime, setStartTime] = useState(event.startTime ? event.startTime.slice(0, 5) : "");
  const [endTime, setEndTime] = useState(event.endTime ? event.endTime.slice(0, 5) : "");
  const [timeZone, setTimeZone] = useState(event.timeZone ?? event.timezone ?? "");
  const [rruleText, setRruleText] = useState(event.rrule ?? "");

  const occurrenceAt = event.occurrenceAt ?? event.startOn ?? null;

  const editM = useMutation({
    mutationFn: () => {
      const payload = {
        title: title.trim(),
        on,
        category,
        startTime: startTime || null,
        endTime: startTime ? (endTime || null) : null,
        ...(timeZone ? { timeZone } : {}),
        ...(rruleText !== (event.rrule ?? "") ? { rrule: rruleText.trim() || null, clearRRule: !rruleText.trim() } : {}),
        ...(recurring ? { scope, occurrenceAt } : {}),
      };
      return recurring
        ? updateEvent(token, event.id, payload, { scope, occurrenceAt })
        : updateEvent(token, event.id, payload);
    },
    onSuccess: () => { qc.invalidateQueries({ queryKey: ["calendar"] }); onClose(); },
  });

  const delM = useMutation({
    mutationFn: () =>
      recurring
        ? deleteEvent(token, event.id, { scope, occurrenceAt })
        : deleteEvent(token, event.id),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ["calendar"] }); onClose(); },
  });

  const nudgeM = useMutation({
    mutationFn: (delta: { days?: number; startMins?: number; durationMins?: number }) => {
      const baseDate = event.startOn ?? iso(new Date());
      const nextDate = delta.days ? shiftYmd(baseDate, delta.days) : baseDate;
      if (!event.startTime && !delta.startMins && !delta.durationMins) {
        return performReschedule(token, event, {
          on: nextDate,
          startTime: null,
          endTime: null,
          scope: recurring ? scope : undefined,
        });
      }
      const curStart = event.startTime ? parseMin(event.startTime) : 9 * 60;
      const curEnd = event.endTime ? parseMin(event.endTime) : curStart + 60;
      const dur = Math.max(15, curEnd - curStart + (delta.durationMins ?? 0));
      const nextStart = Math.max(0, Math.min(23 * 60 + 30, curStart + (delta.startMins ?? 0)));
      const nextEnd = Math.min(23 * 60 + 59, nextStart + dur);
      return performReschedule(token, event, {
        on: nextDate,
        startTime: minToHm(nextStart),
        endTime: minToHm(nextEnd),
        scope: recurring ? scope : undefined,
      });
    },
    onSuccess: () => { qc.invalidateQueries({ queryKey: ["calendar"] }); onClose(); },
  });

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => { if (e.key === "Escape") onClose(); };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [onClose]);

  const time = event.startTime ? `${fmtTime(event.startTime)}${event.endTime ? `–${fmtTime(event.endTime)}` : ""}` : "All day";
  const isEdit = mode === "edit" && !event.readOnly;
  const effectiveTz = event.timeZone ?? event.timezone ?? "Europe/London";

  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" aria-label="Event detail" onClick={onClose}>
      <div {...stylex.props(styles.modal)} data-testid="event-detail" onClick={(e) => e.stopPropagation()}>
        <div {...stylex.props(styles.modalTitle)}>{isEdit ? "Edit event" : event.title}</div>

        {!isEdit && (
          <dl {...stylex.props(styles.dl)}>
            <div><dt {...stylex.props(styles.dt)}>Date</dt><dd {...stylex.props(styles.dd)}>{fmtDate(event.startOn)}</dd></div>
            <div><dt {...stylex.props(styles.dt)}>Time</dt><dd {...stylex.props(styles.dd)}>{time}</dd></div>
            <div><dt {...stylex.props(styles.dt)}>Category</dt><dd><Pill tone={catTone(event.category)}>{event.category}</Pill></dd></div>
            <div><dt {...stylex.props(styles.dt)}>Timezone</dt><dd {...stylex.props(styles.dd)}>{event.allDay || !event.startTime ? "All-day (local date)" : effectiveTz}</dd></div>
            {event.rrule && (
              <div><dt {...stylex.props(styles.dt)}>Recurrence</dt><dd {...stylex.props(styles.dd)} data-testid="event-rrule">{event.rrule}</dd></div>
            )}
          </dl>
        )}

        {isEdit && (
          <form onSubmit={(e) => { e.preventDefault(); if (title.trim()) editM.mutate(); }}>
            <label {...stylex.props(styles.field)}><span {...stylex.props(styles.label)}>Title</span>
              <input {...stylex.props(styles.control)} aria-label="Title" value={title} onChange={(e) => setTitle(e.target.value)} autoFocus /></label>
            <div {...stylex.props(styles.field, styles.twoCol)}>
              <label><span {...stylex.props(styles.label)}>Date</span>
                <input {...stylex.props(styles.control)} aria-label="Date" type="date" value={on} onChange={(e) => setOn(e.target.value)} /></label>
              <label><span {...stylex.props(styles.label)}>Timezone</span>
                <select {...stylex.props(styles.control)} aria-label="Timezone" value={timeZone} onChange={(e) => setTimeZone(e.target.value)}>
                  <option value="">{effectiveTz}</option>
                  {TIMEZONES.map((tz) => <option key={tz} value={tz}>{tz}</option>)}
                </select></label>
            </div>
            <div {...stylex.props(styles.field, styles.twoCol)}>
              <label><span {...stylex.props(styles.label)}>Start time</span>
                <input {...stylex.props(styles.control)} aria-label="Start time" type="time" value={startTime} onChange={(e) => setStartTime(e.target.value)} /></label>
              <label><span {...stylex.props(styles.label)}>End time</span>
                <input {...stylex.props(styles.control)} aria-label="End time" type="time" value={endTime} onChange={(e) => setEndTime(e.target.value)} /></label>
            </div>
            <div {...stylex.props(styles.field, styles.twoCol)}>
              <label><span {...stylex.props(styles.label)}>Category</span>
                <select {...stylex.props(styles.control)} aria-label="Category" value={category} onChange={(e) => setCategory(e.target.value)}>
                  {NEW_CATS.map((c) => <option key={c} value={c}>{c}</option>)}
                </select></label>
              <label><span {...stylex.props(styles.label)}>RRULE (optional)</span>
                <input {...stylex.props(styles.control)} aria-label="RRULE" value={rruleText} onChange={(e) => setRruleText(e.target.value)} placeholder="FREQ=WEEKLY" /></label>
            </div>
            {editM.isError && <div {...stylex.props(styles.errorText)} role="alert">Couldn't save the changes.</div>}
            <input type="submit" hidden />
          </form>
        )}

        {!event.readOnly && recurring && (
          <ScopeSelector scope={scope} onChange={setScope} />
        )}

        {!event.readOnly && !isEdit && !confirmingDelete && (
          <div {...stylex.props(styles.rescheduleBar)} data-testid="event-reschedule-bar">
            <span {...stylex.props(styles.scopeTitle)}>Quick reschedule &amp; resize (keyboard accessible)</span>
            <div {...stylex.props(styles.rescheduleBtns)}>
              <button type="button" {...stylex.props(styles.miniBtn)} aria-label="Move to previous day" onClick={() => nudgeM.mutate({ days: -1 })}>−1 day</button>
              <button type="button" {...stylex.props(styles.miniBtn)} aria-label="Move to next day" onClick={() => nudgeM.mutate({ days: 1 })}>+1 day</button>
              {event.startTime && (
                <>
                  <button type="button" {...stylex.props(styles.miniBtn)} aria-label="Move earlier 30 minutes" onClick={() => nudgeM.mutate({ startMins: -30 })}>−30m</button>
                  <button type="button" {...stylex.props(styles.miniBtn)} aria-label="Move later 30 minutes" onClick={() => nudgeM.mutate({ startMins: 30 })}>+30m</button>
                  <button type="button" {...stylex.props(styles.miniBtn)} aria-label="Extend duration 30 minutes" onClick={() => nudgeM.mutate({ durationMins: 30 })}>Extend +30m</button>
                </>
              )}
            </div>
          </div>
        )}

        {event.readOnly && !isEdit && (
          <div {...stylex.props(styles.note)} data-testid="event-readonly">
            Read-only overlay{home ? ` — manage it under ${home.label}` : ""}. Calendar dates for {event.source}s follow the underlying record.
          </div>
        )}
        {delM.isError && <div {...stylex.props(styles.errorText)} role="alert">Couldn't delete the event.</div>}

        <div {...stylex.props(styles.actions)}>
          {event.readOnly && home && (
            <button type="button" {...stylex.props(styles.primary)} data-testid="event-open-source"
              onClick={() => { onClose(); navigate(home.route); }}>Open in {home.label}</button>
          )}

          {!event.readOnly && !isEdit && !confirmingDelete && (<>
            <button type="button" {...stylex.props(styles.danger)} data-testid="event-delete"
              onClick={() => setConfirmingDelete(true)}>Delete</button>
            <span {...stylex.props(styles.spacer)} aria-hidden="true" />
            <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>Close</button>
            <button type="button" {...stylex.props(styles.primary)} data-testid="event-edit" onClick={() => setMode("edit")}>Edit</button>
          </>)}

          {confirmingDelete && (<>
            <span {...stylex.props(styles.confirmText)}>Delete this event?</span>
            <span {...stylex.props(styles.spacer)} aria-hidden="true" />
            <button type="button" {...stylex.props(styles.ghost)} onClick={() => setConfirmingDelete(false)} disabled={delM.isPending}>Cancel</button>
            <button type="button" {...stylex.props(styles.danger)} data-testid="event-delete-confirm"
              disabled={delM.isPending} onClick={() => delM.mutate()}>{delM.isPending ? "Deleting…" : "Delete"}</button>
          </>)}

          {isEdit && (<>
            <span {...stylex.props(styles.spacer)} aria-hidden="true" />
            <button type="button" {...stylex.props(styles.ghost)} onClick={() => setMode("view")}>Cancel</button>
            <button type="button" {...stylex.props(styles.primary)} data-testid="event-save"
              disabled={editM.isPending || !title.trim()}
              onClick={() => editM.mutate()}>{editM.isPending ? "Saving…" : "Save"}</button>
          </>)}

          {event.readOnly && (
            <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>Close</button>
          )}
        </div>
      </div>
    </div>
  );
}

function TimeGrid({
  days,
  byDay,
  onSlot,
  onEvent,
  onKeyboardReschedule,
  onDropEvent,
}: {
  days: Date[];
  byDay: Map<string, CalEvent[]>;
  onSlot: (date: string, hour: number) => void;
  onEvent: (e: CalEvent) => void;
  onKeyboardReschedule: (e: CalEvent, ke: ReactKeyboardEvent) => void;
  onDropEvent: (eventId: string, targetDate: string, targetHour?: number) => void;
}) {
  const cols = days.length;
  const todayKey = ymd(new Date());
  return (
    <div data-testid="cal-timegrid">
      <div {...stylex.props(styles.tgHead(cols))}>
        <div {...stylex.props(styles.tgGutterCell)} />
        {days.map((d) => (
          <div key={ymd(d)} {...stylex.props(styles.tgDayHead, ymd(d) === todayKey && styles.tgDayHeadToday)}>
            {d.toLocaleDateString("en-GB", { weekday: "short" })} <span {...stylex.props(styles.tgDayNum)}>{d.getDate()}</span>
          </div>
        ))}
      </div>
      <div {...stylex.props(styles.tgHead(cols))}>
        <div {...stylex.props(styles.tgGutterCell, styles.tgAllDayLabel)}>all-day</div>
        {days.map((d) => {
          const allDay = (byDay.get(ymd(d)) ?? []).filter((e) => !e.startTime);
          return (
            <div key={ymd(d)} {...stylex.props(styles.tgAllDayCell)} data-testid="cal-allday">
              {allDay.map((e, idx) => {
                const [bg, fg] = chipColors(e.category);
                return (
                  <button
                    key={`${e.source}:${e.id}:${e.startOn ?? ""}:${e.occurrenceAt ?? ""}:${idx}`}
                    type="button"
                    draggable={!e.readOnly}
                    onDragStart={(de) => de.dataTransfer?.setData("text/plain", e.id)}
                    onKeyDown={(ke) => onKeyboardReschedule(e, ke)}
                    {...stylex.props(styles.chipBtn, styles.chip(bg, fg))}
                    title={e.title}
                    onClick={() => onEvent(e)}
                  >
                    {e.title}
                  </button>
                );
              })}
            </div>
          );
        })}
      </div>
      <div {...stylex.props(styles.tgBody(cols))}>
        <div {...stylex.props(styles.tgGutter)}>
          {HOURS.map((h) => <div key={h} {...stylex.props(styles.tgHourLabel)}>{pad(h)}:00</div>)}
        </div>
        {days.map((d) => {
          const key = ymd(d);
          const timed = (byDay.get(key) ?? []).filter((e) => e.startTime);
          return (
            <div key={key} {...stylex.props(styles.tgDayCol)} data-testid="cal-daycol">
              {HOURS.map((h) => (
                <button
                  key={h}
                  type="button"
                  {...stylex.props(styles.tgSlot)}
                  aria-label={`${d.toLocaleDateString("en-GB", { weekday: "long", day: "numeric", month: "long" })} ${pad(h)}:00`}
                  onDragOver={(de) => de.preventDefault()}
                  onDrop={(de) => {
                    de.preventDefault();
                    const eid = de.dataTransfer?.getData("text/plain");
                    if (eid) onDropEvent(eid, key, h);
                  }}
                  onClick={() => onSlot(key, h)}
                />
              ))}
              {timed.map((e, idx) => {
                const start = parseMin(e.startTime!);
                const end = e.endTime ? parseMin(e.endTime) : start + 60;
                const top = Math.max(0, ((start - START_HOUR * 60) / 60) * HOUR_H);
                const height = Math.max(22, ((Math.min(end, END_HOUR * 60) - start) / 60) * HOUR_H - 2);
                const [bg, fg] = chipColors(e.category);
                return (
                  <button
                    key={`${e.source}:${e.id}:${e.startOn ?? ""}:${e.startTime ?? ""}:${e.occurrenceAt ?? ""}:${idx}`}
                    type="button"
                    draggable={!e.readOnly}
                    onDragStart={(de) => de.dataTransfer?.setData("text/plain", e.id)}
                    onKeyDown={(ke) => onKeyboardReschedule(e, ke)}
                    {...stylex.props(styles.tgEvent(top, height, bg, fg))}
                    data-testid="cal-block"
                    title={`${fmtTime(e.startTime!)} ${e.title}`}
                    onClick={() => onEvent(e)}
                  >
                    <span {...stylex.props(styles.tgEventTime)}>{fmtTime(e.startTime!)}</span> {e.title}
                  </button>
                );
              })}
            </div>
          );
        })}
      </div>
    </div>
  );
}

export function Calendar() {
  const { token } = useAuth();
  const qc = useQueryClient();
  const [cat, setCat] = useState<string | null>(null);
  const [adding, setAdding] = useState(false);
  const [detail, setDetail] = useState<CalEvent | null>(null);
  const [presetDate, setPresetDate] = useState<string | undefined>(undefined);
  const [presetTime, setPresetTime] = useState<string | undefined>(undefined);
  const [view, setView] = useState<View>("month");
  const [cursor, setCursor] = useState(new Date());
  const [subscribing, setSubscribing] = useState(false);
  const today = new Date();

  const gridDays = useMemo(() => {
    if (view === "day") return [new Date(cursor)];
    if (view === "week") { const s = startOfWeekMon(cursor); return Array.from({ length: 7 }, (_, i) => addDays(s, i)); }
    const s = startOfWeekMon(new Date(cursor.getFullYear(), cursor.getMonth(), 1));
    return Array.from({ length: 42 }, (_, i) => addDays(s, i));
  }, [view, cursor]);

  const win = view === "agenda"
    ? { from: iso(addDays(today, -7)), to: iso(addDays(today, 60)) }
    : { from: ymd(gridDays[0]), to: ymd(gridDays[gridDays.length - 1]) };

  const events = useQuery({
    queryKey: ["calendar", token, win.from, win.to, cat],
    queryFn: () => listEvents(token, win.from, win.to, cat),
  });

  useRealtime((ev) => {
    if (["calendar_event", "task", "maintenance"].includes(ev.subject.type)) {
      qc.invalidateQueries({ queryKey: ["calendar"] });
    }
  });

  const byDay = useMemo(() => {
    const m = new Map<string, CalEvent[]>();
    for (const e of events.data ?? []) if (e.startOn) { const a = m.get(e.startOn) ?? []; a.push(e); m.set(e.startOn, a); }
    return m;
  }, [events.data]);

  const quickRescheduleM = useMutation({
    mutationFn: ({ ev, on, startTime, endTime }: { ev: CalEvent; on: string; startTime: string | null; endTime: string | null }) =>
      performReschedule(token, ev, {
        on,
        startTime,
        endTime,
        scope: isRecurringEvent(ev) ? "this" : undefined,
      }),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["calendar"] }),
  });

  const handleKeyboardReschedule = (e: CalEvent, ke: ReactKeyboardEvent) => {
    if (e.readOnly || !ke.altKey || !e.startOn) return;
    if (ke.key === "ArrowLeft" || ke.key === "ArrowRight") {
      ke.preventDefault();
      const nextOn = shiftYmd(e.startOn, ke.key === "ArrowLeft" ? -1 : 1);
      quickRescheduleM.mutate({ ev: e, on: nextOn, startTime: e.startTime, endTime: e.endTime });
    } else if ((ke.key === "ArrowUp" || ke.key === "ArrowDown") && e.startTime) {
      ke.preventDefault();
      const delta = ke.key === "ArrowUp" ? -30 : 30;
      const curS = parseMin(e.startTime);
      const curE = e.endTime ? parseMin(e.endTime) : curS + 60;
      const dur = Math.max(15, curE - curS);
      const nextS = Math.max(0, Math.min(23 * 60 + 30, curS + delta));
      quickRescheduleM.mutate({
        ev: e,
        on: e.startOn,
        startTime: minToHm(nextS),
        endTime: minToHm(Math.min(23 * 60 + 59, nextS + dur)),
      });
    }
  };

  const handleDropEvent = (eventId: string, targetDate: string, targetHour?: number) => {
    const found = (events.data ?? []).find((x) => x.id === eventId && !x.readOnly);
    if (!found) return;
    if (targetHour != null) {
      const dur = found.startTime && found.endTime ? Math.max(15, parseMin(found.endTime) - parseMin(found.startTime)) : 60;
      const nextS = targetHour * 60;
      quickRescheduleM.mutate({
        ev: found,
        on: targetDate,
        startTime: minToHm(nextS),
        endTime: minToHm(Math.min(23 * 60 + 59, nextS + dur)),
      });
    } else {
      quickRescheduleM.mutate({
        ev: found,
        on: targetDate,
        startTime: found.startTime,
        endTime: found.endTime,
      });
    }
  };

  const openNew = (date?: string, time?: string) => { setPresetDate(date); setPresetTime(time); setAdding(true); };
  const openDetail = (e: CalEvent) => setDetail(e);
  const shift = (dir: number) => setCursor((c) =>
    view === "day" ? addDays(c, dir) : view === "week" ? addDays(c, dir * 7) : new Date(c.getFullYear(), c.getMonth() + dir, 1));
  const label = view === "day"
    ? cursor.toLocaleDateString("en-GB", { weekday: "long", day: "numeric", month: "long" })
    : view === "week"
      ? `${gridDays[0].toLocaleDateString("en-GB", { day: "numeric", month: "short" })} – ${gridDays[6].toLocaleDateString("en-GB", { day: "numeric", month: "short" })}`
      : cursor.toLocaleDateString("en-GB", { month: "long", year: "numeric" });

  return (
    <div>
      <header {...stylex.props(styles.header)}>
        <div>
          <div {...stylex.props(styles.eyebrow)}>Operations · Calendar</div>
          <h1 {...stylex.props(styles.title)}>Calendar</h1>
          <div {...stylex.props(styles.desc)}>Deliveries, maintenance, bookings, recurring RFC 5545 schedules and due tasks. Drag or press Alt + Arrow keys on any event to reschedule.</div>
        </div>
        <div {...stylex.props(styles.headRight)}>
          <div {...stylex.props(styles.seg)} role="tablist" aria-label="Calendar view">
            {(["month", "week", "day", "agenda"] as View[]).map((v) => (
              <button key={v} type="button" role="tab" aria-selected={view === v} {...stylex.props(styles.segBtn, view === v && styles.segBtnOn)} onClick={() => setView(v)}>{v[0].toUpperCase() + v.slice(1)}</button>
            ))}
          </div>
          <button type="button" onClick={() => setSubscribing(true)} {...stylex.props(styles.ghostBtn)}>Subscribe</button>
          <button type="button" onClick={() => openNew()} {...stylex.props(styles.btn)}><Plus size={14} /> New event</button>
        </div>
      </header>

      {adding && <NewEventModal token={token} date={presetDate} time={presetTime} onClose={() => { setAdding(false); setPresetDate(undefined); setPresetTime(undefined); }} />}
      {subscribing && <SubscribeModal token={token} onClose={() => setSubscribing(false)} />}
      {detail && <EventDetailModal event={detail} onClose={() => setDetail(null)} />}

      <div {...stylex.props(styles.filters)}>
        {CATS.map(([labelTxt, value]) => (
          <button key={labelTxt} type="button" aria-pressed={cat === value} onClick={() => setCat(value)} {...stylex.props(styles.tab, cat === value && styles.tabActive)}>{labelTxt}</button>
        ))}
      </div>

      {view !== "agenda" && (
        <div {...stylex.props(styles.navRow)}>
          <button type="button" {...stylex.props(styles.navBtn)} aria-label="Previous" onClick={() => shift(-1)}>‹</button>
          <button type="button" {...stylex.props(styles.navBtn)} aria-label="Next" onClick={() => shift(1)}>›</button>
          <button type="button" {...stylex.props(styles.todayBtn)} onClick={() => setCursor(new Date())}>Today</button>
          <span {...stylex.props(styles.monthLabel)} data-testid="cal-period">{label}</span>
        </div>
      )}

      {view === "agenda" ? (
        <Card>
          <CardHeader><CardTitle>Next 60 days · {events.data?.length ?? 0}</CardTitle></CardHeader>
          {events.isPending ? <Loading /> : events.isError ? <ErrorState error={events.error} />
            : events.data.length === 0 ? <EmptyState title="Nothing scheduled">No events in this window.</EmptyState>
            : events.data.map((e, idx) => (
              <button
                key={`${e.source}:${e.id}:${e.startOn ?? ""}:${e.startTime ?? ""}:${e.occurrenceAt ?? ""}:${idx}`}
                type="button"
                {...stylex.props(styles.row, styles.rowBtn)}
                data-testid="cal-event"
                aria-label={`${e.title}, ${fmtDate(e.startOn)} — view event`}
                onKeyDown={(ke) => handleKeyboardReschedule(e, ke)}
                onClick={() => openDetail(e)}
              >
                <div {...stylex.props(styles.date)}>{fmtDate(e.startOn)}{e.startTime ? ` · ${fmtTime(e.startTime)}` : ""}</div>
                <div {...stylex.props(styles.grow)}>
                  <div {...stylex.props(styles.evTitle)}>{e.title}</div>
                  {e.readOnly && <div {...stylex.props(styles.ro)}>from {e.source} · read-only</div>}
                  {!e.readOnly && isRecurringEvent(e) && <div {...stylex.props(styles.ro)}>recurring · {e.timeZone ?? e.timezone ?? "Europe/London"}</div>}
                </div>
                <Pill tone={catTone(e.category)}>{e.category}</Pill>
              </button>
            ))}
        </Card>
      ) : view === "month" ? (
        <Card>
          {events.isError ? <ErrorState error={events.error} /> : (
            <>
              <div {...stylex.props(styles.weekHead)}>{WEEKDAYS.map((w) => <div key={w} {...stylex.props(styles.weekHeadCell)}>{w}</div>)}</div>
              <div {...stylex.props(styles.grid)} data-testid="cal-grid">
                {gridDays.map((d) => {
                  const key = ymd(d);
                  const out = d.getMonth() !== cursor.getMonth();
                  const isToday = key === ymd(today);
                  const evs = byDay.get(key) ?? [];
                  return (
                    <div
                      key={key}
                      {...stylex.props(styles.cellBox, out && styles.cellOut, isToday && styles.cellToday)}
                      onDragOver={(de) => de.preventDefault()}
                      onDrop={(de) => {
                        de.preventDefault();
                        const eid = de.dataTransfer?.getData("text/plain");
                        if (eid) handleDropEvent(eid, key);
                      }}
                    >
                      <button type="button" data-testid="cal-day" {...stylex.props(styles.cellAdd)}
                        aria-label={d.toLocaleDateString("en-GB", { weekday: "long", day: "numeric", month: "long" })}
                        onClick={() => openNew(key)} />
                      <div {...stylex.props(styles.cellContent)}>
                        <span {...stylex.props(styles.dayNum, isToday && styles.dayNumToday)}>{d.getDate()}</span>
                        {evs.slice(0, 4).map((e, idx) => {
                          const [bg, fg] = chipColors(e.category);
                          return (
                            <button
                              key={`${e.source}:${e.id}:${e.startOn ?? ""}:${e.startTime ?? ""}:${e.occurrenceAt ?? ""}:${idx}`}
                              type="button"
                              draggable={!e.readOnly}
                              onDragStart={(de) => de.dataTransfer?.setData("text/plain", e.id)}
                              onKeyDown={(ke) => handleKeyboardReschedule(e, ke)}
                              {...stylex.props(styles.chipBtn, styles.chip(bg, fg))}
                              data-testid="cal-chip"
                              title={e.title}
                              onClick={() => openDetail(e)}
                            >
                              {e.startTime ? `${fmtTime(e.startTime)} ` : ""}{e.title}
                            </button>
                          );
                        })}
                        {evs.length > 4 && <button type="button" {...stylex.props(styles.more)} onClick={() => { setCursor(d); setView("day"); }}>+{evs.length - 4} more</button>}
                      </div>
                    </div>
                  );
                })}
              </div>
            </>
          )}
        </Card>
      ) : (
        <Card>
          {events.isError ? (
            <ErrorState error={events.error} />
          ) : (
            <TimeGrid
              days={gridDays}
              byDay={byDay}
              onSlot={(date, hour) => openNew(date, `${pad(hour)}:00`)}
              onEvent={openDetail}
              onKeyboardReschedule={handleKeyboardReschedule}
              onDropEvent={handleDropEvent}
            />
          )}
        </Card>
      )}
    </div>
  );
}
