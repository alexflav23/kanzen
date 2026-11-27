import * as stylex from "@stylexjs/stylex";
import { colors, radius } from "../styles/tokens.stylex";
import { THEME_MODES, useTheme, type ThemeMode } from "../theme/ThemeContext";
import { KANZEN_MARK_STROKES, KANZEN_MARK_VIEWBOX } from "./kanzenMarkPaths";

const THEME_META: Record<
  ThemeMode,
  {
    label: string;
    subtitle: string;
    previewStyle: "kanzen" | "light" | "dark";
  }
> = {
  kanzen: {
    label: "Kanzen",
    subtitle: "Obsidian lacquer & brushed champagne gold",
    previewStyle: "kanzen",
  },
  light: {
    label: "Light",
    subtitle: "Warm archival paper & crisp ink",
    previewStyle: "light",
  },
  dark: {
    label: "Dark",
    subtitle: "Midnight slate & electric violet",
    previewStyle: "dark",
  },
};

const styles = stylex.create({
  // Compact 3-segment switcher for sidebar + sign-in screen
  quickBar: {
    display: "grid",
    gridTemplateColumns: "repeat(3, minmax(0, 1fr))",
    gap: "3px",
    padding: "3px",
    width: "100%",
    boxSizing: "border-box",
    borderRadius: radius.md,
    backgroundColor: colors.bgSunken,
    borderWidth: "1px",
    borderStyle: "solid",
    borderColor: colors.line,
  },
  quickBtn: {
    display: "inline-flex",
    alignItems: "center",
    justifyContent: "center",
    gap: "5px",
    height: "28px",
    padding: "0 6px",
    minWidth: 0,
    whiteSpace: "nowrap",
    lineHeight: 1,
    borderWidth: 0,
    borderRadius: "6px",
    backgroundColor: "transparent",
    color: colors.ink3,
    fontSize: "11.5px",
    fontWeight: 500,
    cursor: "pointer",
    fontFamily: "inherit",
  },
  quickBtnActive: {
    backgroundColor: colors.bgElev,
    color: colors.ink,
    fontWeight: 600,
    boxShadow: colors.shadow1,
  },
  quickBtnKanzenActive: {
    color: colors.accent,
  },
  dot: {
    width: "7px",
    height: "7px",
    borderRadius: "999px",
    flexShrink: 0,
  },
  dotKanzen: {
    backgroundImage: "linear-gradient(135deg, #F8E5AE 0%, #D9B160 55%, #9B732B 100%)",
  },
  dotLight: {
    backgroundColor: "#F7F6F2",
    boxShadow: "inset 0 0 0 1px rgba(10, 11, 15, 0.28)",
  },
  dotDark: {
    backgroundColor: "#1B1E27",
    boxShadow: "inset 0 0 0 1px rgba(139, 133, 255, 0.65)",
  },

  // Rich Settings -> Preferences card
  card: {
    borderWidth: "1px",
    borderStyle: "solid",
    borderColor: colors.line,
    borderRadius: radius.md,
    padding: "20px 22px",
    backgroundColor: colors.bgElev,
    display: "flex",
    flexDirection: "column",
    gap: "16px",
  },
  head: {
    display: "flex",
    alignItems: "baseline",
    justifyContent: "space-between",
    gap: "12px",
    flexWrap: "wrap",
  },
  title: {
    fontSize: "13px",
    fontWeight: 600,
    color: colors.ink,
  },
  help: {
    fontSize: "12.5px",
    color: colors.ink3,
    marginTop: "3px",
    lineHeight: 1.45,
  },
  shortcut: {
    fontSize: "11.5px",
    color: colors.ink3,
  },
  kbd: {
    fontSize: "11px",
    color: colors.ink2,
    backgroundColor: colors.bgSunken,
    borderWidth: "1px",
    borderStyle: "solid",
    borderColor: colors.line,
    borderRadius: "4px",
    padding: "1px 6px",
    marginLeft: "4px",
  },
  grid: {
    display: "grid",
    gridTemplateColumns: "repeat(3, 1fr)",
    gap: "12px",
    "@media (max-width: 760px)": {
      gridTemplateColumns: "1fr",
    },
  },
  option: {
    display: "flex",
    flexDirection: "column",
    gap: "10px",
    padding: "12px",
    borderRadius: radius.md,
    borderWidth: "1px",
    borderStyle: "solid",
    borderColor: colors.line,
    backgroundColor: colors.bg,
    cursor: "pointer",
    textAlign: "left",
    fontFamily: "inherit",
  },
  optionActive: {
    borderColor: colors.accent,
    boxShadow: `0 0 0 1px ${colors.accent}`,
    backgroundColor: colors.bgElev,
  },
  preview: {
    height: "64px",
    borderRadius: radius.sm,
    padding: "10px 12px",
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    borderWidth: "1px",
    borderStyle: "solid",
  },
  previewKanzen: {
    backgroundColor: "#08080A",
    borderColor: "rgba(218, 184, 114, 0.28)",
    color: "#DFB96B",
  },
  previewLight: {
    backgroundColor: "#F7F6F2",
    borderColor: "rgba(10, 11, 15, 0.12)",
    color: "#0A0B0F",
  },
  previewDark: {
    backgroundColor: "#0A0B10",
    borderColor: "rgba(255, 255, 255, 0.14)",
    color: "#8B85FF",
  },
  previewChips: {
    display: "flex",
    alignItems: "center",
    gap: "6px",
  },
  swatchPill: {
    height: "8px",
    width: "28px",
    borderRadius: "999px",
  },
  swatchKanzenAccent: { backgroundColor: "#DFB96B" },
  swatchKanzenInk: { backgroundColor: "#F6F1E7", width: "16px" },
  swatchLightAccent: { backgroundColor: "#4F46E5" },
  swatchLightInk: { backgroundColor: "#0A0B0F", width: "16px" },
  swatchDarkAccent: { backgroundColor: "#8B85FF" },
  swatchDarkInk: { backgroundColor: "#F8F7F4", width: "16px" },
  optMeta: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    gap: "8px",
  },
  optName: {
    fontSize: "13px",
    fontWeight: 600,
    color: colors.ink,
  },
  optBadge: {
    fontSize: "10.5px",
    fontWeight: 600,
    letterSpacing: "0.04em",
    textTransform: "uppercase",
    color: colors.accent,
  },
  optSub: {
    fontSize: "12px",
    color: colors.ink3,
    lineHeight: 1.35,
  },
});

export function ThemeQuickBar() {
  const { theme, setTheme } = useTheme();
  return (
    <div {...stylex.props(styles.quickBar)} role="radiogroup" aria-label="Appearance theme" data-testid="theme-quickbar">
      {THEME_MODES.map((m) => {
        const active = theme === m;
        return (
          <button
            key={m}
            type="button"
            role="radio"
            aria-checked={active}
            aria-label={`${THEME_META[m].label} theme`}
            data-testid={`theme-opt-${m}`}
            onClick={() => setTheme(m)}
            {...stylex.props(
              styles.quickBtn,
              active && styles.quickBtnActive,
              active && m === "kanzen" && styles.quickBtnKanzenActive,
            )}
          >
            <span
              {...stylex.props(
                styles.dot,
                m === "kanzen" && styles.dotKanzen,
                m === "light" && styles.dotLight,
                m === "dark" && styles.dotDark,
              )}
            />
            <span>{THEME_META[m].label}</span>
          </button>
        );
      })}
    </div>
  );
}

export function ThemePickerCard() {
  const { theme, setTheme } = useTheme();
  return (
    <div {...stylex.props(styles.card)} data-testid="theme-picker-card">
      <div {...stylex.props(styles.head)}>
        <div>
          <div {...stylex.props(styles.title)}>Appearance &amp; theme</div>
          <div {...stylex.props(styles.help)}>
            Choose the signature obsidian &amp; brushed-gold Kanzen palette, warm daylight paper, or cool midnight slate.
          </div>
        </div>
        <div {...stylex.props(styles.shortcut)}>
          Cycle anytime <span {...stylex.props(styles.kbd)}>⌘D</span>
        </div>
      </div>

      <div {...stylex.props(styles.grid)} role="radiogroup" aria-label="Select theme">
        {THEME_MODES.map((m) => {
          const active = theme === m;
          const meta = THEME_META[m];
          return (
            <button
              key={m}
              type="button"
              role="radio"
              aria-checked={active}
              data-testid={`settings-theme-${m}`}
              onClick={() => setTheme(m)}
              {...stylex.props(styles.option, active && styles.optionActive)}
            >
              <div
                {...stylex.props(
                  styles.preview,
                  m === "kanzen" && styles.previewKanzen,
                  m === "light" && styles.previewLight,
                  m === "dark" && styles.previewDark,
                )}
              >
                <svg width={24} height={24} viewBox={KANZEN_MARK_VIEWBOX} aria-hidden="true">
                  <g fill="currentColor">
                    {KANZEN_MARK_STROKES.map((d, idx) => (
                      <path key={idx} d={d} />
                    ))}
                  </g>
                </svg>
                <span {...stylex.props(styles.previewChips)}>
                  <span
                    {...stylex.props(
                      styles.swatchPill,
                      m === "kanzen" && styles.swatchKanzenInk,
                      m === "light" && styles.swatchLightInk,
                      m === "dark" && styles.swatchDarkInk,
                    )}
                  />
                  <span
                    {...stylex.props(
                      styles.swatchPill,
                      m === "kanzen" && styles.swatchKanzenAccent,
                      m === "light" && styles.swatchLightAccent,
                      m === "dark" && styles.swatchDarkAccent,
                    )}
                  />
                </span>
              </div>
              <div {...stylex.props(styles.optMeta)}>
                <span {...stylex.props(styles.optName)}>{meta.label}</span>
                {active && <span {...stylex.props(styles.optBadge)}>Active</span>}
              </div>
              <div {...stylex.props(styles.optSub)}>{meta.subtitle}</div>
            </button>
          );
        })}
      </div>
    </div>
  );
}
