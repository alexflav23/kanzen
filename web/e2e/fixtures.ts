import { test as base, expect, type APIRequestContext, type Page } from "@playwright/test";

/**
 * Shared Playwright fixture (#8 / #24).
 * 1. Fails automatically on unexpected browser `console.error`, React/framework `console.warning`,
 *    uncaught `pageerror`, network `requestfailed`, or HTTP 5xx responses under an explicit allowlist.
 * 2. Provides `ns(prefix)` for deterministic unique test data namespacing so parallel/reordered
 *    specs never collide.
 * 3. Provides `isolatedWorkspace` (on-demand) to provision a brand-new, empty PostgreSQL tenant
 *    and Principal bearer token so mutating browser specs never depend on or pollute shared seed state.
 */
const IGNORE_URL_OR_ERROR = [/favicon\.ico/, /Failed to load resource/];
const WARNING_PATTERNS_FAIL = [
  /Warning:/,
  /not wrapped in act/,
  /unique "key" prop/,
  /validateDOMNesting/,
  /Invalid ARIA/,
  /React does not recognize/,
];
const CONSOLE_ALLOWLIST: RegExp[] = [];

export type IsolatedWorkspace = {
  tenantId: string;
  slug: string;
  name: string;
  email: string;
  token: string;
  /** Switches `page` localStorage to this isolated workspace session and navigates to `path`. */
  open: (page: Page, path?: string) => Promise<void>;
};

async function provisionWorkspace(request: APIRequestContext, tag: string): Promise<IsolatedWorkspace> {
  const apiBase = process.env.PLAYWRIGHT_API_URL ?? "http://localhost:28080";
  const slug = `e2e-${tag}`.toLowerCase().replace(/[^a-z0-9-]/g, "-").slice(0, 40);
  const name = `E2E Workspace ${tag}`;
  const email = `admin+${slug}@e2e.kanzen.test`;

  const createRes = await request.post(`${apiBase}/api/tenants`, {
    data: { name, slug, principal: { name: "E2E Principal", email } },
  });
  if (!createRes.ok()) {
    throw new Error(`isolatedWorkspace: POST /api/tenants failed (${createRes.status()}): ${await createRes.text()}`);
  }
  const created = (await createRes.json()) as { tenantId: string };

  const tokRes = await request.post(`${apiBase}/api/dev/token`, {
    data: { email, role: "principal" },
  });
  if (!tokRes.ok()) {
    throw new Error(`isolatedWorkspace: POST /api/dev/token failed (${tokRes.status()}): ${await tokRes.text()}`);
  }
  const { token } = (await tokRes.json()) as { token: string };

  return {
    tenantId: created.tenantId,
    slug,
    name,
    email,
    token,
    open: async (page: Page, path = "/") => {
      await page.goto("/");
      await page.evaluate(
        ({ t, em }) => {
          localStorage.setItem("kanzen.token", t);
          localStorage.setItem("kanzen.persona", JSON.stringify({ name: "E2E Principal", email: em, role: "principal" }));
        },
        { t: token, em: email },
      );
      await page.goto(path);
    },
  };
}

export const test = base.extend<{
  errorGuard: void;
  ns: (prefix?: string) => string;
  isolatedWorkspace: IsolatedWorkspace;
}>({
  errorGuard: [
    async ({ page }, use) => {
      const errors: string[] = [];
      page.on("console", (m) => {
        const text = m.text();
        if (CONSOLE_ALLOWLIST.some((rx) => rx.test(text))) return;
        if (m.type() === "error" && !IGNORE_URL_OR_ERROR.some((r) => r.test(text))) {
          errors.push(`console.error: ${text}`);
        } else if (m.type() === "warning" && WARNING_PATTERNS_FAIL.some((r) => r.test(text))) {
          errors.push(`console.warning: ${text}`);
        }
      });
      page.on("pageerror", (e) => errors.push(`pageerror: ${e.message}`));
      page.on("requestfailed", (r) => {
        const reason = r.failure()?.errorText;
        if (reason === "net::ERR_ABORTED") return;
        if (!IGNORE_URL_OR_ERROR.some((rx) => rx.test(r.url()))) errors.push(`requestfailed: ${r.url()} — ${reason}`);
      });
      page.on("response", (r) => {
        if (r.status() >= 500 && !IGNORE_URL_OR_ERROR.some((rx) => rx.test(r.url()))) {
          // Allow intentional simulated 5xx mocks in error-state visual tests when header `x-kanzen-simulated-error` is set.
          if (r.headers()["x-kanzen-simulated-error"] === "1") return;
          errors.push(`http.${r.status()}: ${r.url()}`);
        }
      });
      await use();
      expect(errors, `Browser surfaced ${errors.length} error(s)/warning(s):\n${errors.join("\n")}`).toEqual([]);
    },
    { auto: true },
  ],
  ns: async ({}, use, testInfo) => {
    let seq = 0;
    const baseTag = `${testInfo.workerIndex}-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`;
    await use((prefix = "item") => `${prefix}-${baseTag}-${++seq}`);
  },
  isolatedWorkspace: async ({ request }, use, testInfo) => {
    const tag = `w${testInfo.workerIndex}-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`;
    const ws = await provisionWorkspace(request, tag);
    await use(ws);
  },
});

export { expect };
