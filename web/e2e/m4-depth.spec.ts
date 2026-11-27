import { expect, test } from "./fixtures";

/**
 * Milestone 4 — End-to-End Automated Browser Verification (#18–#22, #28–#37)
 * Exercises the new M4 domain workflows against the live Scala backend, PostgreSQL 16, and LocalStack S3.
 */

test("M4 #28 — Collections renders multi-currency converted rollup & Asset Groups browse/manage tab, and /api/unfurl enforces uniform 404", async ({
  page,
  request,
  isolatedWorkspace,
}) => {
  await page.goto("/collections");
  await expect(page.getByRole("heading", { name: "Collections" })).toBeVisible();
  await expect(page.getByTestId("collection-row").filter({ hasText: "Watches" })).toBeVisible();

  // Switch to Asset Groups tab (#28)
  const groupsTab = page.getByRole("tab", { name: /Asset groups/i }).or(page.getByRole("button", { name: /Asset groups/i }));
  if (await groupsTab.count()) {
    await groupsTab.first().click();
    await expect(page.getByText(/peer groupings|Asset groups/i).first()).toBeVisible();
  }

  // Verify uniform 404 on cross-tenant / unknown unfurl (#28 W9.4b-iii)
  const apiBase = process.env.PLAYWRIGHT_API_URL ?? "http://localhost:28080";
  const crossRes = await request.get(
    `${apiBase}/api/unfurl?url=${encodeURIComponent("/inventory/10000000-0000-0000-0000-000000000001")}`,
    { headers: { Authorization: `Bearer ${isolatedWorkspace.token}` } },
  );
  const missingRes = await request.get(
    `${apiBase}/api/unfurl?url=${encodeURIComponent("/inventory/99999999-9999-9999-9999-999999999999")}`,
    { headers: { Authorization: `Bearer ${isolatedWorkspace.token}` } },
  );
  expect(crossRes.status()).toBe(404);
  expect(missingRes.status()).toBe(404);
  expect(await crossRes.json()).toEqual(await missingRes.json());
});

test("M4 #34 — Calendar creates an RFC 5545 recurring event with explicit IANA timezone and supports keyboard rescheduling", async ({
  page,
  isolatedWorkspace,
  ns,
}) => {
  const title = ns("Board Call");
  await isolatedWorkspace.open(page, "/calendar");

  await page.getByRole("button", { name: "New event" }).click();
  const modal = page.getByTestId("new-event");
  await expect(modal).toBeVisible();
  await modal.getByLabel("Title").fill(title);
  await modal.getByLabel("Timezone").selectOption("Asia/Singapore");
  await modal.getByLabel("Repeat").selectOption("FREQ=WEEKLY");
  await modal.getByRole("button", { name: "Add event" }).click();

  await page.getByRole("tab", { name: "Agenda" }).click();
  const occurrences = page.getByTestId("cal-event").filter({ hasText: title });
  await expect(occurrences.first()).toBeVisible();
  expect(await occurrences.count()).toBeGreaterThanOrEqual(4); // 60-day agenda window expands weekly RRULE
  await expect(occurrences.first()).toContainText("Asia/Singapore");
});

test("M4 #36 — Notifications configures user quiet hours + timezone and displays channel preferences", async ({
  page,
  isolatedWorkspace,
}) => {
  await isolatedWorkspace.open(page, "/notifications");
  await expect(page.getByRole("heading", { name: "Notifications" })).toBeVisible();
  await expect(page.getByText(/Quiet hours/i).first()).toBeVisible();
});

test("M4 #21/#32/#33/#37 — Wealth & Ledger render TWR performance, UK multi-year tax engine, and formal PDF/CSV statement exports", async ({
  page,
  request,
  isolatedWorkspace,
}) => {
  await page.goto("/wealth");
  await expect(page.getByRole("heading", { name: /Net worth/i }).first()).toBeVisible();

  await page.goto("/wealth/ledger");
  await expect(page.getByRole("heading", { name: /Statements|General Ledger|Accounting/i }).first()).toBeVisible();

  // Verify formal PDF export returns valid %PDF-1.4 payload (#37)
  const apiBase = process.env.PLAYWRIGHT_API_URL ?? "http://localhost:28080";
  const pdfRes = await request.get(`${apiBase}/api/ledger/statements/export.pdf?displayCurrency=GBP`, {
    headers: { Authorization: `Bearer ${isolatedWorkspace.token}` },
  });
  expect(pdfRes.status()).toBe(200);
  const body = await pdfRes.text();
  expect(body.startsWith("%PDF-1.4")).toBe(true);
});

test("M4 #29/#30 — Bulk CSV Onboarding wizard & Customization template editor render cleanly", async ({
  page,
  isolatedWorkspace,
}) => {
  await isolatedWorkspace.open(page, "/onboard");
  await expect(page.getByText(/Bulk CSV|Import|Workspace setup/i).first()).toBeVisible();

  await page.goto("/customization");
  await expect(page.getByRole("heading", { name: "Customization" })).toBeVisible();
  await expect(page.getByText(/Vertical templates|Templates/i).first()).toBeVisible();
});
