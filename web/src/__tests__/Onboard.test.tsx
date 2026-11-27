import { describe, it, expect, vi, beforeEach } from "vitest";
import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router-dom";
import { Onboard } from "../pages/Onboard";

const getSetupState = vi.fn();
const advanceSetup = vi.fn();
const createProperty = vi.fn().mockResolvedValue({ id: "p1" });
const navigate = vi.fn();

const listImportBatches = vi.fn().mockResolvedValue([]);
const uploadImportCsv = vi.fn();
const applyImportMapping = vi.fn();
const updateImportRow = vi.fn();
const commitImportBatch = vi.fn();
const undoImportBatch = vi.fn();

const listAssets = vi.fn().mockResolvedValue([]);
const listGroups = vi.fn().mockResolvedValue([]);
const listRestructureOps = vi.fn().mockResolvedValue([]);
const reallocateAssets = vi.fn();

vi.mock("../state/AuthContext", () => ({ useAuth: () => ({ token: "t" }) }));
vi.mock("react-router-dom", async () => {
  const actual = await vi.importActual<typeof import("react-router-dom")>("react-router-dom");
  return { ...actual, useNavigate: () => navigate };
});
vi.mock("../services/tenants", async () => {
  const actual = await vi.importActual<typeof import("../services/tenants")>("../services/tenants");
  return { ...actual, getSetupState: () => getSetupState(), advanceSetup: (s: string) => advanceSetup(s) };
});
vi.mock("../services/properties", () => ({
  createProperty: (...a: unknown[]) => createProperty(...a),
  listProperties: vi.fn().mockResolvedValue([]),
}));
vi.mock("../services/identities", () => ({
  getMyIdentities: vi.fn().mockResolvedValue({
    identities: [
      {
        id: "id-1",
        provider: "cognito_native",
        providerLabel: "Workspace email",
        emailAtLink: "founder@kanzen.family",
        displayLabel: null,
        emailVerified: true,
        createdAt: "2026-11-27T00:00:00Z",
        lastUsedAt: "2026-11-27T00:00:00Z",
        isCurrent: true,
      },
    ],
    availableProviders: [],
    canUnlink: false,
  }),
  linkMyIdentity: vi.fn(),
  unlinkMyIdentity: vi.fn(),
}));
vi.mock("../services/workspaceUsers", () => ({
  listWorkspaceUsers: vi.fn().mockResolvedValue([]),
  inviteWorkspaceUser: vi.fn(),
  resendWorkspaceInvite: vi.fn(),
  revokeWorkspaceInvite: vi.fn(),
}));
vi.mock("../services/workspace", () => ({
  getWorkspaceStatus: vi.fn().mockResolvedValue({
    connected: false,
    domain: null,
    validated: false,
    validationError: null,
  }),
  connectWorkspace: vi.fn(),
  provisionWorkspaceMailboxes: vi.fn(),
}));
vi.mock("../services/system", () => ({
  getTenantPreferences: vi.fn().mockResolvedValue({
    approvalThresholdGbpMinor: 150000,
    approvalThresholdSgdMinor: 250000,
    displayCurrency: "native",
    varianceFlagPct: 15,
    billReminderDays: 5,
    onepasswordVaults: [],
  }),
  updateTenantPreferences: vi.fn(),
}));
vi.mock("../services/onboarding", async () => {
  const actual = await vi.importActual<typeof import("../services/onboarding")>("../services/onboarding");
  return {
    ...actual,
    listImportBatches: (...a: unknown[]) => listImportBatches(...a),
    uploadImportCsv: (...a: unknown[]) => uploadImportCsv(...a),
    applyImportMapping: (...a: unknown[]) => applyImportMapping(...a),
    updateImportRow: (...a: unknown[]) => updateImportRow(...a),
    commitImportBatch: (...a: unknown[]) => commitImportBatch(...a),
    undoImportBatch: (...a: unknown[]) => undoImportBatch(...a),
  };
});
vi.mock("../services/assets", () => ({ listAssets: (...a: unknown[]) => listAssets(...a) }));
vi.mock("../services/groups", () => ({ listGroups: (...a: unknown[]) => listGroups(...a) }));
vi.mock("../services/restructure", async () => {
  const actual = await vi.importActual<typeof import("../services/restructure")>("../services/restructure");
  return {
    ...actual,
    listRestructureOps: (...a: unknown[]) => listRestructureOps(...a),
    reallocateAssets: (...a: unknown[]) => reallocateAssets(...a),
  };
});

function mount() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter>
        <Onboard />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe("F46 & #30 onboarding, bulk CSV import, and restructure", () => {
  beforeEach(() => {
    getSetupState.mockReset();
    advanceSetup.mockReset();
    createProperty.mockClear();
    navigate.mockClear();
    listImportBatches.mockReset().mockResolvedValue([]);
    uploadImportCsv.mockReset();
    applyImportMapping.mockReset();
    updateImportRow.mockReset();
    commitImportBatch.mockReset();
    undoImportBatch.mockReset();
    listAssets.mockReset().mockResolvedValue([
      { id: "a1", title: "Chair 1", maker: null, categoryId: null, trackingMode: "unique", quantity: 1, ownershipStatus: "owned", acquisitionCostMinor: 60000, acquisitionCurrency: "GBP", attributes: {} },
      { id: "a2", title: "Chair 2", maker: null, categoryId: null, trackingMode: "unique", quantity: 1, ownershipStatus: "owned", acquisitionCostMinor: 40000, acquisitionCurrency: "GBP", attributes: {} },
    ]);
    listGroups.mockReset().mockResolvedValue([{ id: "g1", name: "Dining Set", kind: "set", notes: null, memberCount: 0 }]);
    listRestructureOps.mockReset().mockResolvedValue([]);
    reallocateAssets.mockReset();
  });

  it("lands on the current step and advances on the primary action", async () => {
    getSetupState.mockResolvedValue({ currentStep: "verify_email", completed: false });
    advanceSetup.mockResolvedValue({ currentStep: "workspace", completed: false });
    mount();
    await waitFor(() => expect(screen.getByText("Verify your email")).toBeTruthy());
    fireEvent.click(screen.getByTestId("step-primary"));
    await waitFor(() => expect(advanceSetup).toHaveBeenCalledWith("verify_email"));
  });

  it("the first-property step creates a property before advancing", async () => {
    getSetupState.mockResolvedValue({ currentStep: "first_property", completed: false });
    advanceSetup.mockResolvedValue({ currentStep: "initial_people", completed: false });
    mount();
    await waitFor(() => expect(screen.getByText("Add your first property")).toBeTruthy());
    fireEvent.change(screen.getByLabelText("Property name"), { target: { value: "Wardian 5206" } });
    fireEvent.click(screen.getByTestId("step-primary"));
    await waitFor(() => expect(createProperty).toHaveBeenCalledTimes(1));
    expect(createProperty.mock.calls[0][0]).toMatchObject({ name: "Wardian 5206", jurisdiction: "uk", currency: "GBP" });
    await waitFor(() => expect(advanceSetup).toHaveBeenCalledWith("first_property"));
  });

  it("finishing the last step navigates to the dashboard", async () => {
    getSetupState.mockResolvedValue({ currentStep: "tour", completed: false });
    advanceSetup.mockResolvedValue({ currentStep: null, completed: true });
    mount();
    await waitFor(() => expect(screen.getByText(/You're ready/)).toBeTruthy());
    fireEvent.click(screen.getByTestId("step-primary"));
    await waitFor(() => expect(navigate).toHaveBeenCalledWith("/"));
  });

  it("stages CSV, validates mapping, requires human confirmation before commit, and supports undo", async () => {
    getSetupState.mockResolvedValue({ currentStep: null, completed: true });
    const baseBatch = {
      id: "b1",
      targetDomain: "assets",
      filename: "estate-import.csv",
      headers: ["title", "maker", "cost_minor", "currency"],
      columnMapping: { title: "title", maker: "maker", cost_minor: "cost_minor", currency: "currency" },
      status: "staged",
      summaryReport: {},
      idempotencyKey: null,
      createdBy: "u1",
      committedAt: null,
      undoneAt: null,
      createdAt: "2026-11-27T00:00:00Z",
    };
    const rows = [
      {
        id: "r1",
        batchId: "b1",
        rowNumber: 1,
        rawData: { title: "Royal Oak", maker: "AP", cost_minor: "4200000", currency: "GBP" },
        normalizedData: {},
        validationErrors: [],
        duplicateOfId: null,
        duplicateReason: null,
        resolution: "import" as const,
        committedEntityId: null,
      },
    ];
    uploadImportCsv.mockResolvedValue({ batch: baseBatch, rows, canonicalFields: ["title", "maker", "cost_minor", "currency"] });
    applyImportMapping.mockResolvedValue({
      batch: { ...baseBatch, status: "validated" },
      rows,
      canonicalFields: ["title", "maker", "cost_minor", "currency"],
    });
    commitImportBatch.mockResolvedValue({
      batch: {
        ...baseBatch,
        status: "committed",
        summaryReport: { importedCount: 1, updatedCount: 0, skippedCount: 0, totalCostMinorByCurrency: { GBP: 4200000 } },
      },
      alreadyCommitted: false,
    });
    undoImportBatch.mockResolvedValue({
      batch: { ...baseBatch, status: "undone", summaryReport: { importedCount: 1, revertedEntityCount: 1 } },
      revertedCount: 1,
    });

    mount();
    await screen.findByTestId("bulk-import-wizard");
    fireEvent.click(screen.getByTestId("stage-csv-btn"));
    await waitFor(() => expect(uploadImportCsv).toHaveBeenCalledTimes(1));

    fireEvent.click(await screen.findByTestId("apply-mapping-btn"));
    await waitFor(() => expect(applyImportMapping).toHaveBeenCalledTimes(1));

    // Commit button is disabled until explicit human confirmation checkbox is checked
    const commitBtn = await screen.findByTestId("commit-import-btn");
    expect(commitBtn).toBeDisabled();
    fireEvent.click(screen.getByLabelText(/I have reviewed all staged rows/));
    expect(commitBtn).not.toBeDisabled();
    fireEvent.click(commitBtn);
    await waitFor(() => expect(commitImportBatch).toHaveBeenCalledWith("t", "b1", { confirmed: true }));

    expect(await screen.findByTestId("import-audit-report")).toHaveTextContent("Imported: 1");
    fireEvent.click(screen.getByTestId("undo-import-btn"));
    await waitFor(() => expect(undoImportBatch).toHaveBeenCalledWith("t", "b1"));
  });

  it("enforces minor-unit basis conservation on asset restructure reallocation", async () => {
    getSetupState.mockResolvedValue({ currentStep: null, completed: true });
    reallocateAssets.mockResolvedValue({
      opId: "op-ra-1",
      totalMinor: 100000,
      currency: "GBP",
      allocations: [
        { assetId: "a1", beforeMinor: 60000, afterMinor: 50000, currency: "GBP" },
        { assetId: "a2", beforeMinor: 40000, afterMinor: 50000, currency: "GBP" },
      ],
    });

    mount();
    fireEvent.click(await screen.findByTestId("tab-restructure"));
    await screen.findByTestId("restructure-panel");
    fireEvent.click(screen.getByRole("tab", { name: "Reallocate cost basis" }));

    fireEvent.click(await screen.findByLabelText(/Chair 1/));
    fireEvent.click(screen.getByLabelText(/Chair 2/));
    expect(screen.getByTestId("basis-conservation-indicator")).toHaveTextContent("Conserved");

    // Break conservation -> button becomes disabled even when confirmed
    fireEvent.change(screen.getByLabelText("After minor units for Chair 1"), { target: { value: "70000" } });
    fireEvent.click(screen.getByLabelText("Confirm minor-unit basis reallocation"));
    expect(screen.getByTestId("basis-conservation-indicator")).toHaveTextContent("Mismatch");
    expect(screen.getByTestId("submit-reallocate-btn")).toBeDisabled();

    // Restore conservation (50000 + 50000 = 100000) -> executes!
    fireEvent.change(screen.getByLabelText("After minor units for Chair 1"), { target: { value: "50000" } });
    fireEvent.change(screen.getByLabelText("After minor units for Chair 2"), { target: { value: "50000" } });
    expect(screen.getByTestId("submit-reallocate-btn")).not.toBeDisabled();
    fireEvent.click(screen.getByTestId("submit-reallocate-btn"));
    await waitFor(() => expect(reallocateAssets).toHaveBeenCalledTimes(1));
  });
});
