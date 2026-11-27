import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router-dom";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AuthProvider } from "../state/AuthContext";
import { INBOX_TOUR_STORAGE_KEY } from "../components/InboxTour";

vi.mock("../services/collabInbox", () => ({
  listInboxes: async () => [{ id: "i1", address: "groceries@kanzen.family", label: "Groceries", kind: "shared", propertyId: null, openCount: 1 }],
  listThreads: async () => [
    { id: "t1", inboxId: "i1", subject: "Your Ocado order is on its way", snippet: "Delivery Friday · £142.50", fromName: "Ocado", lastMessageAt: new Date().toISOString(), unread: true, hasAttachments: true, status: "open", assigneeId: null, proposalCount: 1 },
  ],
  threadDetail: async () => ({
    thread: { id: "t1", inboxId: "i1", subject: "Your Ocado order is on its way", snippet: "", fromName: "Ocado", lastMessageAt: new Date().toISOString(), unread: false, hasAttachments: true, status: "open", assigneeId: null, proposalCount: 1 },
    messages: [{ id: "m1", direction: "inbound", fromAddr: "orders@ocado.com", sentAt: new Date().toISOString(), bodyText: "Your order totalling £142.50 will be delivered Friday.", bodyHtml: null }],
    proposals: [{ id: "p1", actionType: "create_receipt", status: "proposed", title: "Log the Ocado receipt + expense", summary: "£142.50 grocery receipt → expense + add to the Grocery list.", confidence: 0.93 }],
    comments: [],
    attachments: [
      { id: "at1", filename: "ocado-receipt.pdf", contentType: "application/pdf", sizeBytes: 84210, quarantineStatus: "clean", quarantineReason: null },
      { id: "at2", filename: "invoice.pdf.exe", contentType: "application/octet-stream", sizeBytes: 4096, quarantineStatus: "quarantined", quarantineReason: "dangerous_extension" },
    ],
    draft: null,
  }),
  getComments: vi.fn(async () => []),
  addComment: vi.fn(),
  editComment: vi.fn(),
  listCollabLinks: vi.fn(async () => []),
  searchCollabLinkTargets: vi.fn(async () => [
    { targetType: "asset", targetId: "a-rr", label: "Range Rover Autobiography", subtitle: "Land Rover" },
  ]),
  addCollabLink: vi.fn(async () => ({
    id: "lnk-1",
    entityType: "email_thread",
    entityId: "t1",
    targetType: "asset",
    targetId: "a-rr",
    label: "Range Rover Autobiography",
    role: "related",
  })),
  removeCollabLink: vi.fn(async () => ({ ok: true })),
  assignThread: vi.fn(), setThreadStatus: vi.fn(), addThreadComment: vi.fn(), saveDraft: vi.fn(), sendReply: vi.fn(),
  confirmProposal: vi.fn(async () => ({ created: "expense", recordType: "expense", label: "Ocado — logged for approval" })),
  rejectProposal: vi.fn(),
  syncInbox: vi.fn(async () => ({ fetched: 3, created: 3 })),
  proposalDetail: vi.fn(async () => ({
    id: "p1", threadId: "t1", actionType: "create_receipt", kind: "receipt", status: "proposed",
    title: "Log the Ocado receipt + expense", summary: null, confidence: 0.93,
    willCreate: "an expense, logged for approval — Kanzen never moves money.",
    payee: "Ocado", description: null, currency: "GBP", totalMinor: 14250, category: "Groceries",
    lineItems: [{ description: "Whole milk 2L ×2", amountMinor: 380 }, { description: "Sourdough loaf", amountMinor: 320 }],
    date: "2026-05-29", time: null, location: null, links: [],
  })),
}));
vi.mock("../services/people", () => ({ listPeople: async () => [{ id: "u1", name: "Marcia", role: "staff", jurisdiction: null, propertyId: null }] }));

import { Inbox } from "../pages/Inbox";

const renderInbox = () =>
  render(
    <QueryClientProvider client={new QueryClient()}>
      <MemoryRouter><AuthProvider><Inbox /></AuthProvider></MemoryRouter>
    </QueryClientProvider>,
  );

beforeEach(() => {
  localStorage.clear();
  localStorage.setItem("kanzen.token", "t");
});

describe("Inbox (collaborative)", () => {
  it("W9.1/F25 — selecting a mailbox reveals Sync, which pulls new mail from the source", async () => {
    const { syncInbox } = await import("../services/collabInbox");
    renderInbox();
    fireEvent.click((await screen.findAllByTestId("mailbox-tab"))[0]);
    fireEvent.click(screen.getByTestId("inbox-sync"));
    await waitFor(() => expect(syncInbox).toHaveBeenCalledWith("t", "i1"));
  });

  it("lists inboxes + threads, badges quarantined attachments, and confirms a proposal", async () => {
    renderInbox();
    expect(screen.getByRole("heading", { name: "Inbox" })).toBeInTheDocument();
    expect(await screen.findByText("Groceries")).toBeInTheDocument();
    const row = await screen.findByTestId("thread-row");
    expect(row).toHaveTextContent("Ocado");
    fireEvent.click(row);
    expect(await screen.findByTestId("thread-detail")).toBeInTheDocument();
    const proposal = await screen.findByTestId("agent-proposal");
    expect(proposal).toHaveTextContent("Log the Ocado receipt");
    expect(proposal).toHaveTextContent("93% sure");

    // Clean vs quarantined attachment indicators (#39)
    expect(await screen.findByTestId("attachment-clean")).toHaveTextContent("ocado-receipt.pdf");
    const quarantined = await screen.findByTestId("attachment-quarantined");
    expect(quarantined).toHaveTextContent("invoice.pdf.exe");
    expect(quarantined).toHaveTextContent("quarantined");

    fireEvent.click(proposal);
    const modal = await screen.findByTestId("proposal-modal");
    expect(await within(modal).findByTestId("proposal-total")).toHaveTextContent("142.50");
    expect(modal).toHaveTextContent("never moves money");
    expect(modal).toHaveTextContent("Whole milk");
    const { confirmProposal } = await import("../services/collabInbox");
    fireEvent.click(within(modal).getByTestId("proposal-confirm"));
    await waitFor(() => expect(confirmProposal).toHaveBeenCalledWith("p1", "t"));
  });

  it("#39 — shows the Guided Inbox Tour, steps through it, persists dismissal in localStorage, and reopens", async () => {
    renderInbox();
    const tour = await screen.findByTestId("inbox-tour");
    expect(within(tour).getByTestId("inbox-tour-step")).toHaveTextContent("Step 1 of 4");

    fireEvent.click(within(tour).getByTestId("inbox-tour-next"));
    expect(within(tour).getByTestId("inbox-tour-step")).toHaveTextContent("Step 2 of 4");
    expect(tour).toHaveTextContent("never auto-committed");

    fireEvent.click(within(tour).getByTestId("inbox-tour-dismiss"));
    expect(screen.queryByTestId("inbox-tour")).toBeNull();
    expect(localStorage.getItem(INBOX_TOUR_STORAGE_KEY)).toBe("1");

    fireEvent.click(screen.getByTestId("inbox-tour-reopen"));
    expect(await screen.findByTestId("inbox-tour")).toBeInTheDocument();
  });

  it("#39 — <CollabPanel> searches and links authorized records via the generic link picker", async () => {
    const { addCollabLink } = await import("../services/collabInbox");
    renderInbox();
    fireEvent.click(await screen.findByTestId("thread-row"));
    const panel = await screen.findByTestId("collab-panel");

    fireEvent.click(within(panel).getByTestId("collab-link-open"));
    const picker = await within(panel).findByTestId("collab-link-picker");
    const option = await within(picker).findByTestId("collab-link-option");
    expect(option).toHaveTextContent("Range Rover Autobiography");

    fireEvent.click(option);
    await waitFor(() =>
      expect(addCollabLink).toHaveBeenCalledWith(
        { entityType: "email_thread", entityId: "t1", targetType: "asset", targetId: "a-rr" },
        "t",
      ),
    );
  });
});
