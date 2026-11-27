import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router-dom";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AuthProvider } from "../state/AuthContext";

const mocks = vi.hoisted(() => ({
  listProducts: vi.fn(),
  createProduct: vi.fn(),
  setStock: vi.fn(),
  markStockStatus: vi.fn(),
  getProductDetail: vi.fn(),
  updateProduct: vi.fn(),
  recordStockMovement: vi.fn(),
  addProductVendor: vi.fn(),
  updateProductVendor: vi.fn(),
  deleteProductVendor: vi.fn(),
  linkProductDocument: vi.fn(),
  unlinkProductDocument: vi.fn(),
  proposeProductListItem: vi.fn(),
  recordPurchaseEvent: vi.fn(),
  listReplenishmentSuggestions: vi.fn(),
  runReplenishmentScan: vi.fn(),
  reviewReplenishmentSuggestion: vi.fn(),
  listProperties: vi.fn(),
  listLocations: vi.fn(),
  listVendors: vi.fn(),
  listDocuments: vi.fn(),
  listTaxonomies: vi.fn(),
  listNodes: vi.fn(),
  searchBrands: vi.fn(),
  searchBrandModels: vi.fn(),
}));

vi.mock("../services/auth", async () => {
  const actual = await vi.importActual<typeof import("../services/auth")>("../services/auth");
  return {
    ...actual,
    getMe: vi.fn(async () => ({
      userId: "u-1",
      email: "user@kanzen.local",
      name: "Test User",
      role: "manager",
      permissions: [{ resource: "*", field: null, level: "admin" }],
      impersonatedBy: null,
      colour: null,
      photoUrl: null,
    })),
  };
});

vi.mock("../services/products", () => ({
  listProducts: mocks.listProducts,
  createProduct: mocks.createProduct,
  setStock: mocks.setStock,
  markStockStatus: mocks.markStockStatus,
  getProductDetail: mocks.getProductDetail,
  updateProduct: mocks.updateProduct,
  recordStockMovement: mocks.recordStockMovement,
  addProductVendor: mocks.addProductVendor,
  updateProductVendor: mocks.updateProductVendor,
  deleteProductVendor: mocks.deleteProductVendor,
  linkProductDocument: mocks.linkProductDocument,
  unlinkProductDocument: mocks.unlinkProductDocument,
  proposeProductListItem: mocks.proposeProductListItem,
  recordPurchaseEvent: mocks.recordPurchaseEvent,
  listReplenishmentSuggestions: mocks.listReplenishmentSuggestions,
  runReplenishmentScan: mocks.runReplenishmentScan,
  reviewReplenishmentSuggestion: mocks.reviewReplenishmentSuggestion,
}));

vi.mock("../services/properties", () => ({ listProperties: mocks.listProperties }));
vi.mock("../services/locations", () => ({ listLocations: mocks.listLocations }));
vi.mock("../services/vendors", () => ({ listVendors: mocks.listVendors }));
vi.mock("../services/documents", () => ({ listDocuments: mocks.listDocuments }));
vi.mock("../services/extensibility", () => ({
  listTaxonomies: mocks.listTaxonomies,
  listNodes: mocks.listNodes,
}));
vi.mock("../services/brands", () => ({
  searchBrands: mocks.searchBrands,
  searchBrandModels: mocks.searchBrandModels,
}));

import { Products } from "../pages/Products";

function fakeJwt(role: "principal" | "manager" | "staff"): string {
  const header = btoa(JSON.stringify({ alg: "HS256", typ: "JWT" }));
  const payload = btoa(JSON.stringify({ sub: `${role}@kanzen.local`, "custom:role": role }));
  return `${header}.${payload}.sig`;
}

const renderP = () =>
  render(
    <MemoryRouter>
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <AuthProvider>
          <Products />
        </AuthProvider>
      </QueryClientProvider>
    </MemoryRouter>,
  );

beforeEach(() => {
  vi.clearAllMocks();
  localStorage.setItem("kanzen.token", fakeJwt("manager"));

  mocks.listProducts.mockResolvedValue([
    {
      id: "p1",
      name: "Nespresso pods",
      stockStatus: "low",
      preferredSpec: "Arpeggio",
      unit: "box",
      vendor: "Nespresso",
      buyUrl: "https://x/y",
      needsReorder: true,
      propertyId: "prop-1",
      propertyName: "Wardian London",
      locationId: "loc-1",
      locationName: "Butler Pantry",
      taxonomyNodeName: "Beverages",
      currentQty: 1,
      minStockQty: 2,
      reorderQty: 6,
    },
    {
      id: "p2",
      name: "Dishwasher tablets",
      stockStatus: "in_stock",
      preferredSpec: "Finish",
      unit: "box",
      vendor: "Ocado",
      buyUrl: null,
      needsReorder: false,
      currentQty: 4,
    },
    {
      id: "p3",
      name: "Olive oil",
      stockStatus: "out",
      preferredSpec: "Frantoia",
      unit: "bottle",
      vendor: "Natoora",
      buyUrl: "https://n/o",
      needsReorder: true,
      currentQty: 0,
    },
  ]);

  mocks.listProperties.mockResolvedValue([
    {
      id: "prop-1",
      name: "Wardian London",
      jurisdiction: "uk",
      currency: "GBP",
      status: "active",
      rooms: 4,
      assets: 12,
      bills: 3,
      vendors: 2,
    },
  ]);
  mocks.listLocations.mockResolvedValue([
    { id: "loc-1", parentId: null, kind: "room", name: "Butler Pantry", floor: "G", area: null, notes: null },
  ]);
  mocks.listVendors.mockResolvedValue([]);
  mocks.listDocuments.mockResolvedValue([
    {
      id: "doc-1",
      name: "nespresso-spec.pdf",
      category: "manual",
      contentType: "application/pdf",
      sizeBytes: 1024,
      sha256: "abc",
      visibility: "household",
      source: "manual",
      propertyId: "prop-1",
      immutable: true,
      createdAt: "2026-11-01T10:00:00Z",
    },
  ]);
  mocks.listTaxonomies.mockResolvedValue([
    { id: "tax-1", name: "Household Supplies", appliesTo: "product", isSystem: false },
  ]);
  mocks.listNodes.mockResolvedValue([{ id: "node-1", parentId: null, name: "Beverages" }]);
  mocks.searchBrands.mockResolvedValue([]);
  mocks.searchBrandModels.mockResolvedValue([]);

  mocks.listReplenishmentSuggestions.mockResolvedValue([
    {
      id: "sug-1",
      productId: "p1",
      productName: "Nespresso pods",
      propertyId: "prop-1",
      propertyName: "Wardian London",
      locationName: "Butler Pantry",
      preferredVendorName: "Nespresso",
      preferredBuyUrl: "https://x/y",
      triggerKind: "cadence_scan",
      predictedDueOn: "2026-11-28",
      cadenceDays: 14,
      confidence: 0.88,
      evidence: {
        regime: "outlier_trimmed",
        sampleSize: 5,
        observedIntervalsDays: [14, 14, 180, 14],
        outlierNote: "Trimmed 1 irregular gap(s) (180d) from cadence.",
        explanation: "Learned 14d cadence from 5 purchases (median 14d).",
      },
      status: "pending",
      deferredUntil: null,
      overrideCadenceDays: null,
      targetListId: null,
      targetListName: null,
      createdListItemId: null,
      reviewedBy: null,
      reviewedAt: null,
      createdAt: "2026-11-26T10:00:00Z",
    },
  ]);

  mocks.getProductDetail.mockResolvedValue({
    product: {
      id: "p1",
      name: "Nespresso pods",
      stockStatus: "low",
      preferredSpec: "Arpeggio",
      unit: "box",
      vendor: "Nespresso",
      buyUrl: "https://x/y",
      needsReorder: true,
      propertyId: "prop-1",
      propertyName: "Wardian London",
      locationId: "loc-1",
      locationName: "Butler Pantry",
      taxonomyNodeId: "node-1",
      taxonomyNodeName: "Beverages",
      preferredVendorId: null,
      brandId: null,
      brandName: "Nespresso",
      currentQty: 1,
      minStockQty: 2,
      reorderQty: 6,
      manualCadenceDays: 14,
    },
    attributes: {},
    vendors: [
      {
        id: "pv-1",
        productId: "p1",
        vendorId: null,
        vendorName: "Nespresso",
        buyUrl: "https://x/y",
        sku: "ARP-10",
        unitPriceMinor: 460,
        currency: "GBP",
        leadTimeDays: 2,
        isPreferred: true,
        createdAt: "2026-11-01T10:00:00Z",
      },
    ],
    movements: [
      {
        id: "mov-1",
        productId: "p1",
        deltaQty: -3,
        resultingQty: 1,
        previousStatus: "in_stock",
        resultingStatus: "low",
        reason: "consumption",
        notes: "Morning espresso service",
        actorId: "u-1",
        actorName: "Lorna",
        createdAt: "2026-11-25T09:00:00Z",
      },
    ],
    documents: [
      {
        id: "doc-1",
        name: "nespresso-spec.pdf",
        category: "manual",
        contentType: "application/pdf",
        sizeBytes: 1024,
        visibility: "household",
        propertyId: "prop-1",
        role: "reference",
        createdAt: "2026-11-01T10:00:00Z",
      },
    ],
    tasks: [{ id: "task-1", title: "Descale espresso machine", status: "open", priority: "normal" }],
    listItems: [
      { id: "li-1", listId: "list-1", listName: "Weekly Pantry", name: "Nespresso pods", qty: 6, status: "added" },
    ],
    suggestions: [],
    forecast: {
      productId: "p1",
      cadenceDays: 14,
      predictedDueOn: "2026-11-28",
      dueSoon: true,
      confidence: 0.88,
      evidence: {
        regime: "regular",
        sampleSize: 4,
        explanation: "Learned 14d cadence from 4 purchases.",
      },
    },
  });

  mocks.runReplenishmentScan.mockResolvedValue({
    scannedProducts: 3,
    createdSuggestions: 1,
    skippedActive: 1,
    suggestions: [],
  });
  mocks.reviewReplenishmentSuggestion.mockImplementation(async (id: string, body: { action: string }) => ({
    id,
    productId: "p1",
    productName: "Nespresso pods",
    propertyId: "prop-1",
    propertyName: "Wardian London",
    locationName: "Butler Pantry",
    preferredVendorName: "Nespresso",
    preferredBuyUrl: "https://x/y",
    triggerKind: "cadence_scan",
    predictedDueOn: "2026-11-28",
    cadenceDays: 14,
    confidence: 0.88,
    evidence: {},
    status: body.action === "accept" ? "accepted" : body.action === "defer" ? "deferred" : "dismissed",
    deferredUntil: null,
    overrideCadenceDays: null,
    targetListId: "list-1",
    targetListName: "Weekly Pantry",
    createdListItemId: "li-1",
    reviewedBy: "u-1",
    reviewedAt: "2026-11-26T12:00:00Z",
    createdAt: "2026-11-26T10:00:00Z",
  }));
  mocks.recordStockMovement.mockResolvedValue({
    id: "mov-2",
    productId: "p1",
    deltaQty: 6,
    resultingQty: 7,
    previousStatus: "low",
    resultingStatus: "in_stock",
    reason: "restock",
    notes: "Delivered",
    actorId: "u-1",
    actorName: "Lorna",
    createdAt: "2026-11-26T12:00:00Z",
  });
  mocks.markStockStatus.mockResolvedValue({
    id: "p2",
    name: "Dishwasher tablets",
    stockStatus: "out_of_stock",
    preferredSpec: "Finish",
    unit: "box",
    vendor: "Ocado",
    buyUrl: null,
    needsReorder: true,
  });
});

describe("Supplies & Predictive Replenishment", () => {
  it("lists the shelf with spec/unit/vendor/location and reorder banner", async () => {
    renderP();
    expect(await screen.findAllByTestId("product-row")).toHaveLength(3);
    expect(screen.getByText("Olive oil")).toBeInTheDocument();
    expect(screen.getByText(/Frantoia · bottle · Natoora/)).toBeInTheDocument();
    expect(screen.getByText(/Arpeggio · box · Nespresso · Wardian London · Butler Pantry · Beverages/)).toBeInTheDocument();
    expect(screen.getByTestId("reorder-banner")).toHaveTextContent("2 items need reordering");
  });

  it("filters shelf by property and location via the tenant-scoped filter rail", async () => {
    renderP();
    await screen.findAllByTestId("product-row");
    const propSelect = await screen.findByLabelText("Filter by property");
    fireEvent.change(propSelect, { target: { value: "prop-1" } });

    await waitFor(() =>
      expect(mocks.listProducts).toHaveBeenCalledWith(
        expect.any(String),
        expect.objectContaining({ propertyId: "prop-1" }),
      ),
    );

    const locSelect = await screen.findByLabelText("Filter by location");
    await waitFor(() => expect(locSelect).not.toBeDisabled());
    fireEvent.change(locSelect, { target: { value: "loc-1" } });

    await waitFor(() =>
      expect(mocks.listProducts).toHaveBeenCalledWith(
        expect.any(String),
        expect.objectContaining({ propertyId: "prop-1", locationId: "loc-1" }),
      ),
    );
  });

  it("surfaces predictive replenishment evidence/confidence and supports scan + accept/defer/dismiss/correct", async () => {
    renderP();
    expect(await screen.findByTestId("replenishment-panel")).toBeInTheDocument();
    expect(await screen.findByTestId("suggestion-evidence-sug-1")).toHaveTextContent(
      "Learned 14d cadence from 5 purchases",
    );
    expect(screen.getByText("88% confidence")).toBeInTheDocument();

    fireEvent.click(screen.getByTestId("run-replenishment-scan"));
    await waitFor(() => expect(mocks.runReplenishmentScan).toHaveBeenCalledTimes(1));

    fireEvent.click(screen.getByTestId("accept-suggestion-sug-1"));
    await waitFor(() =>
      expect(mocks.reviewReplenishmentSuggestion).toHaveBeenCalledWith(
        "sug-1",
        { action: "accept" },
        expect.any(String),
      ),
    );

    fireEvent.click(screen.getByTestId("correct-suggestion-sug-1"));
    const daysInput = screen.getByLabelText("Override cadence days");
    fireEvent.change(daysInput, { target: { value: "21" } });
    fireEvent.click(screen.getByTestId("save-cadence-sug-1"));
    await waitFor(() =>
      expect(mocks.reviewReplenishmentSuggestion).toHaveBeenCalledWith(
        "sug-1",
        { action: "correct", overrideCadenceDays: 21 },
        expect.any(String),
      ),
    );
  });

  it("opens Product Detail drawer with suppliers, immutable movement ledger, documents & navigable list links", async () => {
    renderP();
    const rows = await screen.findAllByTestId("product-row");
    fireEvent.click(rows[0]!);

    expect(await screen.findByTestId("product-detail-drawer")).toBeInTheDocument();
    expect(await screen.findByText(/Morning espresso service/)).toBeInTheDocument();
    expect(screen.getByText(/SKU ARP-10/)).toBeInTheDocument();
    expect(screen.getByTestId("attached-doc-doc-1")).toHaveTextContent("nespresso-spec.pdf");
    expect(screen.getByTestId("nav-list-list-1")).toHaveAttribute("href", "/lists");

    fireEvent.change(screen.getByLabelText("Movement quantity"), { target: { value: "6" } });
    fireEvent.change(screen.getByLabelText("Movement notes"), { target: { value: "Weekly sleeve delivery" } });
    fireEvent.click(screen.getByTestId("record-movement-btn"));

    await waitFor(() =>
      expect(mocks.recordStockMovement).toHaveBeenCalledWith(
        "p1",
        expect.objectContaining({ deltaQty: 6, reason: "restock", notes: "Weekly sleeve delivery" }),
        expect.any(String),
      ),
    );
  });

  it("permits Staff persona to mark stock low/out_of_stock while hiding Manager-only creation controls", async () => {
    localStorage.setItem("kanzen.token", fakeJwt("staff"));
    renderP();
    await screen.findAllByTestId("product-row");

    expect(screen.queryByLabelText("New supply")).not.toBeInTheDocument();
    const markOutBtn = screen.getByTestId("staff-mark-out-p2");
    fireEvent.click(markOutBtn);

    await waitFor(() =>
      expect(mocks.markStockStatus).toHaveBeenCalledWith("p2", "out_of_stock", null, expect.any(String)),
    );
  });
});
