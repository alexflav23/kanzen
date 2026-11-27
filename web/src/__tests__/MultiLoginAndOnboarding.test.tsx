import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi } from "vitest";

const getMyIdentities = vi.fn();
const linkMyIdentity = vi.fn();
const unlinkMyIdentity = vi.fn();
const devToken = vi.fn();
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
    me: { userId: "u1", name: "Flavian", email: "flavian@workspace.test", role: "principal", colour: "indigo", permissions: [] },
    persona: null,
    can: () => true,
    setToken,
    refreshMe: vi.fn(),
  }),
}));

vi.mock("../services/auth", async (orig) => {
  const actual = await orig<typeof import("../services/auth")>();
  return {
    ...actual,
    devToken: (...args: unknown[]) => devToken(...args),
  };
});

vi.mock("../services/identities", () => ({
  getMyIdentities: (...args: unknown[]) => getMyIdentities(...args),
  linkMyIdentity: (...args: unknown[]) => linkMyIdentity(...args),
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
import { consumeOAuthState } from "../services/cognito";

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

describe("Multi-login identities, OAuth state guard, and workspace invitations", () => {
  beforeEach(() => {
    sessionStorage.clear();
    getMyIdentities.mockReset();
    linkMyIdentity.mockReset();
    unlinkMyIdentity.mockReset();
    devToken.mockReset();
    listWorkspaceUsers.mockReset();
    inviteWorkspaceUser.mockReset();
    previewWorkspaceInvite.mockReset();
    acceptWorkspaceInvite.mockReset();
    setToken.mockReset();
  });

  it("consumeOAuthState enforces CSRF state matching and preserves link/invite flow metadata", () => {
    sessionStorage.setItem(
      "kanzen.oauth.state",
      JSON.stringify({ state: "csrf-123", mode: "link", provider: "Google", returnTo: "/account" }),
    );
    expect(consumeOAuthState("wrong-state")).toBeNull();

    sessionStorage.setItem(
      "kanzen.oauth.state",
      JSON.stringify({ state: "csrf-456", mode: "link", provider: "Google", returnTo: "/account" }),
    );
    expect(consumeOAuthState("csrf-456")).toEqual({
      state: "csrf-456",
      mode: "link",
      provider: "Google",
      returnTo: "/account",
    });
  });

  it("disables Remove when only one sign-in method exists, and allows linking Google + Apple", async () => {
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
    devToken.mockResolvedValue("minted.google.jwt");
    linkMyIdentity.mockResolvedValue({
      id: "li-2",
      provider: "google",
      providerLabel: "Google",
      emailAtLink: "flavian.personal@gmail.com",
      displayLabel: "Personal Gmail",
      emailVerified: true,
      createdAt: "2026-11-27T09:05:00Z",
      lastUsedAt: "2026-11-27T09:05:00Z",
      isCurrent: false,
    });

    renderWithProviders(<SignInMethodsCard />);

    const removeNative = await screen.findByTestId("unlink-identity-cognito_native");
    expect(removeNative).toBeDisabled();

    fireEvent.click(screen.getByTestId("link-google"));
    const emailInput = await screen.findByTestId("federated-email-input");
    fireEvent.change(emailInput, { target: { value: "flavian.personal@gmail.com" } });
    fireEvent.change(screen.getByTestId("federated-label-input"), { target: { value: "Personal Gmail" } });
    fireEvent.click(screen.getByTestId("federated-submit"));

    await waitFor(() =>
      expect(devToken).toHaveBeenCalledWith("flavian.personal@gmail.com", "staff", { provider: "Google" }),
    );
    await waitFor(() =>
      expect(linkMyIdentity).toHaveBeenCalledWith("tok-1", {
        idToken: "minted.google.jwt",
        displayLabel: "Personal Gmail",
      }),
    );
    expect(await screen.findByTestId("identity-notice")).toHaveTextContent("Connected Google");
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

    renderWithProviders(<WorkspaceInvitePanel />);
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

  it("previews an invitation and accepts via Google federated sign-in", async () => {
    window.history.pushState({}, "", "/accept-invite?token=tok-xyz");
    previewWorkspaceInvite.mockResolvedValue({
      tenantName: "Vance Estate",
      tenantSlug: "vance-estate",
      displayName: "Clara Vance",
      email: "clara@vance.family",
      role: "manager",
      status: "pending",
      expiresAt: "2026-12-04T09:00:00Z",
    });
    devToken.mockResolvedValue("clara.google.jwt");
    acceptWorkspaceInvite.mockResolvedValue({
      accepted: true,
      userId: "u-clara",
      email: "clara@vance.family",
      role: "manager",
      tenantName: "Vance Estate",
      linkedProvider: "google",
      sessionToken: "clara.google.jwt",
    });

    renderWithProviders(<AcceptInvite />);
    expect(await screen.findByText("Join Vance Estate")).toBeInTheDocument();

    fireEvent.click(screen.getByTestId("accept-with-google"));
    const fedEmail = await screen.findByTestId("federated-email-input");
    fireEvent.change(fedEmail, { target: { value: "clara.personal@gmail.com" } });
    fireEvent.click(screen.getByTestId("federated-submit"));

    await waitFor(() =>
      expect(acceptWorkspaceInvite).toHaveBeenCalledWith({
        token: "tok-xyz",
        displayName: "Clara Vance",
        idToken: "clara.google.jwt",
      }),
    );
    expect(setToken).toHaveBeenCalledWith("clara.google.jwt");
  });
});
