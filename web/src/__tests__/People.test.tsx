import { render, screen, within } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AuthProvider } from "../state/AuthContext";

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
      permissions: [{ resource: "person", field: null, level: "write" }],
      impersonatedBy: null,
      photoUrl: null,
    })),
  };
});

vi.mock("../services/properties", () => ({ listProperties: vi.fn(async () => []) }));

vi.mock("../services/people", async () => {
  const actual = await vi.importActual<typeof import("../services/people")>("../services/people");
  return {
    ...actual,
    listPeople: vi.fn(async () => [
      {
        id: "1",
        userId: null,
        name: "Lorna",
        role: "House Manager",
        jurisdiction: "uk",
        propertyId: null,
        permitExpiry: null,
        reviewDue: null,
        photoUrl: "https://cdn.example/lorna.jpg",
        status: "active",
      },
      {
        id: "2",
        userId: null,
        name: "Marcia",
        role: "Housekeeper",
        jurisdiction: "uk",
        propertyId: null,
        permitExpiry: null,
        reviewDue: null,
        photoUrl: null,
        status: "former",
      },
      {
        id: "3",
        userId: null,
        name: "Siti",
        role: "Housekeeper",
        jurisdiction: "sg",
        propertyId: null,
        permitExpiry: new Date(Date.now() + 50 * 86_400_000).toISOString().slice(0, 10),
        reviewDue: null,
        photoUrl: null,
        status: "active",
      },
    ]),
  };
});

import { People } from "../pages/People";

const renderPeople = () =>
  render(
    <MemoryRouter>
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <AuthProvider><People /></AuthProvider>
      </QueryClientProvider>
    </MemoryRouter>,
  );

beforeEach(() => localStorage.setItem("kanzen.token", "t"));

describe("People", () => {
  it("lists the household team with resolved avatar photoUrl and former status badge", async () => {
    renderPeople();
    const rows = await screen.findAllByTestId("person-row");
    expect(rows).toHaveLength(3);
    expect(screen.getByRole("link", { name: "Open Siti's record" })).toHaveAttribute("href", "/people/3");
    expect(within(rows[0]).getByRole("img", { name: "Lorna" })).toHaveAttribute("src", "https://cdn.example/lorna.jpg");
    expect(screen.getByText("Former")).toBeInTheDocument();
  });

  it("warns about an expiring work permit in the attention section", async () => {
    renderPeople();
    expect(await screen.findByText("Needs attention")).toBeInTheDocument();
    expect((await screen.findAllByText(/Permit · \d+d/)).length).toBeGreaterThan(0);
    expect(await screen.findByTestId("attention-row")).toHaveTextContent("Siti");
  });
});
