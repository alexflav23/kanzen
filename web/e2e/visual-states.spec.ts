import { expect, test } from "./fixtures";

/**
 * #25 — Visual-regression baselines (`kanzen`, `light`, `dark`), representative UI states
 * (loading, empty, error, forbidden, modal + keyboard focus-trap, responsive mobile-preview),
 * and controlled Web Vitals / route timing budgets.
 *
 * Baseline update workflow:
 *   cd web && npm run e2e:visual:update
 * Review the updated PNGs under `e2e/visual-states.spec.ts-snapshots/` in git diff before committing.
 */

test.describe("Visual baselines, representative states, modal keyboard contract & Web Vitals (#25)", () => {
  test("theme visual baselines: Kanzen, Light, and Dark on Inventory shell", async ({ page }) => {
    await page.setViewportSize({ width: 1280, height: 800 });
    await page.goto("/inventory");
    await expect(page.getByRole("heading", { name: "Inventory" })).toBeVisible();

    await page.getByTestId("theme-opt-kanzen").click();
    await expect(page).toHaveScreenshot("inventory-theme-kanzen.png", { fullPage: false });

    await page.getByTestId("theme-opt-light").click();
    await expect(page).toHaveScreenshot("inventory-theme-light.png", { fullPage: false });

    await page.getByTestId("theme-opt-dark").click();
    await expect(page).toHaveScreenshot("inventory-theme-dark.png", { fullPage: false });

    await page.getByTestId("theme-opt-kanzen").click();
  });

  test("representative states: empty workspace, loading gate, simulated 503 error, and Staff forbidden state", async ({
    page,
    isolatedWorkspace,
    request,
  }) => {
    await page.setViewportSize({ width: 1280, height: 800 });

    // 1) Empty state in a brand-new isolated tenant (zero demo rows)
    await isolatedWorkspace.open(page, "/inventory");
    await expect(page.getByRole("heading", { name: "Inventory" })).toBeVisible();
    await expect(page.getByTestId("state-empty")).toBeVisible();
    await expect(page).toHaveScreenshot("state-empty-inventory.png", { fullPage: false });

    // 2) Loading state + 3) Error state via a single stateful route interceptor on /api/vendors
    let vendorMode: "hold" | "error" | "pass" = "hold";
    let releaseHold: (() => void) | null = null;
    await page.route("**/api/vendors*", async (route) => {
      if (vendorMode === "hold") {
        await new Promise<void>((resolve) => {
          releaseHold = resolve;
        });
        await route.fulfill({
          status: 200,
          headers: { "content-type": "application/json" },
          body: "[]",
        });
        return;
      }
      if (vendorMode === "error") {
        await route.fulfill({
          status: 503,
          headers: { "content-type": "application/json", "x-kanzen-simulated-error": "1" },
          body: JSON.stringify({ code: 503, error: "unavailable", detail: "Simulated upstream outage" }),
        });
        return;
      }
      await route.continue();
    });

    await page.goto("/vendors");
    await expect(page.getByTestId("state-loading")).toBeVisible();
    await expect(page).toHaveScreenshot("state-loading-vendors.png", { fullPage: false });
    releaseHold?.();
    await expect(page.getByTestId("state-empty")).toBeVisible();

    vendorMode = "error";
    await page.goto("/vendors");
    await expect(page.getByTestId("state-error")).toBeVisible({ timeout: 10_000 });
    await expect(page).toHaveScreenshot("state-error-vendors.png", { fullPage: false });
    vendorMode = "pass";

    // 4) Forbidden state (Staff persona hitting Principal-gated /wealth renders explicit 403 state-forbidden)
    const staffRes = await request.post("http://localhost:28080/api/dev/token", {
      data: { email: "siti@kanzen.local", role: "staff" },
    });
    const { token: staffToken } = (await staffRes.json()) as { token: string };
    await page.evaluate((t) => {
      localStorage.setItem("kanzen.token", t);
      localStorage.setItem("kanzen.persona", JSON.stringify({ name: "Siti", email: "siti@kanzen.local", role: "staff" }));
    }, staffToken);
    await page.goto("/wealth");
    await expect(page.getByTestId("state-forbidden").first()).toBeVisible();
    await expect(page).toHaveScreenshot("state-forbidden-staff-wealth.png", { fullPage: false });
  });

  test("modal focus-trap, Escape, focus-return, and responsive mobile-preview shell", async ({ page }) => {
    await page.setViewportSize({ width: 1280, height: 800 });
    await page.goto("/documents");
    await expect(page.getByRole("heading", { name: "Documents" })).toBeVisible();

    const searchTrigger = page.getByRole("button", { name: "Search Kanzen" });
    await searchTrigger.focus();
    await searchTrigger.click();

    const palette = page.getByRole("dialog", { name: "Command palette" });
    await expect(palette).toBeVisible();
    await expect(palette.getByRole("textbox", { name: "Search" })).toBeFocused();
    await expect(page).toHaveScreenshot("state-modal-command-palette.png", { fullPage: false });

    await page.keyboard.press("Tab");
    const focusInside = await page.evaluate(() => {
      const dlg = document.querySelector('[role="dialog"]');
      return Boolean(dlg && dlg.contains(document.activeElement));
    });
    expect(focusInside).toBe(true);

    await page.keyboard.press("Escape");
    await expect(palette).toHaveCount(0);
    await expect(searchTrigger).toBeFocused();

    const previewToggle = page.getByTestId("mobile-preview-toggle");
    await previewToggle.click();
    await expect(page.getByTestId("mobile-preview-frame")).toBeVisible();
    await expect(page).toHaveScreenshot("state-responsive-mobile-preview.png", { fullPage: false });

    await previewToggle.click();
    await expect(page.getByTestId("app-shell")).toBeVisible();
  });

  test("Web Vitals & route performance budgets across Dashboard, Inventory, and Finance", async ({ page }) => {
    for (const [route, heading] of [
      ["/", /Good (morning|afternoon|evening)/],
      ["/inventory", /^Inventory$/],
      ["/finance", /Bills, expenses/],
    ] as const) {
      const start = Date.now();
      await page.goto(route);
      await expect(page.getByRole("heading", { name: heading }).first()).toBeVisible();
      const routeInteractiveMs = Date.now() - start;

      const metrics = await page.evaluate(() => {
        const nav = performance.getEntriesByType("navigation")[0] as PerformanceNavigationTiming | undefined;
        const fcp = performance.getEntriesByName("first-contentful-paint")[0]?.startTime ?? 0;
        const cls = performance
          .getEntriesByType("layout-shift")
          .reduce((acc, entry) => {
            const ls = entry as PerformanceEntry & { hadRecentInput?: boolean; value?: number };
            return ls.hadRecentInput ? acc : acc + (ls.value ?? 0);
          }, 0);
        return {
          fcpMs: Math.round(fcp),
          domInteractiveMs: Math.round(nav?.domInteractive ?? 0),
          cls: Number(cls.toFixed(4)),
        };
      });

      expect(metrics.fcpMs, `${route} FCP (${metrics.fcpMs}ms) exceeded 2500ms budget`).toBeLessThan(2500);
      expect(metrics.domInteractiveMs, `${route} DOMInteractive (${metrics.domInteractiveMs}ms) exceeded 3000ms budget`).toBeLessThan(3000);
      expect(metrics.cls, `${route} CLS (${metrics.cls}) exceeded 0.10 budget`).toBeLessThan(0.1);
      expect(routeInteractiveMs, `${route} heading settle (${routeInteractiveMs}ms) exceeded 5000ms budget`).toBeLessThan(5000);
    }
  });
});
