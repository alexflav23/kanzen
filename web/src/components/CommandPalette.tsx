import * as stylex from "@stylexjs/stylex";
import { useCallback, useEffect, useRef, useState, type ReactNode } from "react";
import { useInRouterContext, useNavigate } from "react-router-dom";
import { colors, radius } from "../styles/tokens.stylex";
import { Pill } from "./Pill";
import { useAuth } from "../state/AuthContext";
import { search, type SearchHit } from "../services/inbox";
import {
  confirmNlProposal,
  dismissNlProposal,
  nlQuery,
  type NlAnswer,
  type NlCitation,
} from "../services/nl";
import { AgentRibbon } from "./AgentRibbon";
import { useFocusTrap } from "./useFocusTrap";

const styles = stylex.create({
  overlay: { position: "fixed", inset: 0, backgroundColor: "rgba(0,0,0,0.35)", display: "flex", justifyContent: "center", alignItems: "flex-start", paddingTop: "12vh", zIndex: 100 },
  panel: { width: "min(600px, 92vw)", backgroundColor: colors.bgElev, border: `1px solid ${colors.line}`, borderRadius: radius.lg, overflow: "hidden", boxShadow: "0 20px 60px rgba(0,0,0,0.25)" },
  input: { width: "100%", padding: "16px 18px", border: 0, borderBottom: `1px solid ${colors.line}`, fontSize: "16px", color: colors.ink, backgroundColor: colors.bgElev, outline: "none", boxSizing: "border-box" },
  list: { maxHeight: "54vh", overflowY: "auto" },
  row: { display: "flex", alignItems: "center", gap: "10px", padding: "12px 18px", borderBottom: `1px solid ${colors.line}`, cursor: "pointer" },
  hitThumb: { width: "28px", height: "28px", borderRadius: radius.sm, objectFit: "cover", flexShrink: 0, backgroundColor: colors.bgSunken, border: `1px solid ${colors.line}` },
  grow: { flex: 1, minWidth: 0 },
  title: { fontSize: "14px", fontWeight: 500, color: colors.ink },
  sub: { fontSize: "12px", color: colors.ink3 },
  hint: { padding: "16px 18px", fontSize: "13px", color: colors.ink3 },
  askRow: { display: "flex", alignItems: "center", gap: "10px", width: "100%", textAlign: "left", padding: "12px 18px", border: 0, borderBottomWidth: "1px", borderBottomStyle: "solid", borderBottomColor: colors.line, backgroundColor: "transparent", cursor: "pointer", color: colors.accent, fontSize: "14px", ":hover": { backgroundColor: colors.bgSunken } },
  kbd: { marginLeft: "auto", fontSize: "11px", color: colors.ink3, backgroundColor: colors.bgSunken, borderRadius: "4px", padding: "1px 6px" },
  answer: { padding: "14px 18px", borderBottom: `1px solid ${colors.line}`, backgroundColor: colors.bgSunken },
  answerHead: { display: "flex", alignItems: "center", gap: "8px", marginBottom: "8px", flexWrap: "wrap" },
  answerQ: { fontSize: "12px", color: colors.ink3, flex: 1, minWidth: 0 },
  answerText: { fontSize: "14.5px", color: colors.ink, lineHeight: 1.45 },
  abstainNotice: { marginTop: "8px", padding: "8px 10px", borderRadius: radius.sm, backgroundColor: colors.warnSoft, color: colors.warn, fontSize: "12.5px", lineHeight: 1.4 },
  answerItems: { listStyle: "none", margin: "10px 0 0", padding: 0, display: "flex", flexDirection: "column", gap: "4px" },
  answerItem: { display: "flex", flexDirection: "column", padding: "7px 10px", borderRadius: radius.sm, backgroundColor: colors.bgElev, border: `1px solid ${colors.line}` },
  itemTitle: { fontSize: "13.5px", fontWeight: 500, color: colors.ink },
  itemSub: { fontSize: "12px", color: colors.ink3, marginTop: "1px" },
  citationsWrap: { marginTop: "10px", display: "flex", flexDirection: "column", gap: "6px" },
  citationsLabel: { fontSize: "11px", fontWeight: 600, letterSpacing: "0.06em", textTransform: "uppercase", color: colors.ink3 },
  citationsGrid: { display: "flex", flexWrap: "wrap", gap: "6px" },
  citationChip: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "5px 10px", borderRadius: radius.sm, border: `1px solid ${colors.lineStrong}`, backgroundColor: colors.bgElev, color: colors.ink2, fontSize: "12px", cursor: "pointer", textAlign: "left", maxWidth: "100%", ":hover": { borderColor: colors.accent, color: colors.accent } },
  citationType: { fontSize: "10.5px", textTransform: "uppercase", letterSpacing: "0.05em", color: colors.ink3, fontWeight: 600 },
  citationTitle: { fontWeight: 500, overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" },
  proposalCard: { marginTop: "12px", padding: "12px 14px", borderRadius: radius.md, backgroundColor: colors.bgElev, border: `1px solid ${colors.lineStrong}`, display: "flex", flexDirection: "column", gap: "8px" },
  proposalHeader: { display: "flex", alignItems: "center", justifyContent: "space-between", gap: "8px", flexWrap: "wrap" },
  proposalSummary: { fontSize: "13.5px", fontWeight: 600, color: colors.ink },
  proposalFields: { display: "flex", flexWrap: "wrap", gap: "6px", fontSize: "12px", color: colors.ink3 },
  proposalFieldTag: { padding: "2px 8px", borderRadius: radius.sm, backgroundColor: colors.bgSunken, color: colors.ink2 },
  proposalActions: { display: "flex", alignItems: "center", gap: "8px", marginTop: "2px" },
  confirmBtn: { padding: "6px 12px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, fontSize: "12.5px", fontWeight: 600, cursor: "pointer" },
  dismissBtn: { padding: "6px 12px", borderRadius: radius.sm, border: `1px solid ${colors.lineStrong}`, backgroundColor: "transparent", color: colors.ink2, fontSize: "12.5px", fontWeight: 500, cursor: "pointer" },
  proposalOutcome: { fontSize: "12.5px", fontWeight: 500, color: colors.positive },
  proposalDismissed: { fontSize: "12.5px", color: colors.ink3 },
});

function RouterBridge({ children }: { children: (go: (route: string) => void) => ReactNode }) {
  const navigate = useNavigate();
  return <>{children((route) => navigate(route))}</>;
}

/** F28 / F32 / Issue #17 — ⌘K command palette with hybrid semantic + FTS search, role/scope-filtered
  * cited answers, transparent low-confidence abstention, and guarded NL action confirmation. */
export function CommandPalette() {
  const inRouter = useInRouterContext();
  if (inRouter) {
    return <RouterBridge>{(go) => <CommandPaletteBody onNavigate={go} />}</RouterBridge>;
  }
  return (
    <CommandPaletteBody
      onNavigate={(route) => {
        if (typeof window !== "undefined") {
          window.history.pushState({}, "", route);
        }
      }}
    />
  );
}

function CommandPaletteBody({ onNavigate }: { onNavigate: (route: string) => void }) {
  const { token, can } = useAuth();
  const [open, setOpen] = useState(false);
  const [q, setQ] = useState("");
  const [hits, setHits] = useState<SearchHit[]>([]);
  const [answer, setAnswer] = useState<NlAnswer | null>(null);
  const [asking, setAsking] = useState(false);
  const [askErr, setAskErr] = useState(false);
  const [proposalState, setProposalState] = useState<"pending" | "confirming" | "confirmed" | "dismissed" | "error">("pending");
  const [confirmedSummary, setConfirmedSummary] = useState<string | null>(null);
  const panelRef = useRef<HTMLDivElement>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const canAsk = can("search", "read") || can("*", "admin");
  const closePalette = useCallback(() => setOpen(false), []);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
        e.preventDefault();
        setOpen((o) => !o);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, []);

  useFocusTrap({ open, containerRef: panelRef, initialFocusRef: inputRef, onEscape: closePalette });

  useEffect(() => {
    if (!open) {
      setQ("");
      setHits([]);
      setAnswer(null);
      setAskErr(false);
      setProposalState("pending");
      setConfirmedSummary(null);
    }
  }, [open]);

  useEffect(() => {
    setAnswer(null);
    setAskErr(false);
    setProposalState("pending");
    setConfirmedSummary(null);
  }, [q]);

  const ask = () => {
    const prompt = q.trim();
    if (!canAsk || prompt.length < 2 || asking) return;
    setAsking(true);
    setAskErr(false);
    setProposalState("pending");
    setConfirmedSummary(null);
    nlQuery(prompt, token)
      .then((res) => setAnswer(res))
      .catch(() => setAskErr(true))
      .finally(() => setAsking(false));
  };

  const handleCitationClick = (cit: NlCitation) => {
    onNavigate(cit.route);
    setOpen(false);
  };

  const handleHitClick = (h: SearchHit) => {
    if (h.route) onNavigate(h.route);
    setOpen(false);
  };

  const handleConfirmProposal = (proposalId: string) => {
    if (proposalState !== "pending") return;
    setProposalState("confirming");
    confirmNlProposal(proposalId, token)
      .then((res) => {
        setConfirmedSummary(res.summary);
        setProposalState("confirmed");
      })
      .catch(() => setProposalState("error"));
  };

  const handleDismissProposal = (proposalId: string) => {
    if (proposalState !== "pending") return;
    dismissNlProposal(proposalId, token)
      .then(() => setProposalState("dismissed"))
      .catch(() => setProposalState("error"));
  };

  useEffect(() => {
    if (!open || q.trim().length < 2) {
      setHits([]);
      return;
    }
    const t = setTimeout(() => {
      search(token, q.trim())
        .then((r) => setHits(r.hits))
        .catch(() => setHits([]));
    }, 150);
    return () => clearTimeout(t);
  }, [q, open, token]);

  if (!open) return null;

  const citations = answer?.citations ?? [];
  const proposal = answer?.proposedAction ?? null;

  return (
    <div {...stylex.props(styles.overlay)} onClick={closePalette} data-testid="command-palette">
      <div
        ref={panelRef}
        tabIndex={-1}
        {...stylex.props(styles.panel)}
        onClick={(e) => e.stopPropagation()}
        role="dialog"
        aria-modal="true"
        aria-label="Command palette"
      >
        <input
          ref={inputRef}
          {...stylex.props(styles.input)}
          aria-label="Search"
          placeholder={canAsk ? "Search, ask a question, or propose a task…" : "Search assets, vendors, documents…"}
          value={q}
          onChange={(e) => setQ(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === "Enter") ask();
          }}
        />
        <div {...stylex.props(styles.list)}>
          {answer && (
            <div {...stylex.props(styles.answer)} data-testid="nl-answer">
              <div {...stylex.props(styles.answerHead)}>
                <AgentRibbon>Kanzen</AgentRibbon>
                <span {...stylex.props(styles.answerQ)}>“{answer.prompt}”</span>
                {answer.abstained ? (
                  <Pill tone="warn">Unverified</Pill>
                ) : (
                  <Pill tone="positive">{Math.round((answer.confidence ?? 1) * 100)}% grounded</Pill>
                )}
              </div>
              <div {...stylex.props(styles.answerText)}>{answer.answer}</div>

              {answer.abstained && (
                <div {...stylex.props(styles.abstainNotice)} data-testid="nl-abstained-notice">
                  No sufficiently grounded records in your accessible scope matched this question, so Kanzen abstained rather than guessing.
                </div>
              )}

              {answer.items.length > 0 && (
                <ul {...stylex.props(styles.answerItems)}>
                  {answer.items.map((it, i) => (
                    <li key={i} {...stylex.props(styles.answerItem)}>
                      <span {...stylex.props(styles.itemTitle)}>{it.title}</span>
                      {it.subtitle && <span {...stylex.props(styles.itemSub)}>{it.subtitle}</span>}
                    </li>
                  ))}
                </ul>
              )}

              {citations.length > 0 && (
                <div {...stylex.props(styles.citationsWrap)}>
                  <span {...stylex.props(styles.citationsLabel)}>Sources</span>
                  <div {...stylex.props(styles.citationsGrid)}>
                    {citations.map((cit) => (
                      <button
                        key={`${cit.entityType}:${cit.entityId}`}
                        type="button"
                        {...stylex.props(styles.citationChip)}
                        data-testid="nl-citation"
                        title={cit.passage}
                        onClick={() => handleCitationClick(cit)}
                      >
                        <span {...stylex.props(styles.citationType)}>{cit.entityType}</span>
                        <span {...stylex.props(styles.citationTitle)}>{cit.title}</span>
                      </button>
                    ))}
                  </div>
                </div>
              )}

              {proposal && (
                <div {...stylex.props(styles.proposalCard)} data-testid="nl-action-proposal">
                  <div {...stylex.props(styles.proposalHeader)}>
                    <span {...stylex.props(styles.proposalSummary)}>{proposal.summary}</span>
                    <Pill tone="accent">Confirmation required</Pill>
                  </div>
                  {Object.keys(proposal.fields).length > 0 && (
                    <div {...stylex.props(styles.proposalFields)}>
                      {Object.entries(proposal.fields)
                        .filter(([k]) => !k.endsWith("Id"))
                        .map(([k, v]) => (
                          <span key={k} {...stylex.props(styles.proposalFieldTag)}>
                            {k}: {v}
                          </span>
                        ))}
                    </div>
                  )}
                  {proposalState === "confirmed" ? (
                    <div {...stylex.props(styles.proposalOutcome)} data-testid="nl-proposal-confirmed">
                      Confirmed — {confirmedSummary ?? proposal.summary}
                    </div>
                  ) : proposalState === "dismissed" ? (
                    <div {...stylex.props(styles.proposalDismissed)} data-testid="nl-proposal-dismissed">
                      Proposal dismissed — no changes were made.
                    </div>
                  ) : (
                    <div {...stylex.props(styles.proposalActions)}>
                      <button
                        type="button"
                        {...stylex.props(styles.confirmBtn)}
                        data-testid="nl-confirm-action"
                        disabled={proposalState === "confirming"}
                        onClick={() => handleConfirmProposal(proposal.proposalId)}
                      >
                        {proposalState === "confirming" ? "Confirming…" : "Confirm action"}
                      </button>
                      <button
                        type="button"
                        {...stylex.props(styles.dismissBtn)}
                        data-testid="nl-dismiss-action"
                        disabled={proposalState === "confirming"}
                        onClick={() => handleDismissProposal(proposal.proposalId)}
                      >
                        Dismiss
                      </button>
                    </div>
                  )}
                </div>
              )}
            </div>
          )}

          {canAsk && q.trim().length >= 2 && !answer && (
            <button type="button" {...stylex.props(styles.askRow)} data-testid="cmdk-ask" onClick={ask}>
              {asking ? "Thinking…" : askErr ? "Couldn't answer that — try rephrasing." : `Ask Kanzen: “${q.trim()}”`}
              {!asking && !askErr && <span {...stylex.props(styles.kbd)}>↵</span>}
            </button>
          )}

          {q.trim().length < 2 ? (
            <div {...stylex.props(styles.hint)}>
              {canAsk
                ? "Search across everything you can see — or ask a question and press ↵."
                : "Type to search across everything you can see."}
            </div>
          ) : hits.length === 0 ? (
            answer ? null : (
              <div {...stylex.props(styles.hint)} data-testid="cmdk-empty">
                No matches for “{q}”.
              </div>
            )
          ) : (
            hits.map((h) => (
              <div
                key={`${h.entityType}:${h.entityId}`}
                {...stylex.props(styles.row)}
                data-testid="cmdk-result"
                onClick={() => handleHitClick(h)}
              >
                {h.thumbnailUrl && (
                  <img
                    {...stylex.props(styles.hitThumb)}
                    src={h.thumbnailUrl}
                    alt=""
                    loading="lazy"
                    data-testid="cmdk-thumb"
                  />
                )}
                <div {...stylex.props(styles.grow)}>
                  <div {...stylex.props(styles.title)}>{h.title}</div>
                  {h.subtitle && <div {...stylex.props(styles.sub)}>{h.subtitle}</div>}
                </div>
                <Pill>{h.entityType}</Pill>
              </div>
            ))
          )}
        </div>
      </div>
    </div>
  );
}
