import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi, type Mock } from "vitest";
import { AuthProvider } from "../state/AuthContext";

vi.mock("../services/roles", async (orig) => ({
  ...(await orig<typeof import("../services/roles")>()),
  getRoles: vi.fn(),
  getPermissions: vi.fn(),
  setPermission: vi.fn(),
  deletePermission: vi.fn(),
  createRole: vi.fn(),
  deleteRole: vi.fn(),
}));
vi.mock("../services/auth", async (orig) => ({
  ...(await orig<typeof import("../services/auth")>()),
  getMe: vi.fn(),
  impersonate: vi.fn(),
}));
// The builder is the default mode; stub its data calls so mounting it doesn't hit the network.
vi.mock("../services/rbac", () => ({
  listSets: vi.fn().mockResolvedValue([]),
  getCatalogue: vi.fn().mockResolvedValue([]),
  listTeams: vi.fn().mockResolvedValue([]),
  listUsers: vi.fn().mockResolvedValue([]),
}));
// The Integrations tab mounts the Workspace card (F44) → stub its status call so it doesn't hit the network.
vi.mock("../services/workspace", () => ({
  getWorkspaceStatus: vi.fn().mockResolvedValue({ connected: false, domain: null, validated: false, validationError: null }),
  connectWorkspace: vi.fn(),
}));
vi.mock("../services/properties", () => ({
  listProperties: vi.fn().mockResolvedValue([
    { id: "p-wardian", name: "Wardian", jurisdiction: "uk", defaultCurrency: "GBP", status: "active" },
    { id: "p-sg", name: "Singapore", jurisdiction: "sg", defaultCurrency: "SGD", status: "active" },
  ]),
}));
vi.mock("../services/people", () => ({
  listPeople: vi.fn().mockResolvedValue([]),
}));
const updateTenantPreferences = vi.fn().mockResolvedValue({
  approvalThresholdGbpMinor: 200000,
  approvalThresholdSgdMinor: 250000,
  displayCurrency: "native",
  varianceFlagPct: 15,
  billReminderDays: 5,
  onepasswordVaults: ["Wardian"],
});
vi.mock("../services/system", () => ({
  getSystemStatus: vi.fn().mockResolvedValue({
    integrations: [
      { key: "gmail", name: "Google Workspace · Gmail", status: "Not connected · 5 local mailbox(es)", state: "not_configured" },
      { key: "calendar", name: "Google Calendar", status: "Native household calendar · 4 event(s)", state: "local" },
      { key: "s3", name: "Document Evidence Store · S3", status: "12 document(s) stored", state: "local" },
      { key: "cognito", name: "AWS Cognito · Identity", status: "4 active user(s)", state: "local" },
    ],
    runtime: {
      tenantName: "The Carter household",
      tenantSlug: "default",
      environment: "local",
      postgresVersion: "PostgreSQL 16.4",
      schemaVersion: "Flyway v4.13.0",
      s3Bucket: "kanzen-documents",
      s3Region: "eu-west-1 (LocalStack)",
      authMode: "Cognito unconfigured · Local Demo Auth",
    },
    security: {
      authMode: "Cognito unconfigured · Local Demo Auth",
      mfaPolicy: "Pending AWS Cognito pool (SRP + TOTP)",
      activeUsers: 4,
      linkedIdentities: 0,
      auditEntries: 28,
      immutableDocuments: 12,
    },
  }),
  getTenantPreferences: vi.fn().mockResolvedValue({
    approvalThresholdGbpMinor: 150000,
    approvalThresholdSgdMinor: 250000,
    displayCurrency: "native",
    varianceFlagPct: 15,
    billReminderDays: 5,
    onepasswordVaults: ["Wardian"],
  }),
  updateTenantPreferences: (...args: unknown[]) => updateTenantPreferences(...args),
}));

import { Settings } from "../pages/Settings";
import { getRoles, getPermissions, setPermission, deletePermission, createRole, deleteRole } from "../services/roles";
import { getMe } from "../services/auth";

/** Matrix lives behind the "Advanced matrix" tab now (Builder is default). */
const toMatrix = async () => fireEvent.click(await screen.findByRole("tab", { name: "Advanced matrix" }));

const me = (perms: { resource: string; field: string | null; level: string }[]) => ({
  userId: "u1", name: "Flavian", email: "flavian@kanzen.local", role: "principal", permissions: perms, impersonatedBy: null,
});

const renderSettings = () =>
  render(
    <QueryClientProvider client={new QueryClient()}>
      <AuthProvider><MemoryRouter><Settings /></MemoryRouter></AuthProvider>
    </QueryClientProvider>,
  );

beforeEach(() => {
  localStorage.setItem("kanzen.token", "t");
  (getRoles as Mock).mockResolvedValue([
    { name: "principal", description: "Full", isSystem: true },
    { name: "staff", description: "Scoped", isSystem: true },
    { name: "Gardener", description: "Grounds", isSystem: false },
  ]);
  (getPermissions as Mock).mockResolvedValue([
    { role: "principal", resource: "*", field: null, level: "admin" },
    { role: "staff", resource: "asset", field: null, level: "none" },
  ]);
  (setPermission as Mock).mockReset().mockResolvedValue({ role: "staff", resource: "asset", field: null, level: "read" });
  (deletePermission as Mock).mockReset().mockResolvedValue({ ok: true });
  (createRole as Mock).mockReset().mockResolvedValue({ name: "Chef", description: null, isSystem: false });
  (deleteRole as Mock).mockReset().mockResolvedValue({ ok: true });
});

describe("Settings — role management", () => {
  it("admin sees the matrix; the principal root grant is locked", async () => {
    (getMe as Mock).mockResolvedValue(me([{ resource: "*", field: null, level: "admin" }]));
    renderSettings();
    expect(await screen.findByRole("heading", { name: "Roles & permissions" })).toBeInTheDocument();
    await toMatrix();
    // the protected root grant renders locked, not as an editable select
    expect(await screen.findByText(/admin 🔒/)).toBeInTheDocument();
    // an editable cell exists for staff · asset
    expect(screen.getByLabelText("staff · asset")).toBeInTheDocument();
  });

  it("changing a cell calls setPermission with the chosen level", async () => {
    (getMe as Mock).mockResolvedValue(me([{ resource: "*", field: null, level: "admin" }]));
    renderSettings();
    await toMatrix();
    const cell = await screen.findByLabelText("staff · asset");
    fireEvent.change(cell, { target: { value: "read" } });
    await waitFor(() =>
      expect(setPermission).toHaveBeenCalledWith("t", { role: "staff", resource: "asset", field: null, level: "read" }),
    );
  });

  it("clearing a cell to — deletes the rule", async () => {
    (getMe as Mock).mockResolvedValue(me([{ resource: "*", field: null, level: "admin" }]));
    renderSettings();
    await toMatrix();
    const cell = await screen.findByLabelText("staff · asset");
    fireEvent.change(cell, { target: { value: "" } });
    await waitFor(() => expect(deletePermission).toHaveBeenCalledWith("t", "staff", "asset", null));
  });

  it("the Integrations tab lists connected systems and the Preferences tab shows and saves the DB-backed financial policy", async () => {
    (getMe as Mock).mockResolvedValue(me([{ resource: "*", field: null, level: "admin" }]));
    renderSettings();
    fireEvent.click(await screen.findByRole("tab", { name: "Integrations" }));
    await waitFor(() => expect(screen.getAllByTestId("integration-row").length).toBeGreaterThan(3));
    expect(screen.getByText("Google Calendar")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("tab", { name: "Preferences" }));
    expect(await screen.findByText("Approval threshold · UK")).toBeInTheDocument();
    expect(screen.getAllByText(/Cognito/).length).toBeGreaterThan(0);

    fireEvent.change(screen.getByLabelText("Approval threshold UK in GBP"), { target: { value: "2000" } });
    fireEvent.click(screen.getByTestId("save-tenant-prefs"));
    await waitFor(() =>
      expect(updateTenantPreferences).toHaveBeenCalledWith(
        "t",
        expect.objectContaining({ approvalThresholdGbpMinor: 200000 }),
      ),
    );
  });

  it("a non-admin sees an administrators-only state, not the matrix", async () => {
    (getMe as Mock).mockResolvedValue(me([{ resource: "calendar", field: null, level: "read" }]));
    renderSettings();
    expect(await screen.findByText("Administrators only")).toBeInTheDocument();
    expect(screen.queryByText("Permission matrix")).not.toBeInTheDocument();
  });

  it("creating a role calls createRole with the name + description", async () => {
    (getMe as Mock).mockResolvedValue(me([{ resource: "*", field: null, level: "admin" }]));
    renderSettings();
    await toMatrix();
    fireEvent.change(await screen.findByLabelText("New role"), { target: { value: "Chef" } });
    fireEvent.change(screen.getByLabelText("Description (optional)"), { target: { value: "kitchen" } });
    fireEvent.click(screen.getByRole("button", { name: "Add role" }));
    await waitFor(() => expect(createRole).toHaveBeenCalledWith("t", "Chef", "kitchen"));
  });

  it("a custom role can be deleted (after confirm); system roles show no delete", async () => {
    (getMe as Mock).mockResolvedValue(me([{ resource: "*", field: null, level: "admin" }]));
    vi.spyOn(window, "confirm").mockReturnValue(true);
    renderSettings();
    await toMatrix();
    // system roles have no delete button; the custom "Gardener" does
    expect(screen.queryByLabelText("Delete role principal")).not.toBeInTheDocument();
    fireEvent.click(await screen.findByLabelText("Delete role Gardener"));
    await waitFor(() => expect(deleteRole).toHaveBeenCalledWith("t", "Gardener"));
  });

  it("Access & property scope cycles access level + per-grant property scope and saves staged changes", async () => {
    (getMe as Mock).mockResolvedValue(me([{ resource: "*", field: null, level: "admin" }]));
    renderSettings();
    fireEvent.click(await screen.findByRole("tab", { name: "Access & property scope" }));
    expect(await screen.findByTestId("access-scope-matrix")).toBeInTheDocument();

    // Cycle staff on Lists · grocery: none → read
    const accessBtn = await screen.findByLabelText("Access for staff on Lists · grocery");
    fireEvent.click(accessBtn);
    expect(accessBtn).toHaveTextContent("Read");

    // Scope chip now appears as "All"; clicking cycles to "Wardian"
    const scopeBtn = await screen.findByLabelText("Scope for staff on Lists · grocery");
    expect(scopeBtn).toHaveTextContent("All");
    fireEvent.click(scopeBtn);
    expect(scopeBtn).toHaveTextContent("Wardian");
    expect(screen.getByTestId("unsaved-perms")).toHaveTextContent("1 unsaved change");

    // Save persists both the level and the property scope on the grant
    fireEvent.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() =>
      expect(setPermission).toHaveBeenCalledWith("t", {
        role: "staff",
        resource: "list",
        field: null,
        level: "read",
        propertyIds: ["p-wardian"],
      }),
    );
  });
});
