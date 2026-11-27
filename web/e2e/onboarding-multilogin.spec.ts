import { test, expect } from "./fixtures";

// Unauthenticated clean browser state — verifies the real Google (`https://accounts.google.com/o/oauth2/v2/auth`)
// and Cognito/Apple OAuth2 PKCE redirects, multi-login linking, member invite, and member multi-provider login setup.
test.use({ storageState: { cookies: [], origins: [] } });

test("founder creates workspace, links Google via real https://accounts.google.com/o/oauth2/v2/auth PKCE redirect, invites a member, and member configures Google + Apple logins", async ({
  page,
  request,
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

  // Track which real external OAuth URLs the browser navigated to, and simulate the external IdP callback boundary
  let activeIdpAccount = { email: founderAutoGmail, provider: "Google" };
  let useCognitoHostedForApple = false;
  const externalNavigations: string[] = [];

  await page.route("**/api/auth/oauth/config", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify(
        useCognitoHostedForApple
          ? {
              cognitoHostedDomain: "https://kanzen-e2e.auth.eu-west-1.amazoncognito.com",
              cognitoClientId: "e2e-cognito-client",
              googleClientId: "e2e-google-client.apps.googleusercontent.com",
              appleClientId: null,
            }
          : {
              cognitoHostedDomain: null,
              cognitoClientId: null,
              googleClientId: "e2e-google-client.apps.googleusercontent.com",
              appleClientId: null,
            },
      ),
    });
  });

  // Intercept actual external navigation to Google's OAuth 2.0 Account Chooser (`https://accounts.google.com/o/oauth2/v2/auth`)
  await page.route("https://accounts.google.com/o/oauth2/v2/auth**", async (route) => {
    const reqUrl = route.request().url();
    externalNavigations.push(reqUrl);
    const parsed = new URL(reqUrl);
    const redirectUri = parsed.searchParams.get("redirect_uri")!;
    const state = parsed.searchParams.get("state")!;
    const cb = `${redirectUri}?code=google-auth-code-${Date.now()}&state=${encodeURIComponent(state)}`;
    await route.fulfill({
      status: 200,
      contentType: "text/html",
      body: `<!doctype html><script>window.location.replace(${JSON.stringify(cb)});</script>`,
    });
  });

  await page.route("**/api/auth/oauth/exchange", async (route) => {
    const minted = await request.post("http://localhost:28080/api/dev/token", {
      data: {
        email: activeIdpAccount.email,
        role: "staff",
        provider: activeIdpAccount.provider,
      },
    });
    const { token } = (await minted.json()) as { token: string };
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({
        idToken: token,
        provider: "google",
        email: activeIdpAccount.email,
      }),
    });
  });

  // Intercept external AWS Cognito Hosted UI (`https://kanzen-e2e.auth.eu-west-1.amazoncognito.com`) for Sign in with Apple
  await page.route("https://kanzen-e2e.auth.eu-west-1.amazoncognito.com/oauth2/authorize**", async (route) => {
    const reqUrl = route.request().url();
    externalNavigations.push(reqUrl);
    const parsed = new URL(reqUrl);
    const redirectUri = parsed.searchParams.get("redirect_uri")!;
    const state = parsed.searchParams.get("state")!;
    const cb = `${redirectUri}?code=cognito-apple-code-${Date.now()}&state=${encodeURIComponent(state)}`;
    await route.fulfill({
      status: 200,
      contentType: "text/html",
      body: `<!doctype html><script>window.location.replace(${JSON.stringify(cb)});</script>`,
    });
  });

  await page.route("https://kanzen-e2e.auth.eu-west-1.amazoncognito.com/oauth2/token", async (route) => {
    const minted = await request.post("http://localhost:28080/api/dev/token", {
      data: {
        email: activeIdpAccount.email,
        role: "staff",
        provider: activeIdpAccount.provider,
      },
    });
    const { token } = (await minted.json()) as { token: string };
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({
        id_token: token,
        access_token: token,
        token_type: "Bearer",
        expires_in: 3600,
      }),
    });
  });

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

  // 2. Clicking "Connect Google" redirects the browser directly to https://accounts.google.com/o/oauth2/v2/auth!
  activeIdpAccount = { email: founderAutoGmail, provider: "Google" };
  await page.getByTestId("link-google").click();
  await expect(page).toHaveURL(/\/onboard\?linked=1$/);
  await expect(page.getByTestId("connected-identity-google")).toBeVisible();

  expect(externalNavigations.length).toBe(1);
  const firstGoogleUrl = new URL(externalNavigations[0]);
  expect(firstGoogleUrl.origin).toBe("https://accounts.google.com");
  expect(firstGoogleUrl.pathname).toBe("/o/oauth2/v2/auth");
  expect(firstGoogleUrl.searchParams.get("prompt")).toBe("select_account");
  expect(firstGoogleUrl.searchParams.get("code_challenge_method")).toBe("S256");

  // Advance Step 1 (verify_email) -> Step 2 (workspace) -> Step 3 (first_property)
  await page.getByTestId("step-primary").click();
  await expect(page.getByRole("heading", { name: "Connect Google Workspace" })).toBeVisible();
  await page.getByTestId("step-skip").click();

  await expect(page.getByRole("heading", { name: "Add your first property" })).toBeVisible();
  await page.getByLabel("Property name").fill("Kensington Townhouse");
  await page.getByLabel("Street address or city").fill("Kensington Palace Gardens, London W8");
  await page.getByTestId("step-primary").click();

  // 3. Step 4 (initial_people): Founder invites Clara Vance as a Manager of the workspace
  await expect(page.getByRole("heading", { name: "Invite your team" })).toBeVisible();
  await page.getByTestId("invite-name-input").fill("Clara Vance");
  await page.getByTestId("invite-email-input").fill(memberWorkEmail);
  await page.getByTestId("invite-role-select").selectOption("manager");
  await page.getByTestId("send-workspace-invite").click();

  await expect(page.getByTestId(`workspace-member-${memberWorkEmail}`)).toBeVisible();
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

  // 4. Founder signs out and signs back in via 1-click Google redirect (https://accounts.google.com/o/oauth2/v2/auth)!
  await page.getByRole("button", { name: "Sign out" }).click();
  await expect(page.getByTestId("dev-login")).toBeVisible();

  await page.getByTestId("sso-google").click();
  await expect(page.getByTestId("sidebar-account-link")).toContainText("Founder Kensington");
  expect(new URL(externalNavigations[1]).origin).toBe("https://accounts.google.com");

  await page.getByRole("button", { name: "Sign out" }).click();
  await expect(page.getByTestId("dev-login")).toBeVisible();

  // 5. Invited member Clara opens her invite link and clicks "Accept & continue with Google" -> https://accounts.google.com!
  activeIdpAccount = { email: memberGoogleEmail, provider: "Google" };
  await page.goto(inviteHref!);
  await expect(page.getByTestId("accept-invite-card")).toBeVisible();
  await page.getByTestId("accept-with-google").click();

  // Clara lands in /account?welcome=1 as Manager of the workspace
  await expect(page).toHaveURL(/\/account\?welcome=1$/);
  await expect(page.getByTestId("account-welcome-banner")).toBeVisible();
  await expect(page.getByTestId("sidebar-account-link")).toContainText("Clara Vance");
  await expect(page.getByTestId("connected-identity-google")).toBeVisible();
  expect(new URL(externalNavigations[2]).origin).toBe("https://accounts.google.com");

  // 6. Clara connects Apple Hide My Email via Cognito Hosted UI OAuth redirect, signs out, and signs back in with Apple!
  useCognitoHostedForApple = true;
  activeIdpAccount = { email: memberAppleEmail, provider: "SignInWithApple" };
  await page.getByTestId("link-apple").click();

  await expect(page).toHaveURL(/\/account\?linked=1$/);
  await expect(page.getByTestId("connected-identity-apple")).toBeVisible();

  await page.getByRole("button", { name: "Sign out" }).click();
  await expect(page.getByTestId("dev-login")).toBeVisible();

  await page.getByTestId("sso-apple").click();
  await expect(page.getByTestId("sidebar-account-link")).toContainText("Clara Vance");
  await page.goto("/properties");
  await expect(page.getByText("Kensington Townhouse")).toBeVisible();
});
