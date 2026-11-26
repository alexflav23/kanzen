import * as stylex from "@stylexjs/stylex";
import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from "react";
import { colors, radius, fonts } from "../styles/tokens.stylex";
import { darkTheme } from "../styles/themes/dark.stylex";
import { kanzenTheme } from "../styles/themes/kanzen.stylex";

export type ThemeMode = "kanzen" | "light" | "dark";
export const THEME_MODES: readonly ThemeMode[] = ["kanzen", "light", "dark"] as const;

type Ctx = {
  theme: ThemeMode;
  isDark: boolean;
  toggle: () => void;
  setTheme: (m: ThemeMode) => void;
};

const FALLBACK_CTX: Ctx = {
  theme: "kanzen",
  isDark: true,
  toggle: () => {},
  setTheme: () => {},
};

const ThemeContext = createContext<Ctx>(FALLBACK_CTX);
const KEY = "kanzen-theme";

function persist(m: ThemeMode) {
  try {
    window.localStorage.setItem(KEY, m);
  } catch {
    /* ignore (private mode / SSR) */
  }
}

function isThemeMode(v: string | null): v is ThemeMode {
  return v === "kanzen" || v === "light" || v === "dark";
}

function initialMode(): ThemeMode {
  if (typeof window === "undefined") return "kanzen";
  try {
    const saved = window.localStorage?.getItem(KEY) ?? null;
    if (isThemeMode(saved)) return saved;
  } catch {
    /* ignore */
  }
  return "kanzen";
}

function nextMode(current: ThemeMode): ThemeMode {
  const idx = THEME_MODES.indexOf(current);
  return THEME_MODES[(idx + 1) % THEME_MODES.length];
}

const styles = stylex.create({
  root: {
    minHeight: "100vh",
    backgroundColor: colors.bg,
    color: colors.ink,
    fontFamily: fonts.sans,
    fontFeatureSettings: '"ss01", "cv11"',
    WebkitFontSmoothing: "antialiased",
  },
  toggle: {
    display: "flex",
    alignItems: "center",
    gap: "8px",
    width: "100%",
    marginTop: "16px",
    padding: "8px 10px",
    borderWidth: 0,
    borderRadius: radius.sm,
    backgroundColor: colors.bgSunken,
    color: colors.ink2,
    cursor: "pointer",
    fontSize: "13px",
    textAlign: "left",
  },
  kbd: {
    marginLeft: "auto",
    fontSize: "11px",
    color: colors.ink3,
    backgroundColor: colors.bgElev,
    borderWidth: "1px",
    borderStyle: "solid",
    borderColor: colors.line,
    borderRadius: "4px",
    padding: "1px 5px",
  },
});

export function ThemeProvider({ children }: { children: ReactNode }) {
  const [theme, setThemeState] = useState<ThemeMode>(initialMode);

  const setTheme = useCallback((m: ThemeMode) => {
    setThemeState(m);
    persist(m);
  }, []);

  const toggle = useCallback(() => {
    setThemeState((t) => {
      const next = nextMode(t);
      persist(next);
      return next;
    });
  }, []);

  // ⌘D / Ctrl-D cycles through Kanzen -> Light -> Dark.
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && (e.key === "d" || e.key === "D")) {
        e.preventDefault();
        toggle();
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [toggle]);

  const isDark = theme === "kanzen" || theme === "dark";
  const value = useMemo(() => ({ theme, isDark, toggle, setTheme }), [theme, isDark, toggle, setTheme]);

  return (
    <ThemeContext.Provider value={value}>
      <div
        data-theme={theme}
        {...stylex.props(
          styles.root,
          theme === "dark" && darkTheme,
          theme === "kanzen" && kanzenTheme,
        )}
      >
        {children}
      </div>
    </ThemeContext.Provider>
  );
}

export function useTheme(): Ctx {
  return useContext(ThemeContext);
}

const LABELS: Record<ThemeMode, string> = {
  kanzen: "✦ Kanzen",
  light: "☀︎ Light",
  dark: "☾ Dark",
};

/** Left-nav theme cycle switch (⌘D also works). */
export function ThemeToggle() {
  const { theme, toggle } = useTheme();
  return (
    <button
      type="button"
      onClick={toggle}
      data-testid="theme-toggle"
      aria-label="Cycle theme (Kanzen, Light, Dark)"
      {...stylex.props(styles.toggle)}
    >
      {LABELS[theme]}
      <span {...stylex.props(styles.kbd)}>⌘D</span>
    </button>
  );
}
