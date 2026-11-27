import * as stylex from "@stylexjs/stylex";
import { useEffect, useMemo, useRef, useState, type ChangeEvent } from "react";
import { Link } from "react-router-dom";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { Avatar } from "./Avatar";
import { Check, Plus, X } from "./icons";
import { useAuth } from "../state/AuthContext";
import { useRealtime, usePresence } from "../realtime/RealtimeProvider";
import * as collabService from "../services/collabInbox";
import {
  addComment,
  editComment,
  getComments,
  type CCollabComment,
  type CEntityLink,
  type CLinkCandidate,
} from "../services/collabInbox";
import { listPeople } from "../services/people";
import { splitKanzenUrls } from "../services/unfurl";
import { LinkPreview } from "./LinkPreview";

/** W9.4b-ii + W9.4b-iii / Issues #39 & #28 — Reusable Collab panel (§11a):
  *   - Internal comments + emojis + @mentions + click-to-edit + live presence + authorized `<LinkPreview>` URL unfurling
  *   - Authorized generic cross-entity links picker (assets, tasks, properties, vendors, documents, collections, people).
  * Internal-only — comment bodies never leave Kanzen.
  */
const EMOJIS = ["😀", "😊", "👍", "🙏", "🎉", "✨", "❤️", "🔥", "✅", "❌", "⚠️", "🥂", "💡", "📌", "📅", "💰", "🏠", "🚗", "🛒", "☕", "📞", "📷", "🙂", "🫡"];
const LINK_TYPES = ["all", "asset", "task", "property", "vendor", "document", "collection", "person"] as const;

const ago = (iso: string) => {
  const m = Math.round((Date.now() - new Date(iso).getTime()) / 60000);
  if (m < 1) return "just now";
  if (m < 60) return `${m}m`;
  const h = Math.round(m / 60);
  if (h < 24) return `${h}h`;
  return new Date(iso).toLocaleDateString("en-GB", { day: "numeric", month: "short" });
};

const routeForTarget = (targetType: string, targetId: string): string => {
  switch (targetType) {
    case "asset":
    case "vehicle":
      return `/inventory/${targetId}`;
    case "property":
      return `/properties/${targetId}`;
    case "task":
      return "/tasks";
    case "vendor":
      return "/vendors";
    case "document":
      return "/documents";
    case "collection":
      return "/collections";
    case "person":
      return "/people";
    case "product":
      return "/products";
    case "email_thread":
      return `/inbox?thread=${targetId}`;
    default:
      return "/";
  }
};

export function CollabPanel({ entityType, entityId, title = "Internal notes", helper }: {
  entityType: string;
  entityId: string;
  title?: string;
  helper?: string;
}) {
  const { token, userId } = useAuth();
  const qc = useQueryClient();
  const isChat = entityType === "chat";
  const hasLinksApi = !isChat && typeof collabService.listCollabLinks === "function";

  const commentsQ = useQuery({
    queryKey: ["collab-comments", entityType, entityId, token],
    queryFn: () => getComments(entityType, entityId, token),
  });
  const linksQ = useQuery({
    queryKey: ["collab-links", entityType, entityId, token],
    queryFn: () => collabService.listCollabLinks(entityType, entityId, token),
    enabled: hasLinksApi && Boolean(entityId),
  });
  const peopleQ = useQuery({ queryKey: ["people", token], queryFn: () => listPeople(token) });

  const mentionable = useMemo(
    () => (peopleQ.data ?? []).flatMap((p) => (p.userId ? [{ userId: p.userId, name: p.name, colour: p.colour, photoUrl: p.photoUrl ?? null }] : [])),
    [peopleQ.data],
  );
  const usersById = useMemo(() => new Map(mentionable.map((u) => [u.userId, u.name])), [mentionable]);
  // F47 — userId → identity colour & profile photo URL
  const coloursByUser = useMemo(() => new Map(mentionable.map((u) => [u.userId, u.colour ?? null])), [mentionable]);
  const photosByUser = useMemo(() => new Map(mentionable.map((u) => [u.userId, u.photoUrl ?? null])), [mentionable]);

  const [body, setBody] = useState("");
  const [mentions, setMentions] = useState<string[]>([]);
  const [editingId, setEditingId] = useState<string | null>(null);
  const [showEmoji, setShowEmoji] = useState(false);
  const [mentionPicker, setMentionPicker] = useState<{ atIdx: number; prefix: string } | null>(null);

  const [showLinkPicker, setShowLinkPicker] = useState(false);
  const [linkQuery, setLinkQuery] = useState("");
  const [linkType, setLinkType] = useState<string>("all");

  const candidatesQ = useQuery({
    queryKey: ["collab-link-targets", linkQuery, linkType, token],
    queryFn: () =>
      collabService.searchCollabLinkTargets(linkQuery, linkType === "all" ? null : linkType, token),
    enabled: showLinkPicker && typeof collabService.searchCollabLinkTargets === "function",
  });

  const taRef = useRef<HTMLTextAreaElement>(null);
  const invalidate = () => qc.invalidateQueries({ queryKey: ["collab-comments", entityType, entityId] });
  const invalidateLinks = () => qc.invalidateQueries({ queryKey: ["collab-links", entityType, entityId] });

  useRealtime((ev) => {
    if (
      (ev.eventType === "comment.created" || ev.eventType === "comment.edited") &&
      ev.subject.type === entityType &&
      ev.subject.id === entityId
    ) {
      invalidate();
    }
    if (ev.eventType === "link.created" || ev.eventType === "link.deleted") {
      invalidateLinks();
    }
  });

  const presentUsers = usePresence(entityType, entityId);

  const addM = useMutation({
    mutationFn: () => addComment(entityType, entityId, body.trim(), mentions, token),
    onSuccess: () => { setBody(""); setMentions([]); invalidate(); },
  });
  const editM = useMutation({
    mutationFn: (id: string) => editComment(id, body.trim(), mentions, token),
    onSuccess: () => { setEditingId(null); setBody(""); setMentions([]); invalidate(); },
  });
  const addLinkM = useMutation({
    mutationFn: (cand: CLinkCandidate) =>
      collabService.addCollabLink(
        { entityType, entityId, targetType: cand.targetType, targetId: cand.targetId },
        token,
      ),
    onSuccess: () => {
      setShowLinkPicker(false);
      setLinkQuery("");
      invalidateLinks();
    },
  });
  const removeLinkM = useMutation({
    mutationFn: (linkId: string) => collabService.removeCollabLink(linkId, token),
    onSuccess: () => invalidateLinks(),
  });

  const isEdit = editingId != null;
  const submit = () => { if (isEdit) editM.mutate(editingId!); else addM.mutate(); };

  const insertAtCaret = (text: string) => {
    const el = taRef.current;
    if (!el) { setBody(body + text); return; }
    const start = el.selectionStart ?? body.length;
    const end = el.selectionEnd ?? body.length;
    const next = body.slice(0, start) + text + body.slice(end);
    setBody(next);
    requestAnimationFrame(() => {
      el.focus();
      const c = start + text.length;
      el.setSelectionRange(c, c);
    });
  };

  const onBodyChange = (e: ChangeEvent<HTMLTextAreaElement>) => {
    const v = e.target.value;
    setBody(v);
    const caret = e.target.selectionStart ?? v.length;
    const before = v.slice(0, caret);
    const m = /@(\w*)$/.exec(before);
    setMentionPicker(m ? { atIdx: caret - m[0].length, prefix: m[1].toLowerCase() } : null);
  };

  const choosePerson = (p: { userId: string; name: string }) => {
    if (!mentionPicker) return;
    const before = body.slice(0, mentionPicker.atIdx);
    const after = body.slice(mentionPicker.atIdx + 1 + mentionPicker.prefix.length);
    const next = `${before}@${p.name} ${after}`;
    setBody(next);
    setMentions((m) => Array.from(new Set([...m, p.userId])));
    setMentionPicker(null);
    requestAnimationFrame(() => {
      const el = taRef.current;
      if (!el) return;
      const c = before.length + 1 + p.name.length + 1;
      el.focus();
      el.setSelectionRange(c, c);
    });
  };

  const startEdit = (c: CCollabComment) => {
    setEditingId(c.id);
    setBody(c.body);
    setMentions(c.mentions);
    requestAnimationFrame(() => taRef.current?.focus());
  };
  const cancelEdit = () => { setEditingId(null); setBody(""); setMentions([]); };

  useEffect(() => {
    if (!showEmoji && !mentionPicker && !showLinkPicker) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        setShowEmoji(false);
        setMentionPicker(null);
        setShowLinkPicker(false);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [showEmoji, mentionPicker, showLinkPicker]);

  const renderBody = (c: CCollabComment) => {
    const names = c.mentions.map((u) => usersById.get(u)).filter(Boolean) as string[];
    const out: Array<{ kind: "t"; v: string } | { kind: "m"; v: string }> = [];
    let i = 0;
    while (i < c.body.length) {
      const at = c.body.indexOf("@", i);
      if (at < 0) { out.push({ kind: "t", v: c.body.slice(i) }); break; }
      if (at > i) out.push({ kind: "t", v: c.body.slice(i, at) });
      const match = names.find((n) => c.body.slice(at + 1, at + 1 + n.length) === n);
      if (match) { out.push({ kind: "m", v: match }); i = at + 1 + match.length; }
      else { out.push({ kind: "t", v: "@" }); i = at + 1; }
    }
    return out.map((p, k) => {
      if (p.kind === "m") {
        return <span key={k} {...stylex.props(styles.mention)}>@{p.v}</span>;
      }
      const segs = splitKanzenUrls(p.v);
      if (segs.length === 1 && segs[0].kind === "text") {
        return <span key={k}>{p.v}</span>;
      }
      return (
        <span key={k}>
          {segs.map((s, si) =>
            s.kind === "url" ? <LinkPreview key={`${k}-${si}`} url={s.url} /> : <span key={`${k}-${si}`}>{s.value}</span>,
          )}
        </span>
      );
    });
  };

  const filtered = mentionPicker
    ? mentionable.filter((m) => m.name.toLowerCase().startsWith(mentionPicker.prefix)).slice(0, 6)
    : [];

  const linkedItems: CEntityLink[] = linksQ.data ?? [];
  const linkedKeySet = new Set(linkedItems.map((l) => `${l.targetType}:${l.targetId}`));
  const candidateItems = (candidatesQ.data ?? []).filter(
    (c) => !(c.targetType === entityType && c.targetId === entityId) && !linkedKeySet.has(`${c.targetType}:${c.targetId}`),
  );

  return (
    <section {...stylex.props(styles.surface)} aria-label={title} data-testid="collab-panel">
      <div {...stylex.props(styles.head)}>
        <span>{title}</span>
        <div {...stylex.props(styles.headRight)}>
          {presentUsers.length > 0 && (
            <span {...stylex.props(styles.presence)} data-testid="presence" title={`${presentUsers.length} also viewing`}>
              {presentUsers.slice(0, 3).map((uid) => (
                <Avatar key={uid} name={usersById.get(uid) ?? "Someone"} photoUrl={photosByUser.get(uid) ?? null} size={18} colour={coloursByUser.get(uid) ?? null} />
              ))}
              <span {...stylex.props(styles.presenceLabel)}>{presentUsers.length === 1 ? "1 here" : `${presentUsers.length} here`}</span>
            </span>
          )}
          {hasLinksApi && (
            <button
              type="button"
              {...stylex.props(styles.linkOpenBtn)}
              data-testid="collab-link-open"
              onClick={() => setShowLinkPicker((s) => !s)}
            >
              <Plus size={11} /> Link record
            </button>
          )}
        </div>
      </div>

      {hasLinksApi && linkedItems.length > 0 && (
        <div {...stylex.props(styles.linksBar)} data-testid="collab-links-bar">
          {linkedItems.map((l) => (
            <span key={l.id} {...stylex.props(styles.linkChip)} data-testid="collab-link-chip">
              <Link to={routeForTarget(l.targetType, l.targetId)} {...stylex.props(styles.linkAnchor)}>
                <span {...stylex.props(styles.linkBadge)}>{l.targetType}</span>
                <span>{l.label}</span>
              </Link>
              <button
                type="button"
                {...stylex.props(styles.linkRemoveBtn)}
                aria-label={`Unlink ${l.label}`}
                data-testid={`collab-unlink-${l.id}`}
                onClick={() => removeLinkM.mutate(l.id)}
              >
                <X size={11} />
              </button>
            </span>
          ))}
        </div>
      )}

      {hasLinksApi && showLinkPicker && (
        <div {...stylex.props(styles.linkPicker)} data-testid="collab-link-picker">
          <div {...stylex.props(styles.linkSearchRow)}>
            <input
              {...stylex.props(styles.linkInput)}
              aria-label="Search records to link"
              placeholder="Search assets, tasks, properties, vendors, documents…"
              value={linkQuery}
              onChange={(e) => setLinkQuery(e.target.value)}
            />
            <select
              {...stylex.props(styles.linkSelect)}
              aria-label="Filter link type"
              value={linkType}
              onChange={(e) => setLinkType(e.target.value)}
            >
              {LINK_TYPES.map((t) => (
                <option key={t} value={t}>{t === "all" ? "All types" : t}</option>
              ))}
            </select>
          </div>
          <div {...stylex.props(styles.linkResults)}>
            {candidateItems.length === 0 ? (
              <div {...stylex.props(styles.linkEmpty)}>No matching authorized records.</div>
            ) : (
              candidateItems.slice(0, 8).map((cand) => (
                <button
                  key={`${cand.targetType}:${cand.targetId}`}
                  type="button"
                  {...stylex.props(styles.linkOption)}
                  data-testid="collab-link-option"
                  onClick={() => addLinkM.mutate(cand)}
                >
                  <span {...stylex.props(styles.linkBadge)}>{cand.targetType}</span>
                  <span {...stylex.props(styles.linkOptionLabel)}>{cand.label}</span>
                  {cand.subtitle && <span {...stylex.props(styles.linkOptionSub)}>{cand.subtitle}</span>}
                </button>
              ))
            )}
          </div>
        </div>
      )}

      {commentsQ.data?.map((c) => {
        const isMine = c.authorId === userId;
        return (
          <div key={c.id} {...stylex.props(styles.row)} data-testid="collab-comment">
            <Avatar name={c.authorName ?? "Someone"} photoUrl={photosByUser.get(c.authorId) ?? null} size={22} colour={coloursByUser.get(c.authorId) ?? null} />
            <div {...stylex.props(styles.rowMain)}>
              <div {...stylex.props(styles.meta)}>
                <span {...stylex.props(styles.author)}>{c.authorName ?? "Someone"}</span>
                <span {...stylex.props(styles.time)}>{ago(c.createdAt)}</span>
                {c.updatedAt && <span {...stylex.props(styles.edited)} title={`Edited ${ago(c.updatedAt)}`}>· edited</span>}
                {isMine && (
                  <button type="button" {...stylex.props(styles.editLink)} data-testid="collab-edit" onClick={() => startEdit(c)}>Edit</button>
                )}
              </div>
              <div {...stylex.props(styles.body)}>{renderBody(c)}</div>
            </div>
          </div>
        );
      })}

      <div {...stylex.props(styles.composerWrap)}>
        <textarea ref={taRef} {...stylex.props(styles.textarea)} aria-label={isEdit ? "Edit note" : "Add an internal note"}
          placeholder={isEdit ? "Edit note…" : "Add an internal note — try @ for people and 😊 for emoji"}
          value={body} onChange={onBodyChange}
          onKeyDown={(e) => {
            if ((e.metaKey || e.ctrlKey) && e.key === "Enter" && body.trim()) submit();
            if (e.key === "Escape" && isEdit) cancelEdit();
          }} />
        {mentionPicker && filtered.length > 0 && (
          <div {...stylex.props(styles.popover)} role="listbox" aria-label="Mention a person" data-testid="mention-picker">
            {filtered.map((p) => (
              <button key={p.userId} type="button" role="option" {...stylex.props(styles.popoverItem)} onClick={() => choosePerson(p)}>
                <Avatar name={p.name} photoUrl={p.photoUrl} size={20} colour={p.colour} />
                <span>{p.name}</span>
              </button>
            ))}
          </div>
        )}
        {showEmoji && (
          <div {...stylex.props(styles.emojiPop)} role="dialog" aria-label="Insert emoji" data-testid="emoji-picker">
            {EMOJIS.map((e) => (
              <button key={e} type="button" {...stylex.props(styles.emojiBtn)} onClick={() => { insertAtCaret(e); setShowEmoji(false); }} aria-label={`Insert ${e}`}>{e}</button>
            ))}
          </div>
        )}
        <div {...stylex.props(styles.composerBar)}>
          <button type="button" {...stylex.props(styles.iconBtn)} aria-label="Insert emoji" data-testid="emoji-open" onClick={() => setShowEmoji((s) => !s)}>😊</button>
          <span {...stylex.props(styles.spacer)} aria-hidden="true" />
          {isEdit && (
            <button type="button" {...stylex.props(styles.ghost)} onClick={cancelEdit}><X size={12} /> Cancel</button>
          )}
          <button type="button" {...stylex.props(styles.primary)} disabled={!body.trim() || addM.isPending || editM.isPending}
            data-testid={isEdit ? "collab-save" : "collab-add"} onClick={submit}>
            <Check size={13} /> {isEdit ? "Save" : "Note"}
          </button>
        </div>
      </div>
      {(helper ?? "Notes stay inside Kanzen — they're never sent to the sender.")
        && <div {...stylex.props(styles.helper)}>{helper ?? "Notes stay inside Kanzen — they're never sent to the sender."}</div>}
    </section>
  );
}

const styles = stylex.create({
  surface: { backgroundColor: colors.note, border: `1px solid ${colors.noteLine}`, borderRadius: radius.md, padding: "14px 16px", marginTop: "4px", display: "flex", flexDirection: "column", gap: "6px" },
  head: { fontSize: "11px", letterSpacing: "0.06em", textTransform: "uppercase", color: colors.ink3, fontWeight: 700, marginBottom: "4px", display: "flex", alignItems: "center", justifyContent: "space-between", gap: "8px" },
  headRight: { display: "flex", alignItems: "center", gap: "8px" },
  presence: { display: "flex", alignItems: "center", gap: "4px" },
  presenceLabel: { fontSize: "10px", letterSpacing: "0.02em", textTransform: "none", color: colors.accent, fontWeight: 600 },
  linkOpenBtn: { display: "inline-flex", alignItems: "center", gap: "4px", padding: "3px 8px", borderRadius: radius.sm, border: `1px solid ${colors.noteLine}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "11px", fontWeight: 500, textTransform: "none", letterSpacing: "normal", fontFamily: "inherit" },
  linksBar: { display: "flex", flexWrap: "wrap", gap: "6px", marginBottom: "4px" },
  linkChip: { display: "inline-flex", alignItems: "center", gap: "5px", padding: "3px 7px 3px 8px", borderRadius: radius.pill, border: `1px solid ${colors.noteLine}`, backgroundColor: colors.bgElev, fontSize: "12px", color: colors.ink },
  linkAnchor: { display: "inline-flex", alignItems: "center", gap: "5px", color: colors.ink, textDecoration: "none", ":hover": { color: colors.accent } },
  linkBadge: { fontSize: "10px", textTransform: "uppercase", letterSpacing: "0.04em", color: colors.ink3, fontWeight: 600 },
  linkRemoveBtn: { display: "inline-grid", placeItems: "center", border: 0, backgroundColor: "transparent", color: colors.ink3, cursor: "pointer", padding: 0 },
  linkPicker: { border: `1px solid ${colors.noteLine}`, borderRadius: radius.sm, backgroundColor: colors.bgElev, padding: "8px", display: "flex", flexDirection: "column", gap: "6px" },
  linkSearchRow: { display: "flex", gap: "6px" },
  linkInput: { flex: 1, padding: "6px 8px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "12.5px" },
  linkSelect: { padding: "6px 8px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "12px", textTransform: "capitalize" },
  linkResults: { maxHeight: "150px", overflowY: "auto", display: "flex", flexDirection: "column", gap: "2px" },
  linkEmpty: { fontSize: "12px", color: colors.ink3, padding: "6px 4px" },
  linkOption: { display: "flex", alignItems: "center", gap: "8px", padding: "6px 8px", border: 0, borderRadius: radius.sm, backgroundColor: "transparent", color: colors.ink, fontSize: "12.5px", fontFamily: "inherit", textAlign: "left", cursor: "pointer", ":hover": { backgroundColor: colors.bgSunken } },
  linkOptionLabel: { fontWeight: 500, flex: 1, minWidth: 0, overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" },
  linkOptionSub: { fontSize: "11px", color: colors.ink3 },
  row: { display: "flex", gap: "10px", alignItems: "flex-start", padding: "6px 0" },
  rowMain: { flex: 1, minWidth: 0 },
  meta: { display: "flex", alignItems: "baseline", gap: "6px", flexWrap: "wrap" },
  author: { fontSize: "12px", fontWeight: 600, color: colors.ink },
  time: { fontSize: "11px", color: colors.ink3 },
  edited: { fontSize: "11px", color: colors.ink3, fontStyle: "italic" },
  editLink: { marginLeft: "auto", border: 0, backgroundColor: "transparent", color: colors.accent, cursor: "pointer", fontSize: "11.5px", fontWeight: 600, fontFamily: "inherit", padding: "0 2px", ":hover": { textDecoration: "underline" } },
  body: { fontSize: "13px", color: colors.ink2, lineHeight: 1.5, marginTop: "2px", whiteSpace: "pre-wrap", wordBreak: "break-word" },
  mention: { display: "inline-block", padding: "0 4px", borderRadius: radius.sm, backgroundColor: colors.accentSoft, color: colors.accent, fontWeight: 600 },
  composerWrap: { position: "relative", marginTop: "6px" },
  textarea: { width: "100%", boxSizing: "border-box", minHeight: "60px", maxHeight: "200px", padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.noteLine}`, backgroundColor: colors.bgElev, color: colors.ink, fontSize: "13px", fontFamily: "inherit", resize: "vertical", outline: "none" },
  composerBar: { display: "flex", alignItems: "center", gap: "8px", marginTop: "6px" },
  iconBtn: { display: "inline-flex", alignItems: "center", justifyContent: "center", width: "26px", height: "26px", border: `1px solid ${colors.noteLine}`, backgroundColor: colors.bgElev, color: colors.ink2, borderRadius: radius.sm, cursor: "pointer", fontSize: "14px", fontFamily: "inherit" },
  spacer: { flex: 1 },
  ghost: { display: "inline-flex", alignItems: "center", gap: "5px", padding: "6px 11px", borderRadius: radius.sm, border: `1px solid ${colors.noteLine}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "12.5px", fontFamily: "inherit" },
  primary: { display: "inline-flex", alignItems: "center", gap: "5px", padding: "6px 13px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "12.5px", fontWeight: 500, fontFamily: "inherit" },
  popover: { position: "absolute", left: 0, bottom: "100%", marginBottom: "6px", backgroundColor: colors.bgElev, border: `1px solid ${colors.line}`, borderRadius: radius.md, boxShadow: colors.shadowPop, padding: "4px", display: "flex", flexDirection: "column", minWidth: "180px", zIndex: 30 },
  popoverItem: { display: "flex", alignItems: "center", gap: "8px", padding: "6px 8px", border: 0, backgroundColor: "transparent", color: colors.ink, cursor: "pointer", fontSize: "13px", fontFamily: "inherit", borderRadius: radius.sm, textAlign: "left", ":hover": { backgroundColor: colors.bgSunken } },
  emojiPop: { position: "absolute", left: 0, bottom: "100%", marginBottom: "6px", backgroundColor: colors.bgElev, border: `1px solid ${colors.line}`, borderRadius: radius.md, boxShadow: colors.shadowPop, padding: "6px", display: "grid", gridTemplateColumns: "repeat(8, 26px)", gap: "2px", zIndex: 30 },
  emojiBtn: { width: "26px", height: "26px", display: "inline-flex", alignItems: "center", justifyContent: "center", border: 0, backgroundColor: "transparent", cursor: "pointer", fontSize: "16px", borderRadius: radius.sm, ":hover": { backgroundColor: colors.bgSunken } },
  helper: { fontSize: "11.5px", color: colors.ink3, marginTop: "6px" },
});
