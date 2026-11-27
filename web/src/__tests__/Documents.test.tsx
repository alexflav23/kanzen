import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi, type Mock } from "vitest";
import { AuthProvider } from "../state/AuthContext";
import { ApiError } from "../services/http";
import type { Document } from "../services/documents";

const DOCS: Document[] = [
  { id: "d1", name: "Royal Oak receipt.pdf", category: "receipt", contentType: "application/pdf", sizeBytes: 2048, sha256: "a", visibility: "household", source: "manual", propertyId: null, immutable: true, createdAt: "2026-05-20T10:00:00Z" },
  { id: "d2", name: "Buildings insurance.pdf", category: "insurance", contentType: "application/pdf", sizeBytes: 9000, sha256: "b", visibility: "household", source: "agent", propertyId: null, immutable: true, createdAt: "2026-05-18T10:00:00Z" },
];

vi.mock("../services/documents", () => ({
  listDocuments: vi.fn(async (_t: string | null, category?: string | null) => (category ? DOCS.filter((d) => d.category === category) : DOCS)),
  uploadDocument: vi.fn(),
  fileToBase64: vi.fn(async () => ""),
  documentDownloadUrl: vi.fn(async () => ({ url: "blob:preview", expiresInSeconds: 300 })),
}));

vi.mock("../services/drive", () => ({
  listDriveFiles: vi.fn(async () => ({
    requiredScopes: ["https://www.googleapis.com/auth/drive.readonly", "https://www.googleapis.com/auth/drive.file"],
    files: [
      {
        id: "df-1",
        name: "Wardian Leasehold Deed.pdf",
        mimeType: "application/pdf",
        sizeBytes: 4096,
        headRevisionId: "rev-2026-06",
        webViewLink: "https://drive.google.com/file/d/df-1/view",
        modifiedTime: "2026-06-01T10:00:00Z",
      },
    ],
  })),
  importDriveFile: vi.fn(async () => ({
    document: {
      id: "d-imp",
      name: "Wardian Leasehold Deed.pdf",
      category: "legal",
      contentType: "application/pdf",
      sizeBytes: 4096,
      sha256: "sha-imp",
      visibility: "household",
      source: "import",
      propertyId: null,
      immutable: true,
      createdAt: "2026-06-01T10:00:00Z",
    },
    provenance: {
      id: "prov-1",
      documentId: "d-imp",
      driveFileId: "df-1",
      driveRevision: "rev-2026-06",
      driveName: "Wardian Leasehold Deed.pdf",
      mimeType: "application/pdf",
      sourceUrl: "https://drive.google.com/file/d/df-1/view",
      sourceAccount: "flavian@kanzen.local",
      retrievedAt: "2026-06-01T10:00:00Z",
    },
    deduped: false,
  })),
  exportDocumentToDrive: vi.fn(),
}));

import { Documents } from "../pages/Documents";
import { ThemeProvider } from "../theme/ThemeContext";
import { listDocuments } from "../services/documents";
import { exportDocumentToDrive, importDriveFile } from "../services/drive";

const renderDocs = () =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <AuthProvider><ThemeProvider><Documents /></ThemeProvider></AuthProvider>
    </QueryClientProvider>,
  );

beforeEach(() => {
  localStorage.setItem("kanzen.token", "t");
  (exportDocumentToDrive as Mock).mockReset();
});

describe("Documents", () => {
  it("lists documents from the API as grid cards by default, and toggles to a list view", async () => {
    renderDocs();
    expect(await screen.findAllByTestId("doc-card")).toHaveLength(2);
    expect(screen.getByText("Royal Oak receipt.pdf")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "List" }));
    expect(await screen.findAllByTestId("doc-row")).toHaveLength(2);
  });

  it("filters by category", async () => {
    renderDocs();
    await screen.findAllByTestId("doc-card");
    fireEvent.click(screen.getByRole("button", { name: "insurance" }));
    expect(await screen.findByText("Buildings insurance.pdf")).toBeInTheDocument();
    expect(screen.queryByText("Royal Oak receipt.pdf")).not.toBeInTheDocument();
  });

  it("shows KPI tiles derived from the whole store", async () => {
    renderDocs();
    await screen.findAllByTestId("doc-card");
    const kpis = screen.getAllByTestId("doc-kpi");
    expect(kpis[0]).toHaveTextContent("2");
    expect(kpis[2]).toHaveTextContent("2");
    expect(kpis[3]).toHaveTextContent("1");
  });

  it("opens a PDF preview (iframe) when a card is clicked", async () => {
    renderDocs();
    const cards = await screen.findAllByTestId("doc-card");
    fireEvent.click(cards[0]);
    expect(await screen.findByTestId("doc-preview")).toBeInTheDocument();
    expect(await screen.findByTestId("pdf-frame")).toBeInTheDocument();
  });

  it("filters by uploaded date range, updates the count label, and clears the range", async () => {
    renderDocs();
    await screen.findAllByTestId("doc-card");
    expect(screen.getByTestId("doc-count")).toHaveTextContent("2 of 2 documents");

    fireEvent.change(screen.getByLabelText("Uploaded from"), { target: { value: "2026-05-19" } });
    expect(await screen.findByText("Royal Oak receipt.pdf")).toBeInTheDocument();
    expect(screen.queryByText("Buildings insurance.pdf")).not.toBeInTheDocument();
    expect(screen.getByTestId("doc-count")).toHaveTextContent("1 of 2 documents");
    expect(listDocuments).toHaveBeenCalledWith("t", null, "", "2026-05-19", null);

    fireEvent.click(screen.getByRole("button", { name: "Clear date range" }));
    expect(await screen.findAllByTestId("doc-card")).toHaveLength(2);
    expect(screen.getByTestId("doc-count")).toHaveTextContent("2 of 2 documents");
  });

  it("#27 — imports a Google Drive file into immutable S3 evidence and exports with safe rate-limit retry", async () => {
    (exportDocumentToDrive as Mock)
      .mockRejectedValueOnce(new ApiError(429, "drive_rate_limited", "Google Drive rate limit reached (retry after 30s)"))
      .mockResolvedValueOnce({
        exportRecord: {
          id: "exp-1",
          documentId: "d1",
          destinationFolder: "Kanzen / Vault",
          exportName: "Royal Oak receipt.pdf",
          versionNo: 1,
          driveFileId: "gexp-1",
          driveWebUrl: "https://drive.google.com/file/d/gexp-1/view",
          status: "exported",
          lastError: null,
          retryAfterSec: null,
          updatedAt: "2026-06-01T10:05:00Z",
        },
        deduped: false,
      });

    renderDocs();
    await screen.findAllByTestId("doc-card");

    // Open Google Drive modal and import a file
    fireEvent.click(screen.getByTestId("open-drive-modal"));
    const modal = await screen.findByTestId("drive-modal");
    expect(await within(modal).findByText("Wardian Leasehold Deed.pdf")).toBeInTheDocument();
    fireEvent.click(within(modal).getByTestId("drive-import-df-1"));
    await waitFor(() => expect(importDriveFile).toHaveBeenCalledWith({ fileId: "df-1", category: "legal" }, "t"));
    expect(await within(modal).findByTestId("drive-import-result")).toHaveTextContent("rev-2026-06");

    // Switch to Export tab, trigger 429 rate-limit error, then retry safely -> succeeds with v1!
    fireEvent.click(within(modal).getByTestId("drive-tab-export"));
    fireEvent.change(within(modal).getByLabelText("Destination Drive folder"), { target: { value: "Kanzen / Vault" } });
    fireEvent.click(within(modal).getByTestId("drive-export-submit"));

    const errBanner = await within(modal).findByTestId("drive-export-error");
    expect(errBanner).toHaveTextContent("retry after 30s");

    fireEvent.click(within(modal).getByTestId("drive-export-retry"));
    const expRes = await within(modal).findByTestId("drive-export-result");
    expect(expRes).toHaveTextContent("Exported Royal Oak receipt.pdf");
    expect(expRes).toHaveTextContent("v1");
  });
});
