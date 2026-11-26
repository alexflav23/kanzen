import "@testing-library/jest-dom";
import { cleanup } from "@testing-library/react";
import { afterEach, beforeEach, vi, type MockInstance } from "vitest";

// Unit tests are network-free: any service call that isn't explicitly mocked must NOT reach a real
// backend (one may be running locally on :28080, which would make tests pass/fail by environment).
// Reject by default → unmocked calls surface as ApiError(0,"network"); service tests stubGlobal fetch.
globalThis.fetch = vi.fn(() =>
  Promise.reject(new Error("network disabled in unit tests")),
) as unknown as typeof fetch;

/**
 * #24 — Strict console hygiene gate.
 * Every unit test fails if `console.error` or `console.warn` fires unexpectedly (including React
 * `act(...)` warnings, missing list `key` warnings, invalid DOM nesting, or unhandled errors).
 * Keep CONSOLE_ALLOWLIST minimal and documented; add an entry only for intentional third-party
 * messages that cannot be suppressed at the source.
 */
const CONSOLE_ALLOWLIST: RegExp[] = [
  /React Router Future Flag Warning/,
];

const originalError = console.error.bind(console);
const originalWarn = console.warn.bind(console);
let unexpectedLogs: string[] = [];
let errorSpy: MockInstance | null = null;
let warnSpy: MockInstance | null = null;

function formatArgs(args: unknown[]): string {
  return args
    .map((a) => (typeof a === "string" ? a : a instanceof Error ? `${a.name}: ${a.message}` : JSON.stringify(a)))
    .join(" ");
}

beforeEach(() => {
  unexpectedLogs = [];
  errorSpy = vi.spyOn(console, "error").mockImplementation((...args: unknown[]) => {
    const msg = formatArgs(args);
    if (!CONSOLE_ALLOWLIST.some((rx) => rx.test(msg))) {
      unexpectedLogs.push(`console.error: ${msg}`);
    }
    originalError(...args);
  });
  warnSpy = vi.spyOn(console, "warn").mockImplementation((...args: unknown[]) => {
    const msg = formatArgs(args);
    if (!CONSOLE_ALLOWLIST.some((rx) => rx.test(msg))) {
      unexpectedLogs.push(`console.warn: ${msg}`);
    }
    originalWarn(...args);
  });
});

afterEach(() => {
  cleanup();
  errorSpy?.mockRestore();
  warnSpy?.mockRestore();
  errorSpy = null;
  warnSpy = null;
  if (unexpectedLogs.length > 0) {
    const report = unexpectedLogs.join("\n\n");
    unexpectedLogs = [];
    throw new Error(`Unexpected console error/warning during unit test (#24 hygiene gate):\n${report}`);
  }
});
