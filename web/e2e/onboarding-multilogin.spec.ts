import { test, expect } from "./fixtures";

// Unauthenticated clean browser state — walks the full founder signup → multi-login linking → member invite → member multi-login journey.
test.use({ storageState: { cookies: [], origins: [] } });

test("founder creates workspace, links Google + Apple, invites a member, and invited member configures separate Google + Apple logins", async ({
  page,
}) => {
  const stamp = `${Date.now()}-${Math.random().toString(36).slice(2, 6)}`;
  const founderWorkEmail = `founder-${stamp}@kanzen-e2e.family`;
  const founderGoogleEmail = `founder.personal.${stamp}@gmail.com`;
  const founderAppleEmail = `founder.relay.${stamp}@privaterelay.appleid.com`;

  const memberWorkEmail = `clara-${stamp}@kanzen-e2e.family`;
  const memberGoogleEmail = `clara.personal.${stamp}@gmail.com`;
  const memberAppleEmail = `clara.iphone.${stamp}@privaterelay.appleid.com`;

  // 1. Founder creates a brand-new workspace from the sign-in screen and lands directly in /onboard
  await page.goto("/");
  await expect(page.getByTestId("dev-login")).toBeVisible();
  await expect(page.getByTestId("sso-google")).toBeVisible();
  await expect(page.getByTestId("sso-apple")).toBeVisible();

  await page.getByTestId("to-signup").click();
  await page.getByLabel("Workspace name").fill(`Kensington ${stamp.slice(-6)}`);
  await page.getByLabel("Your name").fill("Founder Kensington");
  await page.getByLabel("Your email").fill(founderWorkEmail);
  await page.getByTestId("signup-submit").click();

  await expect(page).toHaveURL(/\/onboard$/);
  await expect(page.getByTestId("onboard")).toBeVisible();
  await expect(page.getByText("Verify your email")).toBeVisible();

  // 2. Founder links BOTH Google (personal @gmail.com) AND Apple (@privaterelay.appleid.com) right in Step 1
  await expect(page.getByTestId("connected-identity-cognito_native")).toBeVisible();
  await expect(page.getByTestId("unlink-identity-cognito_native")).toBeDisabled();

  await page.getByTestId("link-google").click();
  await page.getByTestId("federated-email-input").fill(founderGoogleEmail);
  await page.getByTestId("federated-label-input").fill("Personal Gmail");
  await page.getByTestId("federated-submit").click();
  await expect(page.getByTestId("connected-identity-google")).toBeVisible();

  await page.getByTestId("link-apple").click();
  await page.getByTestId("federated-email-input").fill(founderAppleEmail);
  await page.getByTestId("federated-label-input").fill("Founder Apple ID");
  await page.getByTestId("federated-submit").click();
  await expect(page.getByTestId("connected-identity-apple")).toBeVisible();

  // Advance Step 1 (verify_email) -> Step 2 (workspace) -> Step 3 (first_property)
  await page.getByTestId("step-primary").click();
  await expect(page.getByText("Connect Google Workspace")).toBeVisible();
  await page.getByTestId("step-skip").click();

  await expect(page.getByText("Add your first property")).toBeVisible();
  await page.getByLabel("Property name").fill("Kensington Townhouse");
  await page.getByTestId("step-primary").click();

  // 3. Step 4 (initial_people): Founder invites Clara Vance as a Manager of the workspace
  await expect(page.getByText("Invite your team")).toBeVisible();
  await page.getByTestId("invite-name-input").fill("Clara Vance");
  await page.getByTestId("invite-email-input").fill(memberWorkEmail);
  await page.getByTestId("invite-role-select").selectOption("manager");
  await page.getByTestId("send-workspace-invite").click();

  await expect(page.getByTestId(`workspace-member-${memberWorkEmail}`)).toBeVisible();
  const inviteHref = await page.getByTestId("open-invite-link").getAttribute("href");
  expect(inviteHref).toMatch(/^\/accept-invite\?token=/);

  // Finish remaining onboarding steps (initial_people -> mailboxes -> optional_integrations -> tour)
  await page.getByTestId("step-primary").click();
  await expect(page.getByText("Set up operational mailboxes")).toBeVisible();
  await page.getByTestId("step-primary").click();
  await expect(page.getByText("Connect bank & market data")).toBeVisible();
  await page.getByTestId("step-primary").click();
  await expect(page.getByText(/You're ready/)).toBeVisible();
  await page.getByTestId("step-primary").click();
  await expect(page).toHaveURL(/\/$/);

  // 4. Founder signs out and signs back in using their linked Google account (@gmail.com != workspace email!)
  await page.getByRole("button", { name: "Sign out" }).click();
  await expect(page.getByTestId("dev-login")).toBeVisible();

  await page.getByTestId("sso-google").click();
  await page.getByTestId("federated-email-input").fill(founderGoogleEmail);
  await page.getByTestId("federated-submit").click();

  await expect(page.getByTestId("sidebar-account-link")).toContainText("Founder Kensington");
  await page.getByRole("button", { name: "Sign out" }).click();
  await expect(page.getByTestId("dev-login")).toBeVisible();

  // 5. Invited member Clara opens her invite link and accepts using her personal Google login
  await page.goto(inviteHref!);
  await expect(page.getByTestId("accept-invite-card")).toBeVisible();
  await expect(page.getByText(`Join Kensington ${stamp.slice(-6)}`)).toBeVisible();

  await page.getByTestId("accept-with-google").click();
  await page.getByTestId("federated-email-input").fill(memberGoogleEmail);
  await page.getByTestId("federated-submit").click();

  // Clara lands directly in /account?welcome=1 as Manager of the workspace
  await expect(page).toHaveURL(/\/account\?welcome=1$/);
  await expect(page.getByTestId("account-welcome-banner")).toBeVisible();
  await expect(page.getByTestId("sidebar-account-link")).toContainText("Clara Vance");
  await expect(page.getByTestId("connected-identity-google")).toBeVisible();

  // 6. Later, Clara attaches Apple Sign-In (with Hide My Email) to her own account, signs out, and signs back in with Apple!
  await page.getByTestId("link-apple").click();
  await page.getByTestId("federated-email-input").fill(memberAppleEmail);
  await page.getByTestId("federated-label-input").fill("Clara iPhone");
  await page.getByTestId("federated-submit").click();
  await expect(page.getByTestId("connected-identity-apple")).toBeVisible();

  await page.getByRole("button", { name: "Sign out" }).click();
  await expect(page.getByTestId("dev-login")).toBeVisible();

  await page.getByTestId("sso-apple").click();
  await page.getByTestId("federated-email-input").fill(memberAppleEmail);
  await page.getByTestId("federated-submit").click();

  // Clara is right back in her Kensington workspace with Kensington Townhouse visible!
  await expect(page.getByTestId("sidebar-account-link")).toContainText("Clara Vance");
  await page.goto("/properties");
  await expect(page.getByText("Kensington Townhouse")).toBeVisible();
});
