import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AuthProvider } from "../state/AuthContext";

const { lockPeriod, unlockPeriod } = vi.hoisted(() => ({
  lockPeriod: vi.fn(async () => ({
    id: "lk2",
    entityId: null,
    periodEndDate: "2026-06-30",
    status: "locked",
    lockedBy: "u1",
    lockedAt: "2026-07-01T00:00:00Z",
    unlockedBy: null,
    unlockedAt: null,
    unlockReason: null,
    notes: null,
  })),
  unlockPeriod: vi.fn(async () => ({
    id: "lk1",
    entityId: "e1",
    periodEndDate: "2026-03-31",
    status: "unlocked",
    lockedBy: "u1",
    lockedAt: "2026-04-01T00:00:00Z",
    unlockedBy: "u1",
    unlockedAt: "2026-04-02T00:00:00Z",
    unlockReason: "Audit adjustment",
    notes: null,
  })),
}));

vi.mock("../services/wealth", () => ({
  listEntities: vi.fn(async () => [
    { id: "e1", name: "Wardian Family Trust", kind: "trust", jurisdiction: "UK", baseCurrency: "GBP", parentEntityId: null, ownershipPct: 100 },
    { id: "e2", name: "Subsidiary Ltd", kind: "company", jurisdiction: "JE", baseCurrency: "GBP", parentEntityId: "e1", ownershipPct: 60 },
  ]),
  getBeneficialOwnership: vi.fn(async () => [
    {
      ultimateOwnerId: "e1",
      ultimateOwnerName: "Wardian Family Trust",
      ultimateOwnerKind: "trust",
      targetEntityId: "e2",
      targetEntityName: "Subsidiary Ltd",
      targetEntityKind: "company",
      targetJurisdiction: "JE",
      effectiveOwnershipPct: 60.0,
      pathDescription: "Wardian Family Trust -> Subsidiary Ltd (60.00%)",
    },
  ]),
  listPeriodLocks: vi.fn(async () => [
    {
      id: "lk1",
      entityId: "e1",
      periodEndDate: "2026-03-31",
      status: "locked",
      lockedBy: "u1",
      lockedAt: "2026-04-01T00:00:00Z",
      unlockedBy: null,
      unlockedAt: null,
      unlockReason: null,
      notes: null,
    },
  ]),
  lockPeriod,
  unlockPeriod,
  createEntity: vi.fn(),
  updateEntity: vi.fn(),
}));
vi.mock("../services/fx", () => ({
  listCurrencies: vi.fn(async () => [
    { code: "GBP", symbol: "£", decimals: 2 },
    { code: "SGD", symbol: "S$", decimals: 2 },
  ]),
}));

import { Entities } from "../pages/Entities";

const renderEntities = () =>
  render(
    <MemoryRouter>
      <QueryClientProvider client={new QueryClient()}>
        <AuthProvider><Entities /></AuthProvider>
      </QueryClientProvider>
    </MemoryRouter>,
  );

beforeEach(() => localStorage.setItem("kanzen.token", "t"));

describe("Entities", () => {
  it("renders the ownership tree with percentage badges and beneficial ownership summary", async () => {
    renderEntities();
    const rows = await screen.findAllByTestId("entity-row");
    expect(rows).toHaveLength(2);
    expect(rows[0]).toHaveTextContent("Wardian Family Trust");
    expect(screen.getByText("60% owned")).toBeInTheDocument();
    expect(await screen.findByTestId("beneficial-row")).toHaveTextContent("60.00% effective");
  });

  it("opens the New entity modal with name + parent fields", async () => {
    renderEntities();
    await screen.findAllByTestId("entity-row");
    fireEvent.click(screen.getByRole("button", { name: "New entity" }));
    const modal = await screen.findByTestId("entity-modal");
    expect(modal).toBeInTheDocument();
    expect(screen.getByLabelText("Name")).toBeInTheDocument();
    expect(screen.getByLabelText("Parent entity")).toBeInTheDocument();
    expect(screen.getByLabelText("Base currency")).toBeInTheDocument();
  });

  it("opens the Edit modal with the entity's base currency fixed and ownership % editable", async () => {
    renderEntities();
    await screen.findAllByTestId("entity-row");
    fireEvent.click(screen.getByRole("button", { name: "Edit Subsidiary Ltd" }));
    const modal = await screen.findByTestId("entity-modal");
    expect(modal).toHaveTextContent("Edit entity");
    expect(screen.getByLabelText("Base currency")).toBeDisabled();
    expect(screen.getByLabelText("Ownership percentage")).toHaveValue("60");
  });

  it("#21 — locks an accounting period and unlocks a locked period with an audit reason", async () => {
    renderEntities();
    await screen.findByTestId("period-lock-row");
    fireEvent.change(screen.getByLabelText("Period end date"), { target: { value: "2026-06-30" } });
    fireEvent.click(screen.getByRole("button", { name: "Lock period" }));
    await waitFor(() =>
      expect(lockPeriod).toHaveBeenCalledWith(
        expect.objectContaining({ periodEndDate: "2026-06-30" }),
        "t",
      ),
    );

    fireEvent.click(screen.getByRole("button", { name: "Unlock" }));
    fireEvent.change(await screen.findByLabelText("Unlock audit reason"), {
      target: { value: "Audit adjustment" },
    });
    fireEvent.click(screen.getByRole("button", { name: "Confirm unlock" }));
    await waitFor(() => expect(unlockPeriod).toHaveBeenCalledWith("lk1", "Audit adjustment", "t"));
  });
});
