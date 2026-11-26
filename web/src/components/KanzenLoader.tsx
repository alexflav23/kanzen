import * as stylex from "@stylexjs/stylex";
import { useId } from "react";
import { KANZEN_MARK_STROKES, KANZEN_MARK_VIEWBOX } from "./kanzenMarkPaths";

const styles = stylex.create({
  wrap: {
    display: "inline-grid",
    placeItems: "center",
  },
  svg: {
    overflow: "visible",
    display: "block",
  },
});

const BEGINS = ["0s", "0.14s", "0.26s"] as const;

/**
 * In-app brand loader — matches the cold-boot gate's brushed champagne-gold 完 crest,
 * with symmetric twin white-gold edge filaments racing around each calligraphic stroke.
 */
export function KanzenLoader({ size = 48 }: { size?: number }) {
  const uid = useId().replace(/[^a-zA-Z0-9_-]/g, "");
  const p = `kz-ldr-${uid}`;

  return (
    <span {...stylex.props(styles.wrap)} data-testid="kanzen-loader">
      <svg
        width={size}
        height={size}
        viewBox={KANZEN_MARK_VIEWBOX}
        role="img"
        aria-label="Loading"
        {...stylex.props(styles.svg)}
      >
        <defs>
          <radialGradient id={`${p}-halo`} cx="50%" cy="48%" r="50%">
            <stop offset="0%" stopColor="#DFAF53" stopOpacity="0.24" />
            <stop offset="65%" stopColor="#9E7126" stopOpacity="0.06" />
            <stop offset="100%" stopColor="#000000" stopOpacity="0" />
          </radialGradient>

          <linearGradient id={`${p}-face`} gradientUnits="userSpaceOnUse" x1="140" y1="30" x2="460" y2="520">
            <stop offset="0%" stopColor="#FBF0C4" />
            <stop offset="32%" stopColor="#E4C57C" />
            <stop offset="68%" stopColor="#C59B4B" />
            <stop offset="100%" stopColor="#8A6424" />
          </linearGradient>

          <linearGradient id={`${p}-rim`} gradientUnits="userSpaceOnUse" x1="120" y1="20" x2="480" y2="520">
            <stop offset="0%" stopColor="#FFFDF4" />
            <stop offset="45%" stopColor="#F7E1A4" />
            <stop offset="100%" stopColor="#D4A64F" />
          </linearGradient>

          <filter id={`${p}-glow`} x="-25%" y="-25%" width="150%" height="150%">
            <feGaussianBlur stdDeviation="5" result="blur" />
            <feMerge>
              <feMergeNode in="blur" />
              <feMergeNode in="SourceGraphic" />
            </feMerge>
          </filter>
        </defs>

        {/* Breathing warm golden halo */}
        <ellipse cx="300" cy="272" rx="225" ry="215" fill={`url(#${p}-halo)`}>
          <animate
            attributeName="opacity"
            dur="2.2s"
            repeatCount="indefinite"
            values="0.35;0.95;0.35"
            keyTimes="0;0.55;1"
          />
        </ellipse>

        {/* Layer 1: Sculptural brushed-gold silhouette breathing with the edge light */}
        <g fill={`url(#${p}-face)`}>
          <animate
            attributeName="opacity"
            dur="2.2s"
            repeatCount="indefinite"
            values="0.22;0.88;0.22"
            calcMode="spline"
            keyTimes="0;0.58;1"
            keySplines="0.35 0 0.25 1; 0.35 0 0.25 1"
          />
          {KANZEN_MARK_STROKES.map((d, idx) => (
            <path key={idx} d={d} />
          ))}
        </g>

        {/* Layer 2: Champagne-gold bevel rim wire */}
        <g fill="none" stroke={`url(#${p}-rim)`} strokeWidth={4.2} strokeLinecap="round" strokeLinejoin="round">
          {KANZEN_MARK_STROKES.map((d, idx) => (
            <path key={idx} d={d} pathLength={1000} strokeDasharray="0 1000 0 0">
              <animate
                attributeName="stroke-dasharray"
                begin={BEGINS[idx]}
                dur="2.2s"
                repeatCount="indefinite"
                values="0 1000 0 0;500 0 500 0;500 0 500 0;0 1000 0 0"
                keyTimes="0;0.48;0.74;1"
              />
              <animate
                attributeName="opacity"
                begin={BEGINS[idx]}
                dur="2.2s"
                repeatCount="indefinite"
                values="0.2;0.95;0.25"
                keyTimes="0;0.5;1"
              />
            </path>
          ))}
        </g>

        {/* Layer 3: Symmetric twin incandescent white-gold comets racing around the stroke edges */}
        <g fill="none" stroke="#FFFDF4" strokeWidth={6} strokeLinecap="round" filter={`url(#${p}-glow)`}>
          {KANZEN_MARK_STROKES.map((d, idx) => (
            <path key={idx} d={d} pathLength={1000} strokeDasharray="0 0 0 1000 0 0">
              <animate
                attributeName="stroke-dasharray"
                begin={BEGINS[idx]}
                dur="2.2s"
                repeatCount="indefinite"
                values="0 0 0 1000 0 0;0 10 80 820 80 10;0 420 80 0 80 420;0 500 0 0 0 500;0 500 0 0 0 500"
                keyTimes="0;0.14;0.54;0.64;1"
              />
              <animate
                attributeName="opacity"
                begin={BEGINS[idx]}
                dur="2.2s"
                repeatCount="indefinite"
                values="0;1;1;0;0"
                keyTimes="0;0.1;0.52;0.64;1"
              />
            </path>
          ))}
        </g>
      </svg>
    </span>
  );
}
