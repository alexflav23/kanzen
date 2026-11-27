import * as stylex from "@stylexjs/stylex";
import { Link, useInRouterContext } from "react-router-dom";
import { useQuery } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { useAuth } from "../state/AuthContext";
import { unfurlUrl } from "../services/unfurl";

const styles = stylex.create({
  skeleton: {
    display: "inline-flex",
    alignItems: "center",
    gap: "8px",
    padding: "4px 10px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink3,
    fontSize: "12px",
    verticalAlign: "middle",
  },
  chip: {
    display: "inline-flex",
    alignItems: "center",
    gap: "8px",
    padding: "4px 10px 4px 6px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.lineStrong}`,
    backgroundColor: colors.bgElev,
    color: colors.ink,
    textDecoration: "none",
    fontSize: "12.5px",
    maxWidth: "360px",
    verticalAlign: "middle",
    ":hover": { borderColor: colors.accent, color: colors.accent },
  },
  thumb: {
    width: "28px",
    height: "28px",
    borderRadius: "5px",
    objectFit: "cover",
    flexShrink: 0,
    backgroundColor: colors.bgSunken,
  },
  badge: {
    fontSize: "10px",
    fontWeight: 700,
    textTransform: "uppercase",
    letterSpacing: "0.05em",
    padding: "2px 5px",
    borderRadius: "4px",
    backgroundColor: colors.bgSunken,
    color: colors.ink3,
    flexShrink: 0,
  },
  meta: {
    display: "inline-flex",
    flexDirection: "column",
    minWidth: 0,
    lineHeight: 1.25,
  },
  title: {
    fontWeight: 600,
    overflow: "hidden",
    textOverflow: "ellipsis",
    whiteSpace: "nowrap",
  },
  subtitle: {
    fontSize: "11px",
    color: colors.ink3,
    overflow: "hidden",
    textOverflow: "ellipsis",
    whiteSpace: "nowrap",
  },
  plainLink: {
    color: colors.accent,
    textDecoration: "underline",
    wordBreak: "break-all",
  },
});

/** W9.4b-iii / Issue #28 — Authorized `<LinkPreview>` chip.
  * Fetches `/api/unfurl?url=...` with `retry: false` and `staleTime: 300_000`;
  * falls back gracefully to a plain link on `404 {"error":"unfurl_unavailable"}` or network error. */
export function LinkPreview({ url }: { url: string }) {
  const { token } = useAuth();
  const inRouter = useInRouterContext();
  const q = useQuery({
    queryKey: ["unfurl", url, token],
    queryFn: () => unfurlUrl(url, token),
    retry: false,
    staleTime: 300_000,
  });

  if (q.isPending) {
    return (
      <span {...stylex.props(styles.skeleton)} data-testid="link-preview-loading">
        Loading preview…
      </span>
    );
  }

  if (q.isError || !q.data) {
    return inRouter && url.startsWith("/") ? (
      <Link to={url} {...stylex.props(styles.plainLink)} data-testid="link-preview-fallback">
        {url}
      </Link>
    ) : (
      <a href={url} {...stylex.props(styles.plainLink)} data-testid="link-preview-fallback">
        {url}
      </a>
    );
  }

  const p = q.data;
  const content = (
    <>
      {p.thumbnailUrl ? (
        <img {...stylex.props(styles.thumb)} src={p.thumbnailUrl} alt="" loading="lazy" data-testid="link-preview-thumb" />
      ) : (
        <span {...stylex.props(styles.badge)}>{p.entityType}</span>
      )}
      <span {...stylex.props(styles.meta)}>
        <span {...stylex.props(styles.title)}>{p.title}</span>
        {p.subtitle && <span {...stylex.props(styles.subtitle)}>{p.subtitle}</span>}
      </span>
    </>
  );

  return inRouter && p.href.startsWith("/") ? (
    <Link to={p.href} {...stylex.props(styles.chip)} data-testid="link-preview-chip">
      {content}
    </Link>
  ) : (
    <a href={p.href} {...stylex.props(styles.chip)} data-testid="link-preview-chip">
      {content}
    </a>
  );
}
