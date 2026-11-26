import * as stylex from "@stylexjs/stylex";
import { useTheme } from "../theme/ThemeContext";
import { colors } from "../styles/tokens.stylex";
import { KANZEN_MARK_STROKES, KANZEN_MARK_VIEWBOX } from "./kanzenMarkPaths";

const styles = stylex.create({
  badge: {
    display: "inline-grid",
    placeItems: "center",
    flexShrink: 0,
    borderRadius: "8px",
    backgroundColor: colors.ink,
    color: colors.bg,
    borderWidth: "1px",
    borderStyle: "solid",
    borderColor: "transparent",
  },
  badgeKanzen: {
    backgroundColor: "#0E0D0B",
    color: "#E4C175",
    borderColor: "rgba(223, 185, 107, 0.34)",
    boxShadow: "0 1px 6px rgba(0, 0, 0, 0.55), inset 0 1px 0 rgba(255, 240, 195, 0.10)",
  },
  size26: { width: "26px", height: "26px", borderRadius: "7px" },
  size30: { width: "30px", height: "30px", borderRadius: "9px" },
  svg: { display: "block" },
});

/**
 * Brand badge rendering the sculptural calligraphic 完 vector.
 * In the signature "kanzen" theme, renders in brushed champagne-gold on obsidian.
 */
export function KanzenCrestBadge({ size = 26 }: { size?: 26 | 30 }) {
  const { theme } = useTheme();
  const iconSize = size === 30 ? 20 : 17;
  return (
    <span
      {...stylex.props(
        styles.badge,
        size === 30 ? styles.size30 : styles.size26,
        theme === "kanzen" && styles.badgeKanzen,
      )}
      aria-hidden="true"
    >
      <svg width={iconSize} height={iconSize} viewBox={KANZEN_MARK_VIEWBOX} {...stylex.props(styles.svg)}>
        <g fill="currentColor">
          {KANZEN_MARK_STROKES.map((d, idx) => (
            <path key={idx} d={d} />
          ))}
        </g>
      </svg>
    </span>
  );
}
