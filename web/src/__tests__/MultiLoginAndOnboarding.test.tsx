import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi } from "vitest";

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

vi.mock("../services/properties", () => ({
  listProperties: vi.fn().mockResolvedValue([{ id: "prop-1", name: "Wardian" }]),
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

describe("Multi-login OAuth2 PKCE redirects, CSRF state guard, and workspace invitations", () => {
  beforeEach(() => {
    sessionStorage.clear();
    getMyIdentities.mockReset();
    unlinkMyIdentity.mockReset();
    listWorkspaceUsers.mockReset();
    inviteWorkspaceUser.mockReset();
    previewWorkspaceInvite.mockReset();
    acceptWorkspaceInvite.mockReset();
    setToken.mockReset();
  });

  it("buildHostedAuthorizeUrl includes PKCE S256, state, identity_provider=Google, and prompt=select_account", async () => {
    const urlStr = await buildHostedAuthorizeUrl("Google", { mode: "link", returnTo: "/onboard" });
    expect(urlStr).toBeTruthy();
    const u = new URL(urlStr!);
    expect(u.pathname).toMatch(/\/oauth2\/authorize$/);
    expect(u.searchParams.get("identity_provider")).toBe("Google");
    expect(u.searchParams.get("prompt")).toBe("select_account");
    expect(u.searchParams.get("code_challenge_method")).toBe("S256");
    const state = u.searchParams.get("state");
    expect(state).toBeTruthy();

    expect(consumeOAuthState("forged-state")).toBeNull();
  });

  it("disables Remove when only one sign-in method exists, and Connect Google triggers immediate OAuth redirect without an email modal", async () => {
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
    expect(redirectTarget).toContain("/oauth2/authorize?");
    expect(redirectTarget).toContain("identity_provider=Google");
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

  it("previews an invitation and redirects to Google Account Chooser when clicking Accept with Google", async () => {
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
    expect(String(assignSpy.mock.calls[0][0])).toContain("identity_provider=Google");
    expect(String(assignSpy.mock.calls[0][0])).toContain("prompt=select_account");
  });
});
