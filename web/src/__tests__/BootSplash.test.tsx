import { act, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { BootSplash } from "../components/BootSplash";
import { KanzenLoader } from "../components/KanzenLoader";
import { KANZEN_MARK_STROKES } from "../components/kanzenMarkPaths";

describe("BootSplash & KanzenLoader", () => {
  beforeEach(() => {
    vi.useFakeTimers();
    Object.defineProperty(navigator, "webdriver", { value: false, configurable: true });
    window.history.replaceState({}, "", "/");
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  it("renders left and right obsidian gate doors with the OG calligraphic crest and unmounts after parting", () => {
    render(<BootSplash />);

    expect(screen.getByTestId("boot-splash")).toBeTruthy();
    const leftDoor = screen.getByTestId("boot-gate-left");
    const rightDoor = screen.getByTestId("boot-gate-right");
    expect(leftDoor.textContent).toContain("KANZEN");
    expect(rightDoor.textContent).toContain("KANZEN");

    // Advance past minimum crest ignition (1480ms) -> center lock seam + gate parting
    act(() => {
      vi.advanceTimersByTime(1500);
    });
    expect(screen.getByTestId("boot-splash")).toBeTruthy();

    // Unmounts cleanly once the doors finish sliding off-screen (+1540ms)
    act(() => {
      vi.advanceTimersByTime(1600);
    });
    expect(screen.queryByTestId("boot-splash")).toBeNull();

    // Can be replayed on demand via window.__replayKanzenGate()
    act(() => {
      window.__replayKanzenGate?.();
    });
    expect(screen.getByTestId("boot-splash")).toBeTruthy();
  });

  it("holds the lit gate closed while appReady is false, then parts immediately once homepage data settles", () => {
    const { rerender } = render(<BootSplash appReady={false} />);
    expect(screen.getByTestId("boot-splash")).toBeTruthy();

    // Even after 3.2s, gate stays closed waiting on initial homepage data
    act(() => {
      vi.advanceTimersByTime(3200);
    });
    expect(screen.getByTestId("boot-splash")).toBeTruthy();

    // Homepage data settles -> seam flashes and gate parts cleanly
    rerender(<BootSplash appReady={true} />);
    act(() => {
      vi.advanceTimersByTime(1600);
    });
    expect(screen.queryByTestId("boot-splash")).toBeNull();
  });

  it("skips automation by default when navigator.webdriver is true unless ?splash=1 is set", () => {
    Object.defineProperty(navigator, "webdriver", { value: true, configurable: true });
    const { unmount } = render(<BootSplash />);
    expect(screen.queryByTestId("boot-splash")).toBeNull();
    unmount();

    window.history.replaceState({}, "", "/?splash=1");
    render(<BootSplash />);
    expect(screen.getByTestId("boot-splash")).toBeTruthy();
  });

  it("renders KanzenLoader with all three calligraphic strokes of 完", () => {
    const { container } = render(<KanzenLoader size={48} />);
    expect(screen.getByTestId("kanzen-loader")).toBeTruthy();
    const paths = container.querySelectorAll("svg path");
    // 3 layers (silhouette + edge filament + rising ink fill) × 3 strokes = 9 paths
    expect(paths.length).toBe(KANZEN_MARK_STROKES.length * 3);
  });
});
