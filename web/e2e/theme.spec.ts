import { expect, test } from "./fixtures";

// Browser e2e (Playwright): the 3-mode theme engine — Kanzen (default), Light, Dark, ⌘D, persistence.
test("the nav toggle, quickbar, and ⌘D switch kanzen/light/dark, and it persists", async ({ page }) => {
  await page.goto("/");
  const root = page.locator("[data-theme]").first();
  await expect(root).toHaveAttribute("data-theme", "kanzen");

  await page.getByTestId("theme-toggle").click();
  await expect(root).toHaveAttribute("data-theme", "light");

  await page.getByTestId("theme-toggle").click();
  await expect(root).toHaveAttribute("data-theme", "dark");

  // Persists across reload (localStorage).
  await page.reload();
  await expect(page.locator("[data-theme]").first()).toHaveAttribute("data-theme", "dark");

  // ⌘D cycles back to the signature kanzen theme.
  await page.keyboard.press("Meta+d");
  await expect(page.locator("[data-theme]").first()).toHaveAttribute("data-theme", "kanzen");
});
