import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter, Routes, Route } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AuthProvider } from "../state/AuthContext";

const mockSubmitLeave = vi.fn(async () => ({
  id: "lv-2",
  employmentRecordId: "3",
  startDate: "2026-10-01",
  endDate: "2026-10-03",
  leaveType: "annual",
  daysCount: 3,
  notes: "Family visit",
  status: "pending",
  requestedBy: "u1",
  requestedByName: "Flavian",
  reviewedBy: null,
  reviewedByName: null,
  reviewedAt: null,
  reviewNote: null,
  calendarEventId: null,
  createdAt: "2026-09-01T10:00:00Z",
}));

const mockReviewLeave = vi.fn(async () => ({
  id: "lv-1",
  employmentRecordId: "3",
  startDate: "2026-09-10",
  endDate: "2026-09-12",
  leaveType: "annual",
  daysCount: 3,
  notes: "Holiday",
  status: "approved",
  requestedBy: "u3",
  requestedByName: "Siti Rahmat",
  reviewedBy: "u1",
  reviewedByName: "Flavian",
  reviewedAt: "2026-09-02T10:00:00Z",
  reviewNote: null,
  calendarEventId: "cal-99",
  createdAt: "2026-09-01T10:00:00Z",
}));

const mockToggleItem = vi.fn(async () => ({
  id: "wf-1",
  employmentRecordId: "3",
  effectiveDate: "2026-11-30",
  status: "in_progress",
  deactivateAccount: true,
  notes: "Relocation",
  initiatedBy: "u1",
  initiatedByName: "Flavian",
  completedBy: null,
  completedByName: null,
  completedAt: null,
  createdAt: "2026-11-01T10:00:00Z",
  items: [
    {
      id: "it-1",
      workflowId: "wf-1",
      kind: "asset_return",
      title: "Return asset: House iPad",
      targetAssetId: "asset-1",
      targetAssetTitle: "House iPad",
      targetTaskId: null,
      targetTaskTitle: null,
      sortOrder: 0,
      completed: true,
      completedBy: "u1",
      completedByName: "Flavian",
      completedAt: "2026-11-02T10:00:00Z",
    },
  ],
}));

const mockCompleteOffboarding = vi.fn(async () => ({
  id: "wf-1",
  employmentRecordId: "3",
  effectiveDate: "2026-11-30",
  status: "completed",
  deactivateAccount: true,
  notes: "Relocation",
  initiatedBy: "u1",
  initiatedByName: "Flavian",
  completedBy: "u1",
  completedByName: "Flavian",
  completedAt: "2026-11-30T17:00:00Z",
  createdAt: "2026-11-01T10:00:00Z",
  items: [],
}));

const mockSetPersonPhoto = vi.fn(async (_id: string, _token: string | null, _docId: string | null) => ({}));
const mockRemovePersonPhoto = vi.fn(async (_id: string, _token: string | null) => ({}));

let currentPhotoUrl: string | null = null;

vi.mock("../services/auth", async (orig) => {
  const actual = await orig<typeof import("../services/auth")>();
  return {
    ...actual,
    getMe: vi.fn(async () => ({
      userId: "u1",
      name: "Flavian",
      email: "flavian@kanzen.local",
      role: "principal",
      colour: "indigo",
      permissions: [{ resource: "*", field: null, level: "admin" }],
      impersonatedBy: null,
      photoUrl: null,
    })),
  };
});

vi.mock("../services/documents", async (orig) => {
  const actual = await orig<typeof import("../services/documents")>();
  return {
    ...actual,
    uploadDocument: vi.fn(async () => ({
      document: {
        id: "doc-avatar-1",
        name: "portrait-cropped.jpg",
        category: "photo",
        contentType: "image/jpeg",
        sizeBytes: 128,
        sha256: "abc",
        visibility: "household",
        source: "manual",
        propertyId: null,
        immutable: true,
        createdAt: "2026-09-01T00:00:00Z",
      },
      deduped: false,
    })),
  };
});

vi.mock("../services/people", async () => {
  const actual = await vi.importActual<typeof import("../services/people")>("../services/people");
  return {
    ...actual,
    getPerson: vi.fn(async () => ({
      id: "3",
      userId: "u3",
      name: "Siti Rahmat",
      role: "Housekeeper",
      jurisdiction: "sg",
      propertyId: null,
      permitExpiry: new Date(Date.now() + 50 * 86_400_000).toISOString().slice(0, 10),
      reviewDue: null,
      contractType: "Full-time",
      startDate: "2022-09-05",
      endDate: null,
      workPermitNo: "S1234567X",
      emergencyContacts: [{ name: "Ahmad Rahmat", relation: "Brother", phone: "+65 8123 4567" }],
      payrollRef: "DBS-PR-051",
      notes: "MOM Work Permit — renewal tracked via permit expiry.",
      colour: null,
      photoUrl: currentPhotoUrl,
      status: "active",
    })),
    setPersonPhoto: (id: string, token: string | null, docId: string | null) =>
      mockSetPersonPhoto(id, token, docId),
    removePersonPhoto: (id: string, token: string | null) => mockRemovePersonPhoto(id, token),
    listPersonLeave: vi.fn(async () => [
      {
        id: "lv-1",
        employmentRecordId: "3",
        startDate: "2026-09-10",
        endDate: "2026-09-12",
        leaveType: "annual",
        daysCount: 3,
        notes: "Holiday",
        status: "pending",
        requestedBy: "u3",
        requestedByName: "Siti Rahmat",
        reviewedBy: null,
        reviewedByName: null,
        reviewedAt: null,
        reviewNote: null,
        calendarEventId: null,
        createdAt: "2026-09-01T10:00:00Z",
      },
      {
        id: "lv-cal",
        employmentRecordId: "3",
        startDate: "2026-12-20",
        endDate: "2026-12-24",
        leaveType: "annual",
        daysCount: 5,
        notes: "Year-end",
        status: "approved",
        requestedBy: "u3",
        requestedByName: "Siti Rahmat",
        reviewedBy: "u1",
        reviewedByName: "Flavian",
        reviewedAt: "2026-09-02T10:00:00Z",
        reviewNote: null,
        calendarEventId: "cal-123",
        createdAt: "2026-09-01T10:00:00Z",
      },
    ]),
    submitPersonLeave: (..._args: unknown[]) => mockSubmitLeave(),
    reviewPersonLeave: (personId: string, leaveId: string, req: unknown, token: string | null) =>
      (mockReviewLeave as unknown as (...a: unknown[]) => Promise<unknown>)(personId, leaveId, req, token),
    listPersonOffboarding: vi.fn(async () => [
      {
        id: "wf-1",
        employmentRecordId: "3",
        effectiveDate: "2026-11-30",
        status: "in_progress",
        deactivateAccount: true,
        notes: "Relocation",
        initiatedBy: "u1",
        initiatedByName: "Flavian",
        completedBy: null,
        completedByName: null,
        completedAt: null,
        createdAt: "2026-11-01T10:00:00Z",
        items: [
          {
            id: "it-1",
            workflowId: "wf-1",
            kind: "asset_return",
            title: "Return asset: House iPad",
            targetAssetId: "asset-1",
            targetAssetTitle: "House iPad",
            targetTaskId: null,
            targetTaskTitle: null,
            sortOrder: 0,
            completed: true,
            completedBy: "u1",
            completedByName: "Flavian",
            completedAt: "2026-11-02T10:00:00Z",
          },
        ],
      },
    ]),
    togglePersonOffboardingItem: (..._args: unknown[]) => mockToggleItem(),
    completePersonOffboarding: (personId: string, wfId: string, token: string | null) =>
      (mockCompleteOffboarding as unknown as (...a: unknown[]) => Promise<unknown>)(personId, wfId, token),
    listPersonDocuments: vi.fn(async () => [
      {
        id: "hr-doc-1",
        name: "siti-mom-employment-contract.pdf",
        category: "contract",
        contentType: "application/pdf",
        sizeBytes: 4096,
        visibility: "hr_private",
        role: "contract",
        url: "https://blobs.example/contract.pdf",
        expiresInSeconds: 300,
        createdAt: "2026-09-01T10:00:00Z",
      },
    ]),
  };
});

vi.mock("../services/properties", () => ({ listProperties: vi.fn(async () => []) }));
vi.mock("../components/MediaGallery", () => ({ MediaGallery: () => <div data-testid="media-gallery" /> }));

import { PersonDetail } from "../pages/PersonDetail";

const renderDetail = () =>
  render(
    <MemoryRouter initialEntries={["/people/3"]}>
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <AuthProvider>
          <Routes><Route path="/people/:id" element={<PersonDetail />} /></Routes>
        </AuthProvider>
      </QueryClientProvider>
    </MemoryRouter>,
  );

beforeEach(() => {
  localStorage.setItem("kanzen.token", "t");
  currentPhotoUrl = null;
  vi.clearAllMocks();
});

describe("PersonDetail", () => {
  it("renders the rich HR record, leave calendar badges, offboarding checklist, and hr_private document badge", async () => {
    renderDetail();
    expect(await screen.findByTestId("person-name")).toHaveTextContent("Siti Rahmat");
    expect(screen.getByText("S1234567X")).toBeInTheDocument();
    expect(screen.getByText("Full-time")).toBeInTheDocument();
    expect(screen.getByText("DBS-PR-051")).toBeInTheDocument();
    expect(screen.getByTestId("emergency-contact")).toHaveTextContent("Ahmad Rahmat");
    expect(screen.getByText(/Permit · \d+d/)).toBeInTheDocument();
    expect(screen.getByText(/renewal tracked/)).toBeInTheDocument();
    expect(screen.getByTestId("media-gallery")).toBeInTheDocument();
    expect(screen.getByTestId("person-avatar-slot")).toHaveTextContent("SR");

    // Leave section with calendar indicator + approve action
    expect(await screen.findByText("On calendar")).toBeInTheDocument();
    fireEvent.click(screen.getByTestId("approve-leave-lv-1"));
    await waitFor(() => expect(mockReviewLeave).toHaveBeenCalledWith("3", "lv-1", { action: "approve" }, "t"));

    // Request leave modal
    fireEvent.click(screen.getByTestId("request-leave-btn"));
    expect(await screen.findByTestId("leave-request-modal")).toBeInTheDocument();
    fireEvent.change(screen.getByLabelText("Leave start date"), { target: { value: "2026-10-01" } });
    fireEvent.change(screen.getByLabelText("Leave end date"), { target: { value: "2026-10-03" } });
    fireEvent.change(screen.getByLabelText("Leave notes"), { target: { value: "Family visit" } });
    fireEvent.click(screen.getByRole("button", { name: "Submit request" }));
    await waitFor(() => expect(mockSubmitLeave).toHaveBeenCalled());

    // Offboarding checklist & completion
    expect(await screen.findByText("Return asset: House iPad")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "View asset →" })).toHaveAttribute("href", "/inventory/asset-1");
    fireEvent.click(screen.getByTestId("complete-offboarding-btn"));
    await waitFor(() => expect(mockCompleteOffboarding).toHaveBeenCalledWith("3", "wf-1", "t"));

    // HR Private document badge
    expect(await screen.findByText("siti-mom-employment-contract.pdf")).toBeInTheDocument();
    expect(screen.getByText("hr_private")).toBeInTheDocument();
  });

  it("opens the interactive crop & orient modal on photo selection, rotates/zooms, saves, and supports removal", async () => {
    currentPhotoUrl = "https://blobs.example/existing-avatar.jpg";
    renderDetail();
    expect(await screen.findByTestId("person-name")).toHaveTextContent("Siti Rahmat");

    // Remove existing photo
    fireEvent.click(screen.getByTestId("avatar-remove-btn"));
    await waitFor(() => expect(mockRemovePersonPhoto).toHaveBeenCalledWith("3", "t"));

    // Select a new photo -> opens Crop & Orient modal
    const fileInput = screen.getByLabelText("Choose photo for Siti Rahmat");
    const file = new File(["fake-jpeg-bytes"], "portrait.jpg", { type: "image/jpeg" });
    fireEvent.change(fileInput, { target: { files: [file] } });

    expect(await screen.findByTestId("avatar-crop-modal")).toBeInTheDocument();
    fireEvent.click(screen.getByLabelText("Rotate right 90 degrees"));
    fireEvent.change(screen.getByLabelText("Zoom"), { target: { value: "1.5" } });
    fireEvent.click(screen.getByTestId("avatar-crop-save"));

    await waitFor(() => expect(mockSetPersonPhoto).toHaveBeenCalledWith("3", "t", "doc-avatar-1"));
  });
});
