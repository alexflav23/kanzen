import { fireEvent, render, screen } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AuthProvider } from "../state/AuthContext";

const archive = {
  manifest: {
    export_version: "2.0.0",
    schema_version: "2026-11",
    object_counts: { users: 4, properties: 2, assets: 10, locations: 6, bank_transactions: 3 },
    section_checksums: { users: "aa", properties: "bb", assets: "cc", locations: "dd", bank_transactions: "ee" },
    blob_count: 2,
    blob_bytes: 4096,
    encrypted: true,
  },
  data: { users: [], properties: [], assets: [], locations: [], bank_transactions: [] },
};

const { runExport, validateArchive, restoreDryRun, restoreFull } = vi.hoisted(() => ({
  runExport: vi.fn(async () => ({ jobId: "j1", manifest: archive.manifest, archive })),
  validateArchive: vi.fn(async () => ({ valid: true, errors: [] })),
  restoreDryRun: vi.fn(async () => ({ mode: "dry_run", applied: {}, wouldApply: { assets: 10, users: 4 }, wouldRestoreBlobs: 2 })),
  restoreFull: vi.fn(async () => ({ mode: "full", applied: { assets: 10, users: 4 }, wouldApply: {}, blobsRestored: 2 })),
}));

vi.mock("../services/backup", async (orig) => ({
  ...(await orig<typeof import("../services/backup")>()),
  runExport,
  validateArchive,
  restoreDryRun,
  restoreFull,
}));
vi.mock("../services/auth", async (orig) => ({
  ...(await orig<typeof import("../services/auth")>()),
  getMe: vi.fn(async () => ({
    userId: "u1",
    name: "Flavian",
    email: "flavian@kanzen.local",
    role: "principal",
    permissions: [{ resource: "*", field: null, level: "admin" }],
    impersonatedBy: null,
  })),
}));

import { Backup } from "../pages/Backup";

const renderBackup = () =>
  render(
    <QueryClientProvider client={new QueryClient()}>
      <AuthProvider><Backup /></AuthProvider>
    </QueryClientProvider>,
  );

beforeEach(() => {
  vi.clearAllMocks();
  localStorage.setItem("kanzen.token", "t");
});

describe("Backup (#6)", () => {
  it("runs an encrypted export with blobs → manifest counts, validates, dry-runs, and confirms full restore", async () => {
    renderBackup();
    await screen.findByRole("heading", { name: /Backup/ });

    fireEvent.change(screen.getByTestId("backup-passphrase"), { target: { value: "correct-horse-battery-staple" } });
    fireEvent.click(screen.getByTestId("run-export"));
    expect(await screen.findByTestId("manifest-counts")).toBeInTheDocument();
    expect(runExport).toHaveBeenCalledWith("t", { passphrase: "correct-horse-battery-staple", includeBlobs: true });
    expect(screen.getByText("10")).toBeInTheDocument();
    expect(screen.getByText("AES-256-GCM encrypted")).toBeInTheDocument();

    fireEvent.click(screen.getByTestId("validate"));
    expect(await screen.findByTestId("validate-result")).toBeInTheDocument();
    expect(screen.getByText("valid")).toBeInTheDocument();

    fireEvent.click(screen.getByTestId("dry-run"));
    expect(await screen.findByTestId("dryrun-result")).toBeInTheDocument();
    expect(screen.getByText("nothing written")).toBeInTheDocument();

    fireEvent.click(screen.getByTestId("full-restore-open"));
    const confirmBtn = screen.getByTestId("full-restore-confirm");
    expect(confirmBtn).toBeDisabled();
    fireEvent.change(screen.getByTestId("full-restore-word"), { target: { value: "RESTORE" } });
    expect(confirmBtn).not.toBeDisabled();
    fireEvent.click(confirmBtn);
    expect(await screen.findByTestId("restore-applied")).toBeInTheDocument();
    expect(restoreFull).toHaveBeenCalledWith("t", archive, "correct-horse-battery-staple");
  });
});
