import { z } from "zod";
import { api } from "./http";

/** W9.4b-iii / Issue #28 — Authorized Kanzen URL unfurl preview (`GET /api/unfurl?url=...`). */
export const UnfurlPreviewSchema = z.object({
  entityType: z.string(),
  entityId: z.string(),
  title: z.string(),
  subtitle: z.string().nullable().optional(),
  thumbnailUrl: z.string().nullable().optional(),
  href: z.string(),
});
export type UnfurlPreview = z.infer<typeof UnfurlPreviewSchema>;

const UUID_RE = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";

/** Matches relative or absolute Kanzen entity deep-links inside comment text. */
const KANZEN_URL_RE = new RegExp(
  `(?:https?:\\/\\/[^\\s/]+)?\\/(?:inventory\\/${UUID_RE}|tasks\\/${UUID_RE}|properties\\/${UUID_RE}|people\\/${UUID_RE}|lists\\/${UUID_RE}|vendors\\/${UUID_RE}|documents\\/${UUID_RE}|collections\\/${UUID_RE}|products\\/${UUID_RE}|calendar\\?event=${UUID_RE}|inbox\\?thread=${UUID_RE})`,
  "g",
);

export type CommentSegment =
  | { kind: "text"; value: string }
  | { kind: "url"; url: string };

/** Split plain text into alternating text and recognized Kanzen entity URL segments. */
export function splitKanzenUrls(text: string): CommentSegment[] {
  const out: CommentSegment[] = [];
  let lastIdx = 0;
  KANZEN_URL_RE.lastIndex = 0;
  let match: RegExpExecArray | null = KANZEN_URL_RE.exec(text);
  while (match !== null) {
    if (match.index > lastIdx) {
      out.push({ kind: "text", value: text.slice(lastIdx, match.index) });
    }
    out.push({ kind: "url", url: match[0] });
    lastIdx = match.index + match[0].length;
    match = KANZEN_URL_RE.exec(text);
  }
  if (lastIdx < text.length) {
    out.push({ kind: "text", value: text.slice(lastIdx) });
  }
  return out.length > 0 ? out : [{ kind: "text", value: text }];
}

export function unfurlUrl(url: string, token: string | null): Promise<UnfurlPreview> {
  return api(`/api/unfurl?url=${encodeURIComponent(url)}`, UnfurlPreviewSchema, { token });
}
