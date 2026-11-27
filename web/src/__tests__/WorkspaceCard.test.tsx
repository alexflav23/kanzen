import { render, screen, fireEvent, waitFor, within } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi, type Mock } from "vitest";
import { AuthProvider } from "../state/AuthContext";

vi.mock("../services/workspace", () => ({
  getWorkspaceStatus: vi.fn(),
  connectWorkspace: vi.fn(),
  setWorkspaceCalendar: vi.fn(),
  retryWorkspaceQueues: vi.fn(),
}));

import { WorkspaceCard } from "../features/integrations/WorkspaceCard";
import {
  getWorkspaceStatus,
  connectWorkspace,
  setWorkspaceCalendar,
  retryWorkspaceQueues,
} from "../services/workspace";

const KEY = '{"type":"service_account","client_email":"k@p.iam.gserviceaccount.com","private_key":"-----BEGIN PRIVATE KEY-----\\nx\\n-----END PRIVATE KEY-----"}';

const renderCard = () =>
  render(
    <QueryClientProvider client={new QueryClient()}>
      <AuthProvider><WorkspaceCard /></AuthProvider>
    </QueryClientProvider>,
  );

beforeEach(() => {
  localStorage.setItem("kanzen.token", "t");
  (connectWorkspace as Mock).mockReset();
  (setWorkspaceCalendar as Mock).mockReset();
  (retryWorkspaceQueues as Mock).mockReset();
});

describe("F44 / #12 — WorkspaceCard", () => {
  it("shows 'Not connected' and a disabled Connect until a service-account key is pasted", async () => {
    (getWorkspaceStatus as Mock).mockResolvedValue({ connected: false, domain: null, validated: false, validationError: null });
    renderCard();
    expect(await screen.findByText("Not connected")).toBeInTheDocument();
    const btn = screen.getByRole("button", { name: "Connect Workspace" });
    expect(btn).toBeDisabled();

    fireEvent.change(screen.getByLabelText("Workspace domain"), { target: { value: "carter.com" } });
    fireEvent.change(screen.getByLabelText("Service-account email"), { target: { value: "k@p.iam.gserviceaccount.com" } });
    fireEvent.change(screen.getByLabelText("Service-account JSON key"), { target: { value: KEY } });
    expect(btn).toBeEnabled();
  });

  it("connects with the pasted reference and then clears the key from the form", async () => {
    (getWorkspaceStatus as Mock).mockResolvedValue({ connected: false, domain: null, validated: false, validationError: null });
    (connectWorkspace as Mock).mockResolvedValue({ connected: true, domain: "carter.com", validated: true, validationError: null });
    renderCard();
    await screen.findByText("Not connected");
    fireEvent.change(screen.getByLabelText("Workspace domain"), { target: { value: "carter.com" } });
    fireEvent.change(screen.getByLabelText("Service-account email"), { target: { value: "k@p.iam.gserviceaccount.com" } });
    const json = screen.getByLabelText("Service-account JSON key") as HTMLTextAreaElement;
    fireEvent.change(json, { target: { value: KEY } });
    fireEvent.click(screen.getByRole("button", { name: "Connect Workspace" }));
    await waitFor(() =>
      expect(connectWorkspace).toHaveBeenCalledWith(
        { domain: "carter.com", serviceAccountEmail: "k@p.iam.gserviceaccount.com", serviceAccountJson: KEY },
        "t",
      ),
    );
    await waitFor(() => expect(json.value).toBe(""));
  });

  it("shows a validated/connected status and provisioned operational mailboxes when connected", async () => {
    (getWorkspaceStatus as Mock).mockResolvedValue({
      connected: true,
      domain: "carter.com",
      validated: true,
      validationError: null,
      encryptedAtRest: true,
      operationalMailboxes: ["deliveries@carter.com", "accounts@carter.com", "house@carter.com"],
    });
    renderCard();
    expect(await screen.findByText("Connected · carter.com")).toBeInTheDocument();
    expect(screen.getByText("Service account validated")).toBeInTheDocument();
    expect(screen.getByText("Encrypted")).toBeInTheDocument();
    expect(screen.getByText("deliveries@carter.com")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Reconnect" })).toBeInTheDocument();
  });

  it("F07 Path B — when connected, maps a Google calendar (and hides the mapping when not connected)", async () => {
    (getWorkspaceStatus as Mock).mockResolvedValue({ connected: true, domain: "carter.com", validated: true, validationError: null, calendarId: null });
    (setWorkspaceCalendar as Mock).mockResolvedValue({ connected: true, domain: "carter.com", validated: true, validationError: null, calendarId: "house@group.calendar.google.com" });
    renderCard();
    const map = await screen.findByTestId("calendar-map");
    fireEvent.change(within(map).getByLabelText("Google Calendar sync"), { target: { value: "house@group.calendar.google.com" } });
    fireEvent.click(within(map).getByRole("button", { name: "Connect calendar" }));
    await waitFor(() => expect(setWorkspaceCalendar).toHaveBeenCalledWith("house@group.calendar.google.com", "t"));
  });

  it("hides the calendar mapping until Workspace is connected", async () => {
    (getWorkspaceStatus as Mock).mockResolvedValue({ connected: false, domain: null, validated: false, validationError: null, calendarId: null });
    renderCard();
    await screen.findByText("Not connected");
    expect(screen.queryByTestId("calendar-map")).toBeNull();
  });

  it("surfaces a pending validation error from the seam", async () => {
    (getWorkspaceStatus as Mock).mockResolvedValue({ connected: true, domain: "carter.com", validated: false, validationError: "hd mismatch" });
    renderCard();
    expect(await screen.findByText("Connected · carter.com")).toBeInTheDocument();
    expect(screen.getByText("hd mismatch")).toBeInTheDocument();
    expect(screen.getByText("Pending")).toBeInTheDocument();
  });

  it("#12 — surfaces Gmail & Calendar queue health (retrying / dead_letter) and triggers operator retry", async () => {
    (getWorkspaceStatus as Mock).mockResolvedValue({
      connected: true,
      domain: "carter.com",
      validated: true,
      validationError: null,
      queues: {
        gmail: { pending: 0, retrying: 1, deadLetter: 1, failed: 0 },
        calendar: { pending: 2, retrying: 0, deadLetter: 0, failed: 0 },
        items: [
          {
            id: "qi-1",
            queue: "gmail",
            subjectId: "m-1",
            op: "send",
            status: "dead_letter",
            attempts: 5,
            maxAttempts: 5,
            lastError: "429 Quota exceeded",
            nextAttemptAt: "2026-06-01T12:05:00Z",
            deadLetteredAt: "2026-06-01T12:05:00Z",
          },
        ],
      },
    });
    (retryWorkspaceQueues as Mock).mockResolvedValue({
      gmailRetried: 1,
      calendarRetried: 0,
      queues: {
        gmail: { pending: 1, retrying: 0, deadLetter: 0, failed: 0 },
        calendar: { pending: 2, retrying: 0, deadLetter: 0, failed: 0 },
        items: [],
      },
    });
    renderCard();
    const qSection = await screen.findByTestId("workspace-queues");
    expect(within(qSection).getByTestId("gmail-queue-summary")).toHaveTextContent("1 retrying · 1 dead-letter");
    expect(within(qSection).getByText("429 Quota exceeded")).toBeInTheDocument();

    fireEvent.click(within(qSection).getByTestId("retry-queue-item-qi-1"));
    await waitFor(() =>
      expect(retryWorkspaceQueues).toHaveBeenCalledWith({ queue: "all", itemId: "qi-1" }, "t"),
    );
  });
});
