import { defineConfig, devices } from "@playwright/test";

// Playwright drives the real Vite server (:23020) against the real backend API (:28080).
// #8 / #25 — Retains traces, screenshots, videos, and HTML report on failure for CI diagnostics,
// and configures deterministic screenshot comparisons for visual regression baselines.
export default defineConfig({
  testDir: "./e2e",
  timeout: 30_000,
  fullyParallel: true,
  outputDir: "./e2e/.artifacts/test-results",
  reporter: process.env.CI
    ? [["list"], ["html", { open: "never", outputFolder: "./e2e/.artifacts/html-report" }]]
    : "list",
  expect: {
    toHaveScreenshot: {
      maxDiffPixelRatio: 0.025,
      animations: "disabled",
    },
  },
  use: {
    baseURL: "http://localhost:23020",
    trace: "retain-on-failure",
    screenshot: "only-on-failure",
    video: "retain-on-failure",
  },
  webServer: {
    command: "npm run dev",
    port: 23020,
    reuseExistingServer: !process.env.CI,
    timeout: 60_000,
  },
  projects: [
    { name: "setup", testMatch: /auth\.setup\.ts/ },
    {
      name: "chromium",
      use: { ...devices["Desktop Chrome"], storageState: "e2e/.auth/principal.json" },
      dependencies: ["setup"],
    },
  ],
});
