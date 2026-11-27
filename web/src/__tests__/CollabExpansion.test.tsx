import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AuthProvider } from "../state/AuthContext";

vi.mock("../services/assets", () => ({
  getAsset: vi.fn(async () => ({
    id: "a1",
    title: "Royal Oak 15500ST",
    maker: "Audemars Piguet",
    categoryId: "c1",
    trackingMode: "unique",
    quantity: 1,
    ownershipStatus: "owned",
    custodyStatus: "in_house",
    acquisitionCostMinor: 1850000,
    acquisitionCurrency: "GBP",
    acquisitionDate: "2024-01-10",
    propertyName: "Wardian",
    locationName: "Vault",
    heroDocumentId: null,
    attributes: {},
  })),
  listCategories: vi.fn(async () => [{ id: "c1", name: "Watches" }]),
  getAssetTimeline: vi.fn(async () => ({ events: [], lifetimeCostMinor: 0 })),
  listWarranties: vi.fn(async () => []),
  getValuations: vi.fn(async () => []),
  getInsurance: vi.fn(async () => ({ insured: false, policyRef: null, insuredValueMinor: null })),
  getAssetHistory: vi.fn(async () => ({ location: [], custody: [] })),
  listAssets: vi.fn(async () => []),
  CUSTODY_STATUSES: ["in_house"],
}));
vi.mock("../services/categories", () => ({ listCategories: vi.fn(async () => [{ id: "c1", name: "Watches" }]) }));
vi.mock("../services/collections", () => ({ collectionsForAsset: vi.fn(async () => []) }));
vi.mock("../services/documents", () => ({ documentsFor: vi.fn(async () => []) }));
vi.mock("../services/tags", () => ({
  tagsForEntity: vi.fn(async () => []),
  listTags: vi.fn(async () => []),
}));
vi.mock("../services/groups", () => ({
  groupsForAsset: vi.fn(async () => []),
  listGroups: vi.fn(async () => []),
}));
vi.mock("../services/people", () => ({ listPeople: vi.fn(async () => []) }));
vi.mock("../services/collabInbox", () => ({
  linkedThreads: vi.fn(async () => []),
  getComments: vi.fn(async () => []),
  addComment: vi.fn(),
  editComment: vi.fn(),
  listCollabLinks: vi.fn(async () => []),
  searchCollabLinkTargets: vi.fn(async () => []),
  addCollabLink: vi.fn(),
  removeCollabLink: vi.fn(),
}));

import { AssetDetail } from "../pages/AssetDetail";
import { ReplyComposer } from "../components/ReplyComposer";

beforeEach(() => localStorage.setItem("kanzen.token", "t"));

describe("#39 — <CollabPanel> surface expansion & ReplyComposer sanitization", () => {
  it("mounts <CollabPanel> on AssetDetail Overview with cross-record link picker trigger", async () => {
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <AuthProvider>
          <MemoryRouter initialEntries={["/inventory/a1"]}>
            <Routes><Route path="/inventory/:id" element={<AssetDetail />} /></Routes>
          </MemoryRouter>
        </AuthProvider>
      </QueryClientProvider>,
    );

    expect(await screen.findByRole("heading", { name: "Royal Oak 15500ST" })).toBeInTheDocument();
    expect(await screen.findByTestId("collab-panel")).toBeInTheDocument();
    expect(screen.getByTestId("collab-link-open")).toBeInTheDocument();
  });

  it("ReplyComposer strips injected <script> and event handlers before sending HTML", async () => {
    const onSend = vi.fn();
    render(
      <ReplyComposer
        initialHtml={'<p>Safe text</p><script>window.__pwned = true;</script><img src="x" onerror="alert(1)" />'}
        sending={false}
        onSaveDraft={vi.fn()}
        onSend={onSend}
        onCancel={vi.fn()}
      />,
    );

    const sendBtn = await screen.findByTestId("reply-send");
    await waitFor(() => expect(sendBtn).not.toBeDisabled());
    fireEvent.click(sendBtn);

    await waitFor(() => expect(onSend).toHaveBeenCalledTimes(1));
    const sentHtml = onSend.mock.calls[0][0] as string;
    expect(sentHtml).toContain("Safe text");
    expect(sentHtml.toLowerCase()).not.toContain("<script");
    expect(sentHtml.toLowerCase()).not.toContain("onerror");
  });
});
