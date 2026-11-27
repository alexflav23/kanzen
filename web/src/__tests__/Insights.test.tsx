import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi, type Mock } from "vitest";
import { AuthProvider } from "../state/AuthContext";

vi.mock("../services/insights", () => ({
  getRegistryHealth: async () => ({ total: 10, photographedPct: 20, categorisedPct: 80, locatedPct: 60, proofPct: 30 }),
  getRegistryAnalytics: async () => ({
    assetTotal: 10,
    lifetimeSpendMinor: 27500000,
    byCategory: [
      { category: "Art", totalMinor: 9200000 },
      { category: "Watches", totalMinor: 5165000 },
    ],
    topAssets: [
      { title: "La Colombe", maker: "Picasso", valueMinor: 9200000 },
      { title: "Royal Oak", maker: "AP", valueMinor: 4200000 },
    ],
    spendByMonth: [
      { month: "2026-04", currency: "GBP", totalMinor: 184020 },
      { month: "2026-05", currency: "GBP", totalMinor: 320000 },
    ],
  }),
  listQualityFlags: async () => [
    {
      id: "f1",
      assetId: "a1",
      assetTitle: "Royal Oak",
      kind: "unknown_key",
      severity: "low",
      detail: {
        unknownKeys: ["legacy_vault_code"],
        explanation: "Attributes contain undeclared key(s) [legacy_vault_code].",
      },
    },
    {
      id: "f2",
      assetId: "a2",
      assetTitle: "Daytona",
      kind: "suspected_duplicate",
      severity: "high",
      detail: {
        duplicateAssetId: "a0",
        duplicateAssetTitle: "Daytona Canonical",
        matchedOn: ["serial"],
        similarityScore: 0.99,
        explanation: "Matches existing asset 'Daytona Canonical' on unique identifier (serial).",
      },
    },
  ],
  runScan: vi.fn(async () => ({ flagsRaised: 2 })),
  runQualityScan: vi.fn(async () => ({
    scanRunId: "sr-1",
    flagsRaised: 2,
    assetsScanned: 10,
    duplicatesFound: 1,
    anomaliesFound: 0,
    unknownKeysFound: 1,
    deduplicated: false,
  })),
  resolveFlag: vi.fn(async () => ({ ok: true })),
  dismissFlag: vi.fn(async () => ({ ok: true })),
  actOnQualityFlag: vi.fn(async () => ({ ok: true, status: "merged", routedOpId: "op-1" })),
}));

import { Insights } from "../pages/Insights";
import { runQualityScan, actOnQualityFlag } from "../services/insights";

const renderInsights = () =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <AuthProvider>
        <Insights />
      </AuthProvider>
    </QueryClientProvider>,
  );

beforeEach(() => {
  localStorage.setItem("kanzen.token", "t");
  (runQualityScan as Mock).mockClear();
  (actOnQualityFlag as Mock).mockClear();
});

describe("Insights", () => {
  it("shows registry-health bars, explainable quality/duplicate/unknown_key flags, and scan + merge routing", async () => {
    renderInsights();
    expect(screen.getByRole("heading", { name: "Insights" })).toBeInTheDocument();
    expect(await screen.findByTestId("insight-kpis")).toBeInTheDocument();
    expect(screen.getByTestId("by-category")).toBeInTheDocument();
    expect(screen.getAllByTestId("cat-row")).toHaveLength(2);
    expect(screen.getByText("Art")).toBeInTheDocument();
    expect(screen.getAllByTestId("top-asset").length).toBeGreaterThanOrEqual(2);
    expect(screen.getByText("La Colombe")).toBeInTheDocument();
    expect(screen.getByTestId("registry-health")).toBeInTheDocument();
    expect(screen.getAllByTestId("health-bar")).toHaveLength(4);
    expect(screen.getByText("80%")).toBeInTheDocument();

    expect(await screen.findAllByTestId("flag-row")).toHaveLength(2);
    expect(screen.getByText("unknown key: legacy_vault_code")).toBeInTheDocument();
    expect(screen.getByText("suspected duplicate")).toBeInTheDocument();
    expect(screen.getByText(/99% match/)).toBeInTheDocument();

    // Trigger observable scan
    fireEvent.click(screen.getByTestId("run-quality-scan"));
    await waitFor(() => expect(runQualityScan).toHaveBeenCalledTimes(1));
    expect(await screen.findByTestId("scan-summary-banner")).toHaveTextContent("1 duplicate(s)");

    // Route duplicate flag to merge
    fireEvent.click(screen.getByRole("button", { name: "Merge duplicate" }));
    await waitFor(() =>
      expect(actOnQualityFlag).toHaveBeenCalledWith(
        "f2",
        { action: "route_to_merge", survivorAssetId: "a0" },
        "t",
      ),
    );

    // Dismiss false positive
    fireEvent.click(screen.getAllByRole("button", { name: "Dismiss" })[0]);
    await waitFor(() => expect(actOnQualityFlag).toHaveBeenCalledWith("f1", { action: "dismiss" }, "t"));

    expect(screen.getByTestId("spend-trend")).toBeInTheDocument();
    expect(screen.getAllByTestId("spend-bar")).toHaveLength(2);
  });
});
