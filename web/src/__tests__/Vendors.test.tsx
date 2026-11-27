import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AuthProvider } from "../state/AuthContext";
import type { Vendor, VendorHistoryResponse } from "../services/vendors";
import { buildPreviewTransform, orientationToTransform, parseExifOrientation } from "../features/people/photoCrop";

const VENDORS: Vendor[] = [
  {
    id: "1",
    name: "Thames Plumbing",
    type: "business",
    trade: "plumber",
    ndaUntil: null,
    insuranceUntil: new Date(Date.now() + 200 * 86_400_000).toISOString().slice(0, 10),
    rating: null,
  },
  {
    id: "2",
    name: "Volt Electrics",
    type: "business",
    trade: "electrician",
    ndaUntil: null,
    insuranceUntil: new Date(Date.now() - 10 * 86_400_000).toISOString().slice(0, 10),
    rating: null,
  },
];

let financeRestricted = false;
const mockGetVendorHistory = vi.fn(async (_id: string, params: { q?: string; offset?: number }) => {
  const history: VendorHistoryResponse = {
    vendor: VENDORS[0],
    approvedProperties: ["prop-1"],
    maintenance: {
      items: [
        {
          id: "mp-1",
          recordType: "plan",
          title: params?.q ? `Filtered: ${params.q}` : "Annual Boiler Service",
          frequency: "annually",
          date: "2026-10-15",
          propertyId: "prop-1",
          propertyName: "Wardian",
          costMinor: financeRestricted ? null : 35000,
          currency: financeRestricted ? null : "GBP",
          notes: null,
          route: "/maintenance",
        },
      ],
      total: 12,
      limit: 8,
      offset: params?.offset ?? 0,
      restricted: false,
    },
    finance: financeRestricted
      ? { items: [], total: 0, limit: 8, offset: 0, restricted: true }
      : {
          items: [
            {
              id: "bill-1",
              recordType: "bill",
              payee: "Thames Plumbing",
              description: "Quarterly retainer",
              amountMinor: 120000,
              currency: "GBP",
              status: "active",
              date: "2026-11-01",
              varianceFlag: true,
              propertyId: "prop-1",
              propertyName: "Wardian",
              route: "/finance",
            },
          ],
          total: 1,
          limit: 8,
          offset: 0,
          restricted: false,
        },
    documents: {
      items: [
        {
          id: "doc-1",
          name: "thames-liability-2026.pdf",
          category: "insurance",
          contentType: "application/pdf",
          sizeBytes: 2048,
          visibility: "household",
          role: "certificate",
          url: "https://blobs.example/thames.pdf",
          createdAt: "2026-01-10T00:00:00Z",
          route: "/documents",
        },
      ],
      total: 1,
      limit: 8,
      offset: 0,
      restricted: false,
    },
    assetRoles: {
      items: [
        {
          id: "ap-1",
          kind: "party",
          role: "restorer",
          targetId: "asset-42",
          title: "Victorian Copper Bath",
          propertyId: "prop-1",
          propertyName: "Wardian",
          detail: "Valve restoration",
          date: "2025-06-01",
          route: "/inventory/asset-42",
        },
      ],
      total: 1,
      limit: 8,
      offset: 0,
      restricted: false,
    },
  };
  return history;
});

vi.mock("../services/auth", async (orig) => {
  const actual = await orig<typeof import("../services/auth")>();
  return {
    ...actual,
    getMe: vi.fn(async () => ({
      userId: "u1",
      name: "Lorna",
      email: "lorna@kanzen.local",
      role: "manager",
      colour: "amber",
      permissions: [{ resource: "vendor", field: null, level: "write" }],
      impersonatedBy: null,
      photoUrl: null,
    })),
  };
});

vi.mock("../services/vendors", () => ({
  listVendors: vi.fn(async () => VENDORS),
  createVendor: vi.fn(),
  getVendorHistory: (...args: [string, { q?: string; offset?: number }]) => mockGetVendorHistory(...args),
}));

import { Vendors } from "../pages/Vendors";

const renderVendors = () =>
  render(
    <MemoryRouter>
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <AuthProvider><Vendors /></AuthProvider>
      </QueryClientProvider>
    </MemoryRouter>,
  );

beforeEach(() => {
  localStorage.setItem("kanzen.token", "t");
  financeRestricted = false;
  vi.clearAllMocks();
});

describe("Vendors", () => {
  it("lists vendors from the API and flags expired insurance", async () => {
    renderVendors();
    expect(await screen.findAllByTestId("vendor-row")).toHaveLength(2);
    expect(screen.getByText("Thames Plumbing")).toBeInTheDocument();
    expect(screen.getByText("Insurance expired")).toBeInTheDocument();
  });

  it("opens the connected history drawer with maintenance, finance, documents, asset roles, filtering & pagination", async () => {
    renderVendors();
    await screen.findAllByTestId("vendor-row");

    fireEvent.click(screen.getByRole("button", { name: "Thames Plumbing" }));
    expect(await screen.findByTestId("vendor-detail-drawer")).toBeInTheDocument();
    expect(await screen.findByText("Annual Boiler Service")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Open →" })).toHaveAttribute("href", "/maintenance");

    // Pagination next page
    expect(screen.getByTestId("vendor-history-pager")).toHaveTextContent("Showing 1–8 of 12");
    fireEvent.click(screen.getByRole("button", { name: /Next/ }));
    await waitFor(() =>
      expect(mockGetVendorHistory).toHaveBeenCalledWith(
        "1",
        expect.objectContaining({ offset: 8 }),
        "t",
      ),
    );

    // Switch to Bills & Spend tab
    fireEvent.click(screen.getByRole("tab", { name: /Bills & Spend/ }));
    expect(await screen.findByText(/Quarterly retainer/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "View in Finance →" })).toHaveAttribute("href", "/finance");

    // Switch to Documents tab
    fireEvent.click(screen.getByRole("tab", { name: /Documents/ }));
    expect(await screen.findByText("thames-liability-2026.pdf")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Documents →" })).toHaveAttribute("href", "/documents");

    // Switch to Asset & Supply Roles tab
    fireEvent.click(screen.getByRole("tab", { name: /Asset & Supply Roles/ }));
    expect(await screen.findByText("Victorian Copper Bath")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Open record →" })).toHaveAttribute("href", "/inventory/asset-42");

    // Search filter triggers filtered history fetch
    fireEvent.change(screen.getByLabelText("Filter vendor history"), { target: { value: "Chiller" } });
    await waitFor(() =>
      expect(mockGetVendorHistory).toHaveBeenCalledWith(
        "1",
        expect.objectContaining({ q: "Chiller", offset: 0 }),
        "t",
      ),
    );
  });

  it("degrades safely when Bills & Spend are restricted for a non-finance role", async () => {
    financeRestricted = true;
    renderVendors();
    await screen.findAllByTestId("vendor-row");
    fireEvent.click(screen.getByRole("button", { name: "Thames Plumbing" }));
    await screen.findByTestId("vendor-detail-drawer");

    fireEvent.click(await screen.findByRole("tab", { name: /Bills & Spend \(Restricted\)/ }));
    expect(await screen.findByTestId("vendor-section-restricted")).toHaveTextContent(
      "Bills & expenses are restricted",
    );
  });

  it("normalizes JPEG EXIF orientation tags and builds CSS preview transforms", () => {
    // Minimal JPEG with APP1 Exif header (Big-Endian 'MM') carrying Orientation = 6 (90° CW)
    const bytes = new Uint8Array([
      0xff, 0xd8, // SOI
      0xff, 0xe1, 0x00, 0x1a, // APP1 length 26
      0x45, 0x78, 0x69, 0x66, 0x00, 0x00, // "Exif\0\0"
      0x4d, 0x4d, 0x00, 0x2a, 0x00, 0x00, 0x00, 0x08, // TIFF BE header, IFD0 @ 8
      0x00, 0x01, // 1 entry
      0x01, 0x12, 0x00, 0x03, 0x00, 0x00, 0x00, 0x01, 0x00, 0x06, 0x00, 0x00, // tag 0x0112 = 6
      0xff, 0xd9, // EOI
    ]);
    expect(parseExifOrientation(bytes.buffer)).toBe(6);
    expect(orientationToTransform(6)).toEqual({ rotationDeg: 90, flipX: false });
    expect(orientationToTransform(8)).toEqual({ rotationDeg: 270, flipX: false });
    expect(
      buildPreviewTransform({ rotationDeg: 90, zoom: 1.5, offsetX: 20, offsetY: -10, flipX: false }),
    ).toContain("rotate(90deg)");
  });
});
