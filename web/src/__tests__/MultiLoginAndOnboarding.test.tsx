import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const getMyIdentities = vi.fn();
const unlinkMyIdentity = vi.fn();
const listWorkspaceUsers = vi.fn();
const inviteWorkspaceUser = vi.fn();
const previewWorkspaceInvite = vi.fn();
const acceptWorkspaceInvite = vi.fn();
const setToken = vi.fn();

vi.mock("../state/AuthContext", () => ({
  useAuth: () => ({
    token: "tok-1",
    role: "principal",
    impersonating: false,
    me: {
      userId: "u1",
      name: "Flavian",
      email: "flavian@workspace.test",
      role: "principal",
      colour: "indigo",
      permissions: [],
    },
    persona: null,
    can: () => true,
    setToken,
    refreshMe: vi.fn(),
  }),
}));

vi.mock("../services/identities", () => ({
  getMyIdentities: (...args: unknown[]) => getMyIdentities(...args),
  linkMyIdentity: vi.fn(),
  unlinkMyIdentity: (...args: unknown[]) => unlinkMyIdentity(...args),
}));

vi.mock("../services/workspaceUsers", () => ({
  listWorkspaceUsers: (...args: unknown[]) => listWorkspaceUsers(...args),
  inviteWorkspaceUser: (...args: unknown[]) => inviteWorkspaceUser(...args),
  resendWorkspaceInvite: vi.fn(),
  revokeWorkspaceInvite: vi.fn(),
  previewWorkspaceInvite: (...args: unknown[]) => previewWorkspaceInvite(...args),
  acceptWorkspaceInvite: (...args: unknown[]) => acceptWorkspaceInvite(...args),
}));

const listProperties = vi.fn();
vi.mock("../services/properties", () => ({
  listProperties: (...args: unknown[]) => listProperties(...args),
}));

import { SignInMethodsCard } from "../features/account/SignInMethodsCard";
import { WorkspaceInvitePanel } from "../features/account/WorkspaceInvitePanel";
import { AcceptInvite } from "../pages/AcceptInvite";
import { ThemeProvider } from "../theme/ThemeContext";
import { buildHostedAuthorizeUrl, consumeOAuthState } from "../services/cognito";

function renderWithProviders(node: React.ReactNode) {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <ThemeProvider>
        <MemoryRouter>{node}</MemoryRouter>
      </ThemeProvider>
    </QueryClientProvider>,
  );
}

let fetchSpy: { mockRestore: () => void } | null = null;

function mockOAuthConfig(cfg: {
  cognitoHostedDomain?: string | null;
  cognitoClientId?: string | null;
  googleClientId?: string | null;
  appleClientId?: string | null;
}) {
  fetchSpy?.mockRestore();
  fetchSpy = vi.spyOn(globalThis, "fetch").mockResolvedValue({
    ok: true,
    json: async () => ({
      cognitoHostedDomain: cfg.cognitoHostedDomain ?? null,
      cognitoClientId: cfg.cognitoClientId ?? null,
      googleClientId: cfg.googleClientId ?? null,
      appleClientId: cfg.appleClientId ?? null,
    }),
  } as Response);
}

describe("Multi-login real Google OAuth2 PKCE redirects, CSRF state guard, and workspace invitations", () => {
  beforeEach(() => {
    sessionStorage.clear();
    getMyIdentities.mockReset();
    unlinkMyIdentity.mockReset();
    listWorkspaceUsers.mockReset();
    inviteWorkspaceUser.mockReset();
    previewWorkspaceInvite.mockReset();
    acceptWorkspaceInvite.mockReset();
    setToken.mockReset();
    listProperties.mockReset();
    listProperties.mockResolvedValue([{ id: "prop-1", name: "Wardian" }]);
  });

  afterEach(() => {
    fetchSpy?.mockRestore();
    fetchSpy = null;
  });

  it("buildHostedAuthorizeUrl redirects directly to https://accounts.google.com/o/oauth2/v2/auth with PKCE S256 and prompt=select_account when GOOGLE_OAUTH_CLIENT_ID is configured", async () => {
    mockOAuthConfig({ googleClientId: "12345-test.apps.googleusercontent.com" });

    const urlStr = await buildHostedAuthorizeUrl("Google", { mode: "link", returnTo: "/onboard" });
    expect(urlStr).toBeTruthy();
    const u = new URL(urlStr!);
    expect(u.origin).toBe("https://accounts.google.com");
    expect(u.pathname).toBe("/o/oauth2/v2/auth");
    expect(u.searchParams.get("client_id")).toBe("12345-test.apps.googleusercontent.com");
    expect(u.searchParams.get("prompt")).toBe("select_account");
    expect(u.searchParams.get("code_challenge_method")).toBe("S256");
    const state = u.searchParams.get("state");
    expect(state).toBeTruthy();

    expect(consumeOAuthState("forged-state")).toBeNull();
  });

  it("never redirects to a fake local page when OAuth credentials are unset, surfacing clear .env setup instructions instead", async () => {
    mockOAuthConfig({});
    const assignSpy = vi.fn();
    Object.defineProperty(window, "location", {
      configurable: true,
      value: { ...window.location, origin: "http://localhost:23020", pathname: "/onboard", assign: assignSpy },
    });

    getMyIdentities.mockResolvedValue({
      identities: [
        {
          id: "li-1",
          provider: "cognito_native",
          providerLabel: "Workspace email",
          emailAtLink: "flavian@workspace.test",
          displayLabel: null,
          emailVerified: true,
          createdAt: "2026-11-27T09:00:00Z",
          lastUsedAt: "2026-11-27T09:00:00Z",
          isCurrent: true,
        },
      ],
      availableProviders: [],
      canUnlink: false,
    });

    renderWithProviders(<SignInMethodsCard variant="glass" />);
    await screen.findByTestId("unlink-identity-cognito_native");

    fireEvent.click(screen.getByTestId("link-google"));
    const alert = await screen.findByRole("alert");
    expect(alert.textContent).toContain("GOOGLE_OAUTH_CLIENT_ID");
    expect(assignSpy).not.toHaveBeenCalled();
  });

  it("disables Remove when only one sign-in method exists, and Connect Google redirects directly to accounts.google.com without an email modal", async () => {
    mockOAuthConfig({ googleClientId: "12345-test.apps.googleusercontent.com" });
    const assignSpy = vi.fn();
    Object.defineProperty(window, "location", {
      configurable: true,
      value: { ...window.location, origin: "http://localhost:23020", pathname: "/onboard", assign: assignSpy },
    });

    getMyIdentities.mockResolvedValue({
      identities: [
        {
          id: "li-1",
          provider: "cognito_native",
          providerLabel: "Workspace email",
          emailAtLink: "flavian@workspace.test",
          displayLabel: null,
          emailVerified: true,
          createdAt: "2026-11-27T09:00:00Z",
          lastUsedAt: "2026-11-27T09:00:00Z",
          isCurrent: true,
        },
      ],
      availableProviders: [],
      canUnlink: false,
    });

    renderWithProviders(<SignInMethodsCard variant="glass" />);

    const removeNative = await screen.findByTestId("unlink-identity-cognito_native");
    expect(removeNative).toBeDisabled();

    fireEvent.click(screen.getByTestId("link-google"));
    await waitFor(() => expect(assignSpy).toHaveBeenCalledTimes(1));
    const redirectTarget = String(assignSpy.mock.calls[0][0]);
    expect(redirectTarget).toMatch(/^https:\/\/accounts\.google\.com\/o\/oauth2\/v2\/auth\?/);
    expect(redirectTarget).toContain("client_id=12345-test.apps.googleusercontent.com");
    expect(redirectTarget).toContain("prompt=select_account");
    expect(screen.queryByRole("textbox")).not.toBeInTheDocument();
  });

  it("invites a workspace user and surfaces a copyable invite link", async () => {
    listWorkspaceUsers.mockResolvedValue([
      {
        id: "u1",
        displayName: "Flavian",
        email: "flavian@workspace.test",
        role: "principal",
        status: "active",
        colour: "indigo",
        propertyIds: [],
        providers: ["cognito_native", "google"],
        pendingInviteExpiresAt: null,
        createdAt: "2026-11-27T09:00:00Z",
      },
    ]);
    inviteWorkspaceUser.mockResolvedValue({
      user: {
        id: "u2",
        displayName: "Clara Vance",
        email: "clara@workspace.test",
        role: "manager",
        status: "invited",
        colour: "amber",
        propertyIds: ["prop-1"],
        providers: [],
        pendingInviteExpiresAt: "2026-12-04T09:00:00Z",
        createdAt: "2026-11-27T09:10:00Z",
      },
      invitePath: "/accept-invite?token=inv-tok-abc",
      expiresAt: "2026-12-04T09:00:00Z",
    });

    renderWithProviders(<WorkspaceInvitePanel variant="glass" />);
    expect(await screen.findByTestId("workspace-member-flavian@workspace.test")).toBeInTheDocument();

    fireEvent.change(screen.getByTestId("invite-name-input"), { target: { value: "Clara Vance" } });
    fireEvent.change(screen.getByTestId("invite-email-input"), { target: { value: "clara@workspace.test" } });
    fireEvent.click(screen.getByTestId("send-workspace-invite"));

    await waitFor(() =>
      expect(inviteWorkspaceUser).toHaveBeenCalledWith(
        "tok-1",
        expect.objectContaining({
          displayName: "Clara Vance",
          email: "clara@workspace.test",
          role: "manager",
        }),
      ),
    );
    expect(await screen.findByTestId("latest-invite-path")).toHaveTextContent("/accept-invite?token=inv-tok-abc");
  });

  it("previews an invitation and redirects directly to https://accounts.google.com/o/oauth2/v2/auth when clicking Accept with Google", async () => {
    mockOAuthConfig({ googleClientId: "12345-test.apps.googleusercontent.com" });
    const assignSpy = vi.fn();
    Object.defineProperty(window, "location", {
      configurable: true,
      value: {
        ...window.location,
        origin: "http://localhost:23020",
        pathname: "/accept-invite",
        search: "?token=tok-xyz",
        assign: assignSpy,
      },
    });

    previewWorkspaceInvite.mockResolvedValue({
      tenantName: "Vance Estate",
      tenantSlug: "vance-estate",
      displayName: "Clara Vance",
      email: "clara@vance.family",
      role: "manager",
      status: "pending",
      expiresAt: "2026-12-04T09:00:00Z",
    });

    renderWithProviders(<AcceptInvite />);
    expect(await screen.findByText("Join Vance Estate")).toBeInTheDocument();

    fireEvent.click(screen.getByTestId("accept-with-google"));
    await waitFor(() => expect(assignSpy).toHaveBeenCalledTimes(1));
    expect(String(assignSpy.mock.calls[0][0])).toMatch(/^https:\/\/accounts\.google\.com\/o\/oauth2\/v2\/auth\?/);
    expect(String(assignSpy.mock.calls[0][0])).toContain("prompt=select_account");
  });
});
