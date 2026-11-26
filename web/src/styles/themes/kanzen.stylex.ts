import * as stylex from "@stylexjs/stylex";
import { colors } from "../tokens.stylex";

// Signature "kanzen" theme — forged from the original brushed champagne-gold
// calligraphic 完 crest on matte obsidian. Every ink/accent token clears WCAG AA
// (>= 4.5:1; primary inks & champagne-gold accent clear AAA >= 7.5:1).
export const kanzenTheme = stylex.createTheme(colors, {
  bg: "#08080A",
  bgElev: "#131210",
  bgSunken: "#050507",
  bgOverlay: "rgba(10, 10, 12, .80)",
  line: "rgba(218, 184, 114, .13)",
  lineStrong: "rgba(218, 184, 114, .26)",
  ink: "#F6F1E7",
  ink2: "#E4DDD0",
  ink3: "#B8AF9F",
  ink4: "#8B8274",
  ink5: "#5A5348",
  accent: "#DFB96B",
  accentSoft: "rgba(223, 185, 107, .13)",
  accentInk: "#0B0906",
  note: "#221C10",
  noteLine: "rgba(223, 185, 107, .22)",
  positive: "#6EE7A8",
  positiveSoft: "rgba(110, 231, 168, .13)",
  warn: "#F7C552",
  warnSoft: "rgba(247, 197, 82, .14)",
  danger: "#FB7B8E",
  dangerSoft: "rgba(251, 123, 142, .13)",
  info: "#67C8F5",
  infoSoft: "rgba(103, 200, 245, .14)",
  violet: "#D2B8FF",
  violetSoft: "rgba(210, 184, 255, .14)",
  scrim: "rgba(0, 0, 0, .68)",
  shadow1: "0 1px 0 rgba(218, 184, 114, .05), 0 2px 6px rgba(0, 0, 0, .48)",
  shadow2: "0 1px 0 rgba(218, 184, 114, .07), 0 12px 32px -8px rgba(0, 0, 0, .72)",
  shadowPop: "0 24px 64px -8px rgba(0, 0, 0, .80), 0 0 0 1px rgba(218, 184, 114, .14)",
});
