import { test, expect } from "./fixtures";

// Unauthenticated clean browser state — walks the full founder signup → real OAuth2 PKCE Account Chooser redirect →
// multi-login linking → member invite → member OAuth2 PKCE Google + Apple login setup journey.
test.use({ storageState: { cookies: [], origins: [] } });

test("founder creates workspace, links Google + Apple via OAuth2 PKCE Account Chooser redirect, invites a member, and member configures Google + Apple logins", async ({
  page,
}) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  const stamp = `${Date.now()}-${Math.random().toString(36).slice(2, 6)}`;
  const handle = `founder${stamp.replace(/[^a-z0-9]/gi, "").slice(-8)}`.toLowerCase();
  const founderWorkEmail = `${handle}@kanzen-e2e.family`;
  const founderAutoGmail = `${handle}@gmail.com`;

  const memberHandle = `clara${stamp.replace(/[^a-z0-9]/gi, "").slice(-8)}`.toLowerCase();
  const memberWorkEmail = `${memberHandle}@kanzen-e2e.family`;
  const memberGoogleEmail = `${memberHandle}.personal@gmail.com`;
  const memberAppleEmail = `${memberHandle}.iphone@privaterelay.appleid.com`;

  // 1. Founder creates a brand-new workspace and lands directly in the full-screen dark-glass /onboard experience
  await page.goto("/");
  await page.evaluate(() => localStorage.setItem("kanzen-theme", "light"));
  await page.reload();
  await expect(page.getByTestId("dev-login")).toBeVisible();
  await page.getByTestId("to-signup").click();
  await page.getByLabel("Workspace name").fill(`Kensington ${stamp.slice(-6)}`);
  await page.getByLabel("Your name").fill("Founder Kensington");
  await page.getByLabel("Your email").fill(founderWorkEmail);
  await page.getByTestId("signup-submit").click();

  await expect(page).toHaveURL(/\/onboard$/);
  await expect(page.getByTestId("onboard")).toBeVisible();
  await expect(page.getByRole("heading", { name: "Verify your email" })).toBeVisible();

  // Capture screenshot of Step 1 (full-screen dark-glass modal) for visual inspection
  await page.screenshot({ path: "e2e/.artifacts/onboard-glass-step1.png" });

  // 2. Clicking "Connect Google" redirects the browser directly to the OAuth2 Account Chooser (NO in-app email modal!)
  await page.getByTestId("link-google").click();
  await expect(page.locator('[data-testid="oauth-account-chooser"]')).toBeVisible();
  await page.screenshot({ path: "e2e/.artifacts/oauth-google-chooser.png" });

  // One click on the founder's Google account card redirects to /auth/callback -> exchanges PKCE code -> returns to /onboard?linked=1
  await page.locator(`[data-email="${founderAutoGmail}"]`).click();
  await expect(page).toHaveURL(/\/onboard\?linked=1$/);
  await expect(page.getByTestId("connected-identity-google")).toBeVisible();

  // Advance Step 1 (verify_email) -> Step 2 (workspace) -> Step 3 (first_property)
  await page.getByTestId("step-primary").click();
  await expect(page.getByRole("heading", { name: "Connect Google Workspace" })).toBeVisible();
  await page.getByTestId("step-skip").click();

  await expect(page.getByRole("heading", { name: "Add your first property" })).toBeVisible();
  await page.getByLabel("Property name").fill("Kensington Townhouse");
  await page.getByLabel("Street address or city").fill("Kensington Palace Gardens, London W8");
  await page.screenshot({ path: "e2e/.artifacts/onboard-glass-step3-property.png" });
  await page.getByTestId("step-primary").click();

  // 3. Step 4 (initial_people): Founder invites Clara Vance as a Manager of the workspace
  await expect(page.getByRole("heading", { name: "Invite your team" })).toBeVisible();
  await page.getByTestId("invite-name-input").fill("Clara Vance");
  await page.getByTestId("invite-email-input").fill(memberWorkEmail);
  await page.getByTestId("invite-role-select").selectOption("manager");
  await page.getByTestId("send-workspace-invite").click();

  await expect(page.getByTestId(`workspace-member-${memberWorkEmail}`)).toBeVisible();
  await page.screenshot({ path: "e2e/.artifacts/onboard-glass-step4-invite.png" });
  const inviteHref = await page.getByTestId("open-invite-link").getAttribute("href");
  expect(inviteHref).toMatch(/^\/accept-invite\?token=/);

  // Finish remaining onboarding steps (initial_people -> mailboxes -> optional_integrations -> tour)
  await page.getByTestId("step-primary").click();
  await expect(page.getByRole("heading", { name: "Set up operational mailboxes" })).toBeVisible();
  await page.getByTestId("step-primary").click();
  await expect(page.getByRole("heading", { name: "Connect bank & market data" })).toBeVisible();
  await page.getByTestId("step-primary").click();
  await expect(page.getByRole("heading", { name: /You're ready/ })).toBeVisible();
  await page.getByTestId("step-primary").click();
  await expect(page).toHaveURL(/\/$/);

  // 4. Founder signs out and signs back in via 1-click Google Account Chooser redirect!
  await page.getByRole("button", { name: "Sign out" }).click();
  await expect(page.getByTestId("dev-login")).toBeVisible();

  await page.getByTestId("sso-google").click();
  await expect(page.locator('[data-testid="oauth-account-chooser"]')).toBeVisible();
  await page.locator(`[data-email="${founderAutoGmail}"]`).click();

  await expect(page.getByTestId("sidebar-account-link")).toContainText("Founder Kensington");
  await page.getByRole("button", { name: "Sign out" }).click();
  await expect(page.getByTestId("dev-login")).toBeVisible();

  // 5. Invited member Clara opens her invite link and clicks "Accept & continue with Google" -> OAuth Account Chooser!
  await page.goto(inviteHref!);
  await expect(page.getByTestId("accept-invite-card")).toBeVisible();
  await page.getByTestId("accept-with-google").click();
  await expect(page.locator('[data-testid="oauth-account-chooser"]')).toBeVisible();

  await page.getByTestId("oauth-use-another").click();
  await page.getByTestId("oauth-other-email-input").fill(memberGoogleEmail);
  await page.getByTestId("oauth-other-submit").click();

  // Clara lands in /account?welcome=1 as Manager of the workspace
  await expect(page).toHaveURL(/\/account\?welcome=1$/);
  await expect(page.getByTestId("account-welcome-banner")).toBeVisible();
  await expect(page.getByTestId("sidebar-account-link")).toContainText("Clara Vance");
  await expect(page.getByTestId("connected-identity-google")).toBeVisible();

  // 6. Clara connects Apple Hide My Email via OAuth redirect, signs out, and signs back in with Apple!
  await page.getByTestId("link-apple").click();
  await expect(page.locator('[data-testid="oauth-account-chooser"]')).toBeVisible();
  await page.getByTestId("oauth-use-another").click();
  await page.getByTestId("oauth-other-email-input").fill(memberAppleEmail);
  await page.getByTestId("oauth-other-submit").click();

  await expect(page).toHaveURL(/\/account\?linked=1$/);
  await expect(page.getByTestId("connected-identity-apple")).toBeVisible();

  await page.getByRole("button", { name: "Sign out" }).click();
  await expect(page.getByTestId("dev-login")).toBeVisible();

  await page.getByTestId("sso-apple").click();
  await expect(page.locator('[data-testid="oauth-account-chooser"]')).toBeVisible();
  await page.getByTestId("oauth-use-another").click();
  await page.getByTestId("oauth-other-email-input").fill(memberAppleEmail);
  await page.getByTestId("oauth-other-submit").click();

  await expect(page.getByTestId("sidebar-account-link")).toContainText("Clara Vance");
  await page.goto("/properties");
  await expect(page.getByText("Kensington Townhouse")).toBeVisible();
});
