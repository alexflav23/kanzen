import * as stylex from "@stylexjs/stylex";
import { useCallback, useEffect, useState } from "react";
import { KANZEN_LOCKUP_VIEWBOX, KANZEN_MARK_STROKES } from "./kanzenMarkPaths";

const SERIF_STACK = "'Cinzel', 'Trajan Pro', 'Cormorant Garamond', 'Baskerville', 'Didot', 'Times New Roman', Georgia, serif";

const styles = stylex.create({
  stage: {
    position: "fixed",
    inset: 0,
    zIndex: 9999,
    pointerEvents: "none",
    overflow: "hidden",
  },
  leaf: {
    position: "fixed",
    top: 0,
    bottom: 0,
    width: "50vw",
    overflow: "hidden",
    backgroundColor: "#060608",
    willChange: "transform",
    transitionProperty: "transform, box-shadow",
    transitionDuration: "1.14s",
    transitionTimingFunction: "cubic-bezier(0.72, 0, 0.18, 1)",
  },
  leafLeft: {
    left: 0,
    transform: "translate3d(0, 0, 0)",
    boxShadow: "0 0 0 rgba(0, 0, 0, 0)",
  },
  leafRight: {
    right: 0,
    transform: "translate3d(0, 0, 0)",
    boxShadow: "0 0 0 rgba(0, 0, 0, 0)",
  },
  leafLeftOpen: {
    transform: "translate3d(-103%, 0, 0)",
    boxShadow: "40px 0 96px rgba(0, 0, 0, 0.88)",
  },
  leafRightOpen: {
    transform: "translate3d(103%, 0, 0)",
    boxShadow: "-40px 0 96px rgba(0, 0, 0, 0.88)",
  },
  leafReduced: {
    transitionProperty: "opacity",
    transitionDuration: "0.45s",
    transitionTimingFunction: "ease-out",
  },
  leafReducedOpen: {
    opacity: 0,
    transform: "translate3d(0, 0, 0)",
  },
  // Recessed architectural door panel framing on each 50vw gate leaf
  gatePanelLeft: {
    position: "absolute",
    top: "3.6vh",
    bottom: "3.6vh",
    left: "2.8vw",
    right: "18px",
    borderTopWidth: "1px",
    borderBottomWidth: "1px",
    borderLeftWidth: "1px",
    borderRightWidth: "1px",
    borderTopStyle: "solid",
    borderBottomStyle: "solid",
    borderLeftStyle: "solid",
    borderRightStyle: "solid",
    borderTopColor: "rgba(216, 180, 106, 0.09)",
    borderBottomColor: "rgba(216, 180, 106, 0.07)",
    borderLeftColor: "rgba(216, 180, 106, 0.09)",
    borderRightColor: "rgba(216, 180, 106, 0.04)",
    boxShadow: "inset 0 1px 0 rgba(255, 236, 190, 0.03), inset 0 -24px 48px rgba(0, 0, 0, 0.45)",
  },
  gatePanelRight: {
    position: "absolute",
    top: "3.6vh",
    bottom: "3.6vh",
    left: "18px",
    right: "2.8vw",
    borderTopWidth: "1px",
    borderBottomWidth: "1px",
    borderLeftWidth: "1px",
    borderRightWidth: "1px",
    borderTopStyle: "solid",
    borderBottomStyle: "solid",
    borderLeftStyle: "solid",
    borderRightStyle: "solid",
    borderTopColor: "rgba(216, 180, 106, 0.09)",
    borderBottomColor: "rgba(216, 180, 106, 0.07)",
    borderLeftColor: "rgba(216, 180, 106, 0.04)",
    borderRightColor: "rgba(216, 180, 106, 0.09)",
    boxShadow: "inset 0 1px 0 rgba(255, 236, 190, 0.03), inset 0 -24px 48px rgba(0, 0, 0, 0.45)",
  },
  transomTop: {
    position: "absolute",
    top: "18vh",
    left: 0,
    right: 0,
    height: "1px",
    backgroundImage:
      "linear-gradient(90deg, rgba(216, 180, 106, 0.08) 0%, rgba(216, 180, 106, 0.05) 62%, transparent 96%)",
  },
  transomBottom: {
    position: "absolute",
    bottom: "18vh",
    left: 0,
    right: 0,
    height: "1px",
    backgroundImage:
      "linear-gradient(90deg, rgba(216, 180, 106, 0.08) 0%, rgba(216, 180, 106, 0.05) 62%, transparent 96%)",
  },
  transomMirror: {
    transform: "scaleX(-1)",
  },
  // Subtle physical shadow joint where the two gate doors meet (sits behind the centered crest)
  doorJointLeft: {
    position: "absolute",
    top: 0,
    bottom: 0,
    right: 0,
    width: "1px",
    backgroundColor: "rgba(0, 0, 0, 0.9)",
  },
  doorJointRight: {
    position: "absolute",
    top: 0,
    bottom: 0,
    left: 0,
    width: "1px",
    backgroundColor: "rgba(255, 232, 180, 0.035)",
  },
  // Full-viewport inner canvas so radial lighting + centered crest align to 0.0px across both 50vw leaves
  fullCanvas: {
    position: "absolute",
    top: 0,
    width: "100vw",
    height: "100vh",
    display: "grid",
    placeItems: "center",
    backgroundImage:
      "radial-gradient(ellipse 56% 52% at 50% 46%, #16130F 0%, #0A090B 54%, #050507 100%)",
  },
  canvasLeft: { left: 0 },
  canvasRight: { left: "-50vw" },
  // Burnished gold inner door-edge trim revealed only when the center lock seam ignites and parts
  doorEdgeLeft: {
    position: "absolute",
    top: 0,
    bottom: 0,
    right: 0,
    width: "1.5px",
    opacity: 0,
    backgroundImage:
      "linear-gradient(180deg, transparent 2%, rgba(196, 152, 72, 0.5) 26%, rgba(255, 238, 186, 0.95) 50%, rgba(196, 152, 72, 0.5) 74%, transparent 98%)",
    boxShadow: "0 0 18px rgba(226, 182, 94, 0.5)",
    transitionProperty: "opacity",
    transitionDuration: "0.32s",
  },
  doorEdgeRight: {
    position: "absolute",
    top: 0,
    bottom: 0,
    left: 0,
    width: "1.5px",
    opacity: 0,
    backgroundImage:
      "linear-gradient(180deg, transparent 2%, rgba(196, 152, 72, 0.5) 26%, rgba(255, 238, 186, 0.95) 50%, rgba(196, 152, 72, 0.5) 74%, transparent 98%)",
    boxShadow: "0 0 18px rgba(226, 182, 94, 0.5)",
    transitionProperty: "opacity",
    transitionDuration: "0.32s",
  },
  doorEdgeLit: {
    opacity: 1,
  },
  // Center vertical lock seam flash right before the gates slide open
  centerSeamGlow: {
    position: "fixed",
    top: 0,
    bottom: 0,
    left: "50%",
    width: "28px",
    marginLeft: "-14px",
    backgroundImage:
      "radial-gradient(ellipse at 50% 46%, rgba(255, 224, 146, 0.45) 0%, rgba(212, 162, 68, 0.15) 46%, transparent 76%)",
    opacity: 0,
    transform: "scaleY(0.15)",
    transitionProperty: "opacity, transform",
    transitionDuration: "0.34s",
    transitionTimingFunction: "cubic-bezier(0.22, 1, 0.36, 1)",
  },
  centerSeamCore: {
    position: "fixed",
    top: 0,
    bottom: 0,
    left: "50%",
    width: "1.5px",
    marginLeft: "-0.75px",
    backgroundImage:
      "linear-gradient(180deg, transparent 0%, rgba(235, 194, 108, 0.68) 20%, #FFF7DA 48%, rgba(235, 194, 108, 0.68) 80%, transparent 100%)",
    opacity: 0,
    transform: "scaleY(0.08)",
    transitionProperty: "opacity, transform",
    transitionDuration: "0.32s",
    transitionTimingFunction: "cubic-bezier(0.22, 1, 0.36, 1)",
  },
  seamActive: {
    opacity: 1,
    transform: "scaleY(1)",
  },
  seamFade: {
    opacity: 0,
    transform: "scaleY(1)",
  },
  crestSvg: {
    position: "relative",
    zIndex: 2,
    width: "min(340px, 56vmin)",
    height: "auto",
    overflow: "visible",
    display: "block",
  },
});

const STROKE_BEGINS = ["0.06s", "0.22s", "0.36s"] as const;

function GateCrestHalf({ side }: { side: "left" | "right" }) {
  const p = `kz-gate-${side}`;
  const isLeft = side === "left";
  return (
    <>
      <div {...stylex.props(styles.fullCanvas, isLeft ? styles.canvasLeft : styles.canvasRight)}>
        <svg
          viewBox={KANZEN_LOCKUP_VIEWBOX}
          {...stylex.props(styles.crestSvg)}
          aria-hidden="true"
        >
          <defs>
            {/* Ambient warm spotlight halo behind the crest */}
            <radialGradient id={`${p}-halo`} cx="50%" cy="44%" r="50%">
              <stop offset="0%" stopColor="#DFAF53" stopOpacity="0.24" />
              <stop offset="55%" stopColor="#9E7126" stopOpacity="0.07" />
              <stop offset="100%" stopColor="#000000" stopOpacity="0" />
            </radialGradient>

            {/* Rich antique brushed champagne-gold face gradient matching the OG emblem */}
            <linearGradient id={`${p}-gold-face`} gradientUnits="userSpaceOnUse" x1="140" y1="30" x2="460" y2="540">
              <stop offset="0%" stopColor="#FBF0C4" />
              <stop offset="26%" stopColor="#E4C57C" />
              <stop offset="56%" stopColor="#CAA050" />
              <stop offset="84%" stopColor="#A57B32" />
              <stop offset="100%" stopColor="#805C20" />
            </linearGradient>

            {/* Specular champagne rim gradient for the lit calligraphic edges */}
            <linearGradient id={`${p}-rim-bright`} gradientUnits="userSpaceOnUse" x1="120" y1="20" x2="480" y2="530">
              <stop offset="0%" stopColor="#FFFDF4" />
              <stop offset="35%" stopColor="#F7E1A4" />
              <stop offset="72%" stopColor="#CCA04B" />
              <stop offset="100%" stopColor="#FBE6AD" />
            </linearGradient>

            {/* Outer warm amber glow gradient for edge bloom */}
            <linearGradient id={`${p}-rim-amber`} gradientUnits="userSpaceOnUse" x1="120" y1="30" x2="480" y2="520">
              <stop offset="0%" stopColor="#FFE7A6" />
              <stop offset="50%" stopColor="#DA9D36" />
              <stop offset="100%" stopColor="#9E6818" />
            </linearGradient>

            {/* Moving diagonal studio sheen across the brushed gold face */}
            <linearGradient id={`${p}-sheen`} gradientUnits="userSpaceOnUse" x1="0" y1="0" x2="190" y2="0">
              <stop offset="0%" stopColor="#FFFDF5" stopOpacity="0" />
              <stop offset="50%" stopColor="#FFF9E2" stopOpacity="0.66" />
              <stop offset="100%" stopColor="#FFFDF5" stopOpacity="0" />
            </linearGradient>

            {/* Soft golden bloom filter for the edge-trace light */}
            <filter id={`${p}-edge-bloom`} x="-25%" y="-25%" width="150%" height="150%">
              <feGaussianBlur stdDeviation="6.5" result="blur1" />
              <feGaussianBlur in="SourceGraphic" stdDeviation="2.1" result="blur2" />
              <feMerge>
                <feMergeNode in="blur1" />
                <feMergeNode in="blur2" />
                <feMergeNode in="SourceGraphic" />
              </feMerge>
            </filter>

            {/* Tactile brushed-gold relief + cast shadow onto the obsidian gate */}
            <filter id={`${p}-gold-relief`} x="-18%" y="-18%" width="136%" height="140%">
              <feTurbulence type="fractalNoise" baseFrequency="0.055 0.085" numOctaves={3} seed={7} result="grain" />
              <feDiffuseLighting in="grain" lightingColor="#FFF2C6" surfaceScale="1.25" result="brushed">
                <feDistantLight azimuth={232} elevation={58} />
              </feDiffuseLighting>
              <feComponentTransfer in="brushed" result="brightGrain">
                <feFuncR type="linear" slope="1.12" intercept="0.03" />
                <feFuncG type="linear" slope="1.10" intercept="0.02" />
                <feFuncB type="linear" slope="1.06" intercept="0.01" />
              </feComponentTransfer>
              <feComposite in="brightGrain" in2="SourceAlpha" operator="in" result="clippedGrain" />
              <feBlend in="SourceGraphic" in2="clippedGrain" mode="multiply" result="texturedGold" />
              <feDropShadow in="texturedGold" dx="0" dy="11" stdDeviation="8.5" floodColor="#000000" floodOpacity="0.9" />
            </filter>

            {/* Clip path of all three calligraphic strokes for the interior specular sweep */}
            <clipPath id={`${p}-mark-clip`}>
              {KANZEN_MARK_STROKES.map((d, idx) => (
                <path key={idx} d={d} />
              ))}
            </clipPath>
          </defs>

          {/* Ambient golden backlight swelling behind 完 */}
          <ellipse cx="300" cy="270" rx="238" ry="222" fill={`url(#${p}-halo)`} opacity={0}>
            <animate attributeName="opacity" begin="0.14s" dur="1.25s" values="0;1" fill="freeze" />
          </ellipse>

          {/* Stage 0: Cold dark cast-bronze relief resting on the unlit gate */}
          <g fill="#12100E" stroke="#261F16" strokeWidth="1.15">
            {KANZEN_MARK_STROKES.map((d, idx) => (
              <path key={idx} d={d} />
            ))}
          </g>

          {/* Stage 1A: Symmetric bi-directional warm golden bloom racing around every stroke perimeter */}
          <g fill="none" stroke={`url(#${p}-rim-amber)`} strokeWidth="7" strokeLinecap="round" strokeLinejoin="round" filter={`url(#${p}-edge-bloom)`}>
            {KANZEN_MARK_STROKES.map((d, idx) => (
              <path key={idx} d={d} pathLength={1000} strokeDasharray="0 1000 0 0" opacity={0}>
                <animate
                  attributeName="opacity"
                  begin={STROKE_BEGINS[idx]}
                  dur="1.32s"
                  values="0;0.95;0.88;0.42"
                  keyTimes="0;0.08;0.68;1"
                  fill="freeze"
                />
                <animate
                  attributeName="stroke-dasharray"
                  begin={STROKE_BEGINS[idx]}
                  dur="0.96s"
                  values="0 1000 0 0;500 0 500 0"
                  calcMode="spline"
                  keyTimes="0;1"
                  keySplines="0.22 0.12 0.16 1"
                  fill="freeze"
                />
              </path>
            ))}
          </g>

          {/* Stage 2: Tactile 3D brushed-gold body illuminating inside the lit rim */}
          <g fill={`url(#${p}-gold-face)`} filter={`url(#${p}-gold-relief)`} opacity={0}>
            <animate
              attributeName="opacity"
              begin="0.64s"
              dur="0.82s"
              values="0;1"
              calcMode="spline"
              keyTimes="0;1"
              keySplines="0.25 0.1 0.25 1"
              fill="freeze"
            />
            {KANZEN_MARK_STROKES.map((d, idx) => (
              <path key={idx} d={d} />
            ))}
          </g>

          {/* Stage 2B: Diagonal studio light glint sweeping across the brushed gold face */}
          <g clipPath={`url(#${p}-mark-clip)`}>
            <g transform="rotate(-26 300 270)">
              <rect x="-260" y="-80" width="190" height="760" fill={`url(#${p}-sheen)`}>
                <animate
                  attributeName="x"
                  begin="0.80s"
                  dur="0.86s"
                  values="-260;740"
                  calcMode="spline"
                  keyTimes="0;1"
                  keySplines="0.3 0 0.2 1"
                  fill="freeze"
                />
              </rect>
            </g>
          </g>

          {/* Stage 1B: Crisp champagne-gold bevel wire tracing symmetrically around every stroke */}
          <g fill="none" stroke={`url(#${p}-rim-bright)`} strokeWidth="1.85" strokeLinecap="round" strokeLinejoin="round">
            {KANZEN_MARK_STROKES.map((d, idx) => (
              <path key={idx} d={d} pathLength={1000} strokeDasharray="0 1000 0 0" opacity={0}>
                <animate
                  attributeName="opacity"
                  begin={STROKE_BEGINS[idx]}
                  dur="1.28s"
                  values="0;0.98;0.74"
                  keyTimes="0;0.1;1"
                  fill="freeze"
                />
                <animate
                  attributeName="stroke-dasharray"
                  begin={STROKE_BEGINS[idx]}
                  dur="0.96s"
                  values="0 1000 0 0;500 0 500 0"
                  calcMode="spline"
                  keyTimes="0;1"
                  keySplines="0.22 0.12 0.16 1"
                  fill="freeze"
                />
              </path>
            ))}
          </g>

          {/* Stage 1C: Twin incandescent white-gold comet heads racing around opposite sides and fusing */}
          <g fill="none" stroke="#FFFDF4" strokeWidth="3.2" strokeLinecap="round" filter={`url(#${p}-edge-bloom)`}>
            {KANZEN_MARK_STROKES.map((d, idx) => (
              <path key={idx} d={d} pathLength={1000} strokeDasharray="0 0 0 1000 0 0" opacity={0}>
                <animate
                  attributeName="opacity"
                  begin={STROKE_BEGINS[idx]}
                  dur="1.02s"
                  values="0;1;1;0"
                  keyTimes="0;0.08;0.88;1"
                  fill="freeze"
                />
                <animate
                  attributeName="stroke-dasharray"
                  begin={STROKE_BEGINS[idx]}
                  dur="1.02s"
                  values="0 0 0 1000 0 0;0 5 65 860 65 5;0 430 65 10 65 430;0 500 0 0 0 500"
                  keyTimes="0;0.14;0.90;1"
                  fill="freeze"
                />
              </path>
            ))}
          </g>

          {/* Stage 3: Engraved classical Roman serif "K A N Z E N" wordmark */}
          <g opacity={0}>
            <animate
              attributeName="opacity"
              begin="0.82s"
              dur="0.66s"
              values="0;1"
              calcMode="spline"
              keyTimes="0;1"
              keySplines="0.22 1 0.36 1"
              fill="freeze"
            />
            <text
              x="309"
              y="594"
              textAnchor="middle"
              fontFamily={SERIF_STACK}
              fontSize="36"
              fontWeight="500"
              letterSpacing="18"
              fill={`url(#${p}-gold-face)`}
              stroke="#FCE8B2"
              strokeWidth="0.35"
              strokeOpacity="0.6"
            >
              KANZEN
            </text>
          </g>
        </svg>
      </div>

      {/* Architectural recessed door moulding + transom rails on each gate leaf */}
      <div {...stylex.props(isLeft ? styles.gatePanelLeft : styles.gatePanelRight)}>
        <div {...stylex.props(styles.transomTop, !isLeft && styles.transomMirror)} />
        <div {...stylex.props(styles.transomBottom, !isLeft && styles.transomMirror)} />
      </div>
      <div {...stylex.props(isLeft ? styles.doorJointLeft : styles.doorJointRight)} />
    </>
  );
}

// Skip under Playwright automation unless explicitly requested via `?splash=1` so the 133 e2e specs stay instant.
const shouldSkipAutomation = (): boolean => {
  if (typeof window === "undefined" || typeof navigator === "undefined") return false;
  const forceShow = new URLSearchParams(window.location.search).get("splash") === "1";
  return Boolean(navigator.webdriver) && !forceShow;
};

const prefersReducedMotion = (): boolean =>
  typeof window !== "undefined" &&
  typeof window.matchMedia === "function" &&
  window.matchMedia("(prefers-reduced-motion: reduce)").matches;

declare global {
  interface Window {
    __replayKanzenGate?: () => void;
  }
}

/**
 * Cold-load cinematic vault/shoji gate reveal:
 * 1. Full obsidian double-leaf gate in darkness with the sculptural 完 crest in cold relief.
 * 2. Symmetric champagne-gold rim filaments race around the calligraphic edges of 完, igniting its brushed-gold face + KANZEN serif wordmark.
 * 3. Holds the lit gate while `appReady` is false (e.g. /api/me + initial homepage queries in flight, up to a 4.4s safety cap),
 *    then ignites the vertical golden lock-seam and parts the doors onto the populated app.
 */
export function BootSplash({ appReady = true }: { appReady?: boolean }) {
  const [runKey, setRunKey] = useState(0);
  const [minElapsed, setMinElapsed] = useState(false);
  const [forceReady, setForceReady] = useState(false);
  const [phase, setPhase] = useState<"ignite" | "seam" | "part" | "gone">("ignite");
  const reduced = prefersReducedMotion();

  const replay = useCallback(() => {
    setMinElapsed(false);
    setForceReady(false);
    setPhase("ignite");
    setRunKey((k) => k + 1);
  }, []);

  useEffect(() => {
    if (typeof window !== "undefined") {
      window.__replayKanzenGate = replay;
    }
  }, [replay]);

  // Timer 1: minimum crest ignition duration + safety cap so a slow optional query never traps the user
  useEffect(() => {
    if (shouldSkipAutomation()) {
      setPhase("gone");
      return;
    }
    setMinElapsed(false);
    setForceReady(false);
    const minMs = reduced ? 450 : 1480;
    const maxMs = reduced ? 1600 : 4400;
    const tMin = setTimeout(() => setMinElapsed(true), minMs);
    const tMax = setTimeout(() => setForceReady(true), maxMs);
    return () => {
      clearTimeout(tMin);
      clearTimeout(tMax);
    };
  }, [runKey, reduced]);

  // Timer 2: once BOTH crest ignition has completed AND homepage data is ready (or safety cap hit), unlock & part the gate
  const canOpen = minElapsed && (appReady || forceReady);
  useEffect(() => {
    if (!canOpen || shouldSkipAutomation()) return;
    if (reduced) {
      setPhase("part");
      const tDone = setTimeout(() => setPhase("gone"), 500);
      return () => clearTimeout(tDone);
    }
    setPhase("seam");
    const tPart = setTimeout(() => setPhase("part"), 340);
    const tDone = setTimeout(() => setPhase("gone"), 1540);
    return () => {
      clearTimeout(tPart);
      clearTimeout(tDone);
    };
  }, [canOpen, reduced]);

  if (phase === "gone" || shouldSkipAutomation()) return null;

  const isSeam = phase === "seam";
  const isParting = phase === "part";

  return (
    <div key={runKey} {...stylex.props(styles.stage)} aria-hidden="true" data-testid="boot-splash">
      <div
        {...stylex.props(
          styles.leaf,
          styles.leafLeft,
          reduced && styles.leafReduced,
          isParting && (reduced ? styles.leafReducedOpen : styles.leafLeftOpen),
        )}
        data-testid="boot-gate-left"
      >
        <GateCrestHalf side="left" />
        <div {...stylex.props(styles.doorEdgeLeft, (isSeam || isParting) && styles.doorEdgeLit)} />
      </div>

      <div
        {...stylex.props(
          styles.leaf,
          styles.leafRight,
          reduced && styles.leafReduced,
          isParting && (reduced ? styles.leafReducedOpen : styles.leafRightOpen),
        )}
        data-testid="boot-gate-right"
      >
        <GateCrestHalf side="right" />
        <div {...stylex.props(styles.doorEdgeRight, (isSeam || isParting) && styles.doorEdgeLit)} />
      </div>

      {!reduced && (
        <>
          <div
            {...stylex.props(
              styles.centerSeamGlow,
              isSeam && styles.seamActive,
              isParting && styles.seamFade,
            )}
          />
          <div
            {...stylex.props(
              styles.centerSeamCore,
              isSeam && styles.seamActive,
              isParting && styles.seamFade,
            )}
          />
        </>
      )}
    </div>
  );
}
