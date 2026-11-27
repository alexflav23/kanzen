import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { NlAnswer } from "../services/nl";

vi.mock("../services/inbox", () => ({
  search: vi.fn(async () => ({
    hits: [{ entityType: "asset", entityId: "a1", title: "Royal Oak", subtitle: "AP", route: "/inventory/a1" }],
  })),
}));

const h = vi.hoisted(() => ({
  canImpl: (_resource: string, _level?: string): boolean => true,
  nlQuery: vi.fn<(...args: unknown[]) => Promise<NlAnswer>>(async () => ({
    prompt: "how many watches do I have",
    intent: "count:asset",
    answer: "3 watch(s) in the registry.",
    count: 3,
    items: [],
    citations: [
      {
        entityType: "asset",
        entityId: "a1",
        title: "Royal Oak 15500ST",
        passage: "Located at Wardian Vault",
        documentId: null,
        route: "/inventory/a1",
      },
    ],
    confidence: 0.94,
    abstained: false,
    proposedAction: null,
  })),
  confirmNlProposal: vi.fn(async (id: string) => ({
    proposalId: id,
    status: "confirmed",
    entityType: "task",
    entityId: "t-99",
    summary: "Create task “Service the Wardian boiler”",
  })),
  dismissNlProposal: vi.fn(async () => ({ ok: true })),
}));

vi.mock("../services/nl", () => ({
  nlQuery: h.nlQuery,
  confirmNlProposal: h.confirmNlProposal,
  dismissNlProposal: h.dismissNlProposal,
}));

vi.mock("../state/AuthContext", () => ({
  useAuth: () => ({ token: "t", can: h.canImpl }),
}));

import { CommandPalette } from "../components/CommandPalette";

const openPalette = () => fireEvent.keyDown(window, { key: "k", metaKey: true });

beforeEach(() => {
  h.canImpl = () => true;
  h.nlQuery.mockClear();
  h.confirmNlProposal.mockClear();
  h.dismissNlProposal.mockClear();
});

describe("CommandPalette — ⌘K Ask, Citations & Guarded Actions (#17)", () => {
  it("opens on ⌘K, runs an NL question for any user with search:read, and renders clickable citation chips", async () => {
    // Non-Principal Staff/Manager: can("*", "admin") is false, can("search", "read") is true
    h.canImpl = (res, lvl) => res === "search" && (!lvl || lvl === "read");

    render(<CommandPalette />);
    openPalette();
    const input = await screen.findByLabelText("Search");
    fireEvent.change(input, { target: { value: "how many watches do I have" } });
    const ask = await screen.findByTestId("cmdk-ask");
    fireEvent.click(ask);

    await waitFor(() => expect(h.nlQuery).toHaveBeenCalledWith("how many watches do I have", "t"));
    const ans = await screen.findByTestId("nl-answer");
    expect(ans).toHaveTextContent("3 watch(s) in the registry.");
    expect(ans).toHaveTextContent("Kanzen");
    expect(ans).toHaveTextContent("94% grounded");

    const citation = await screen.findByTestId("nl-citation");
    expect(citation).toHaveTextContent("Royal Oak 15500ST");
    fireEvent.click(citation);
    expect(window.location.pathname).toBe("/inventory/a1");
  });

  it("Enter in the search box also asks", async () => {
    render(<CommandPalette />);
    openPalette();
    const input = await screen.findByLabelText("Search");
    fireEvent.change(input, { target: { value: "what's due this week" } });
    fireEvent.keyDown(input, { key: "Enter" });
    await waitFor(() => expect(h.nlQuery).toHaveBeenCalled());
    expect(await screen.findByTestId("nl-answer")).toBeInTheDocument();
  });

  it("renders a transparent abstention notice on low-confidence answers", async () => {
    h.nlQuery.mockResolvedValueOnce({
      prompt: "what is on mars",
      intent: "abstain",
      answer: "I couldn't find grounded household records to answer that.",
      count: null,
      items: [],
      citations: [],
      confidence: 0.12,
      abstained: true,
      proposedAction: null,
    });

    render(<CommandPalette />);
    openPalette();
    const input = await screen.findByLabelText("Search");
    fireEvent.change(input, { target: { value: "what is on mars" } });
    fireEvent.keyDown(input, { key: "Enter" });

    expect(await screen.findByTestId("nl-abstained-notice")).toBeInTheDocument();
    expect(screen.queryByTestId("nl-citation")).not.toBeInTheDocument();
  });

  it("renders guarded NL action proposals and only executes on explicit Confirm action click", async () => {
    h.nlQuery.mockResolvedValueOnce({
      prompt: "Create a task to service the Wardian boiler next Friday",
      intent: "propose:task.create",
      answer: "Ready to confirm: Create task “Service the Wardian boiler”. Nothing has been created yet.",
      count: null,
      items: [],
      citations: [],
      confidence: 0.95,
      abstained: false,
      proposedAction: {
        proposalId: "prop-42",
        actionType: "task.create",
        summary: "Create task “Service the Wardian boiler”",
        fields: { title: "Service the Wardian boiler", priority: "high", propertyName: "Wardian" },
        status: "pending",
        requiresConfirmation: true,
      },
    });

    render(<CommandPalette />);
    openPalette();
    const input = await screen.findByLabelText("Search");
    fireEvent.change(input, { target: { value: "Create a task to service the Wardian boiler next Friday" } });
    fireEvent.keyDown(input, { key: "Enter" });

    expect(await screen.findByTestId("nl-action-proposal")).toBeInTheDocument();
    // Crucial safety check: asking did NOT execute confirmNlProposal automatically
    expect(h.confirmNlProposal).not.toHaveBeenCalled();

    const confirmBtn = screen.getByTestId("nl-confirm-action");
    fireEvent.click(confirmBtn);
    await waitFor(() => expect(h.confirmNlProposal).toHaveBeenCalledWith("prop-42", "t"));
    expect(await screen.findByTestId("nl-proposal-confirmed")).toHaveTextContent("Confirmed");
  });

  it("allows dismissing a guarded NL action proposal without executing", async () => {
    h.nlQuery.mockResolvedValueOnce({
      prompt: "Add sparkling water to the Waitrose list",
      intent: "propose:list_item.add",
      answer: "Ready to confirm: Add 1× “sparkling water” to Waitrose.",
      count: null,
      items: [],
      citations: [],
      confidence: 0.95,
      abstained: false,
      proposedAction: {
        proposalId: "prop-88",
        actionType: "list_item.add",
        summary: "Add 1× “sparkling water” to Waitrose",
        fields: { itemName: "sparkling water", listName: "Waitrose", qty: "1" },
        status: "pending",
        requiresConfirmation: true,
      },
    });

    render(<CommandPalette />);
    openPalette();
    const input = await screen.findByLabelText("Search");
    fireEvent.change(input, { target: { value: "Add sparkling water to the Waitrose list" } });
    fireEvent.keyDown(input, { key: "Enter" });

    const dismissBtn = await screen.findByTestId("nl-dismiss-action");
    fireEvent.click(dismissBtn);
    await waitFor(() => expect(h.dismissNlProposal).toHaveBeenCalledWith("prop-88", "t"));
    expect(h.confirmNlProposal).not.toHaveBeenCalled();
    expect(await screen.findByTestId("nl-proposal-dismissed")).toBeInTheDocument();
  });
});
