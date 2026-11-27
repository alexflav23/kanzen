import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { colors, radius } from "../styles/tokens.stylex";
import { AgentRibbon } from "./AgentRibbon";
import { Check, ChevronLeft, ChevronRight, X } from "./icons";

export const INBOX_TOUR_STORAGE_KEY = "kanzen.inbox.tour.dismissed";

const STEPS = [
  {
    title: "Role-scoped operational mailboxes",
    body: "Deliveries, Accounts, House, Vendors, and Concierge are shared operational mailboxes — each filtered server-side by your role and property scope.",
  },
  {
    title: "Constrained agent proposals — never auto-committed",
    body: "Kanzen classifies inbound mail into typed proposals with confidence and evidence. Financial and asset records always require your human confirmation and never move money.",
  },
  {
    title: "Immutable S3 originals & attachment quarantine",
    body: "Raw emails and clean attachments are preserved write-once in S3. Suspicious executables, MIME mismatches, and malware signatures are quarantined before any file can open.",
  },
  {
    title: "Internal notes, @mentions & linked records",
    body: "Collaborate privately on any thread with @mentions and link related assets, tasks, properties, vendors, or documents without ever leaking notes to external senders.",
  },
] as const;

/** Issue #39 — Clean, accessible, dismissible Guided Inbox Tour persisted in `localStorage`. */
export function InboxTour(props: {
  open?: boolean;
  onReopenChange?: (open: boolean) => void;
}) {
  const [dismissed, setDismissed] = useState<boolean>(() => {
    try {
      return localStorage.getItem(INBOX_TOUR_STORAGE_KEY) === "1";
    } catch {
      return false;
    }
  });
  const [step, setStep] = useState(0);

  const isVisible = props.open !== undefined ? props.open : !dismissed;

  const dismiss = () => {
    try {
      localStorage.setItem(INBOX_TOUR_STORAGE_KEY, "1");
    } catch {
      // ignore storage errors in restricted environments
    }
    setDismissed(true);
    props.onReopenChange?.(false);
  };

  if (!isVisible) return null;

  const cur = STEPS[step];
  const isLast = step === STEPS.length - 1;

  return (
    <section
      {...stylex.props(styles.banner)}
      aria-label="Guided inbox tour"
      data-testid="inbox-tour"
    >
      <div {...stylex.props(styles.top)}>
        <AgentRibbon>Guided Tour</AgentRibbon>
        <span {...stylex.props(styles.stepCount)} data-testid="inbox-tour-step">
          Step {step + 1} of {STEPS.length}
        </span>
        <button
          type="button"
          {...stylex.props(styles.closeBtn)}
          aria-label="Dismiss guided tour"
          data-testid="inbox-tour-dismiss"
          onClick={dismiss}
        >
          <X size={14} />
        </button>
      </div>

      <div {...stylex.props(styles.content)}>
        <div {...stylex.props(styles.main)}>
          <div {...stylex.props(styles.title)}>{cur.title}</div>
          <div {...stylex.props(styles.body)}>{cur.body}</div>
        </div>
        <div {...stylex.props(styles.controls)}>
          <button
            type="button"
            {...stylex.props(styles.navBtn)}
            disabled={step === 0}
            aria-label="Previous tour step"
            data-testid="inbox-tour-prev"
            onClick={() => setStep((s) => Math.max(0, s - 1))}
          >
            <ChevronLeft size={14} /> Back
          </button>
          {isLast ? (
            <button
              type="button"
              {...stylex.props(styles.doneBtn)}
              data-testid="inbox-tour-finish"
              onClick={dismiss}
            >
              <Check size={13} /> Got it
            </button>
          ) : (
            <button
              type="button"
              {...stylex.props(styles.doneBtn)}
              data-testid="inbox-tour-next"
              onClick={() => setStep((s) => Math.min(STEPS.length - 1, s + 1))}
            >
              Next <ChevronRight size={14} />
            </button>
          )}
        </div>
      </div>
    </section>
  );
}

const styles = stylex.create({
  banner: {
    border: `1px solid ${colors.line}`,
    borderRadius: radius.lg,
    backgroundColor: colors.bgElev,
    boxShadow: `inset 3px 0 0 ${colors.accent}`,
    padding: "14px 18px",
    marginBottom: "14px",
    display: "flex",
    flexDirection: "column",
    gap: "8px",
  },
  top: {
    display: "flex",
    alignItems: "center",
    gap: "10px",
  },
  stepCount: {
    fontSize: "11.5px",
    color: colors.ink3,
    fontVariantNumeric: "tabular-nums",
  },
  closeBtn: {
    marginLeft: "auto",
    width: "26px",
    height: "26px",
    display: "inline-grid",
    placeItems: "center",
    border: 0,
    borderRadius: radius.sm,
    backgroundColor: "transparent",
    color: colors.ink3,
    cursor: "pointer",
    ":hover": { backgroundColor: colors.bgSunken, color: colors.ink },
  },
  content: {
    display: "flex",
    alignItems: "flex-end",
    justifyContent: "space-between",
    gap: "16px",
    flexWrap: "wrap",
  },
  main: {
    flex: 1,
    minWidth: "240px",
  },
  title: {
    fontSize: "14px",
    fontWeight: 600,
    color: colors.ink,
  },
  body: {
    fontSize: "13px",
    color: colors.ink2,
    lineHeight: 1.45,
    marginTop: "3px",
  },
  controls: {
    display: "flex",
    alignItems: "center",
    gap: "8px",
    flexShrink: 0,
  },
  navBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "4px",
    padding: "6px 11px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink2,
    fontSize: "12.5px",
    fontFamily: "inherit",
    cursor: "pointer",
    ":disabled": { opacity: 0.4, cursor: "default" },
  },
  doneBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "5px",
    padding: "6px 13px",
    borderRadius: radius.sm,
    border: 0,
    backgroundColor: colors.accent,
    color: colors.accentInk,
    fontSize: "12.5px",
    fontWeight: 500,
    fontFamily: "inherit",
    cursor: "pointer",
  },
});
