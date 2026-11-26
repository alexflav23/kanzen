# Kanzen Web Testing, Fixture Ownership & Visual Baseline Policy

This guide covers the frontend quality and hygiene gates enforced across Vitest and Playwright (`#8`, `#24`, `#25`).

## 1. Zero-Warning Console Hygiene Policy (`#24`)

- **Unit tests (`src/vitest.setup.ts`):** Every test spies on `console.error` and `console.warn`. Any unexpected React `act(...)` warning, missing list `key` warning, invalid ARIA/DOM warning, or runtime error fails the test immediately in `afterEach`.
  - Always `await` initial async queries (`findBy...` or `waitFor(...)`) before finishing a test that mounts `<AuthProvider>` or React Query hooks so microtask settlements stay inside Testing Library's `act(...)` lifecycle.
  - Only add an entry to `CONSOLE_ALLOWLIST` in `src/vitest.setup.ts` when testing an intentional error boundary or documented third-party deprecation that cannot be fixed at the source.
- **Order independence:** Unit tests must pass in both deterministic order (`npm test`) and shuffled order (`npm run test:shuffle`). Never share mutable module-level state across `it(...)` blocks; clear `localStorage` in `beforeEach` when touching session/theme keys.
- **Browser E2E (`e2e/fixtures.ts`):** Always import `{ test, expect } from "./fixtures"`. The auto-enabled `errorGuard` fixture fails on `console.error`, React/framework `console.warning`, uncaught `pageerror`, unexpected `requestfailed`, and HTTP `>= 500` responses (unless `x-kanzen-simulated-error: 1` is explicitly set by a mocked error-state route).

## 2. Deterministic E2E Data Ownership (`#8` & `#24`)

- **Read-only / Demo persona assertions:** Tests that only read pre-seeded sample household data or test role recalibration may use the default `principal.json` storageState (`Flavian` in the isolated Demo tenant).
- **Mutating specs (`ns` & `isolatedWorkspace`):**
  - Use the `ns("prefix")` fixture whenever creating records so parallel workers and re-runs never collide on names, slugs, or emails.
  - Use the `isolatedWorkspace` fixture (`async ({ page, isolatedWorkspace }) => { await isolatedWorkspace.open(page, "/inventory"); ... }`) whenever a test asserts empty-tenant behavior, creates/deletes workspace-wide resources, or must be 100% isolated from other browser specs. Each call provisions a fresh PostgreSQL tenant via `POST /api/tenants` with zero shared rows.

## 3. Visual Baselines, Bundle Budgets & Web Vitals (`#25`)

- **Bundle size gate (`npm run build && npm run budget`):**
  - `scripts/check-bundle-budget.mjs` measures raw and gzip sizes across entry JS, extracted StyleX CSS, split vendor chunks (`vendor-react`, `vendor-lexical`, `vendor-cognito`), and lazy route chunks, writing `dist/bundle-report.json` and failing CI on budget regressions.
- **Visual regression workflow (`e2e/visual-states.spec.ts`):**
  - Covers `kanzen`, `light`, and `dark` theme screenshots plus `loading`, `empty`, `error`, `forbidden`, `modal` (including `Tab`/`Shift+Tab` focus trap, `Escape`, and focus restoration), and `mobile-preview` responsive frame states.
  - When making an intentional UI change, regenerate snapshots locally against a running backend + web server:
    ```bash
    cd web && npm run e2e:visual:update
    ```
  - Inspect every changed PNG in `git diff` / PR review before committing. Never update snapshots blindly to mask a layout regression.
