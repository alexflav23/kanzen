import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AuthProvider } from "../state/AuthContext";
import type { DlqOverview } from "../services/notifications";

const makeJwt = (role: string) => {
  const header = btoa(JSON.stringify({ alg: "HS256", typ: "JWT" }));
  const payload = btoa(
    JSON.stringify({
      sub: "flavian@kanzen.local",
      email: "flavian@kanzen.local",
      "custom:role": role,
      exp: Math.floor(Date.now() / 1000) + 3600,
    }),
  );
  return `${header}.${payload}.sig`;
};

const h = vi.hoisted(() => ({
  items: [
    {
      id: "n1",
      type: "task.completed",
      title: "Task completed",
      body: "Marcia serviced the boiler",
      subjectType: "task",
      subjectId: null,
      channels: ["in_app", "push"],
      read: false,
      createdAt: new Date().toISOString(),
    },
    {
      id: "n2",
      type: "bill.variance_flagged",
      title: "A bill is outside its expected range",
      body: "British Gas +15%",
      subjectType: "bill",
      subjectId: null,
      channels: ["in_app"],
      read: true,
      createdAt: new Date(Date.now() - 3 * 3600_000).toISOString(),
    },
  ],
  dlq: {
    emails: [
      {
        id: "e-dlq-1",
        channel: "email",
        recipient: "owner@kanzen.family",
        title: "Weekly digest",
        attempts: 5,
        lastError: "SES 503 Service Unavailable",
        createdAt: new Date().toISOString(),
      },
    ],
    pushes: [],
    totalCount: 1,
  } as DlqOverview,
  replayCalls: [] as Array<{ channel?: string; ids?: string[] }>,
}));

vi.mock("../services/auth", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../services/auth")>();
  return {
    ...actual,
    getMe: vi.fn(async () => ({
      userId: "10000000-0000-0000-0000-000000000001",
      email: "flavian@kanzen.local",
      displayName: "Flavian",
      role: "principal",
      impersonatedBy: null,
      colour: "#4F46E5",
      photoUrl: null,
      permissions: [{ resource: "*", field: null, level: "admin" as const }],
    })),
  };
});

vi.mock("../services/notifications", () => ({
  getNotifications: async () => ({ unread: h.items.filter((i) => !i.read).length, items: h.items }),
  markRead: async (id: string) => {
    h.items = h.items.map((i) => (i.id === id ? { ...i, read: true } : i));
    return { ok: true };
  },
  getDeliveryDlq: async () => h.dlq,
  replayDeliveryDlq: async (opts: { channel?: string; ids?: string[] }) => {
    h.replayCalls.push(opts);
    h.dlq = { emails: [], pushes: [], totalCount: 0 };
    return { replayedEmails: 1, replayedPushes: 0 };
  },
}));

import { Notifications } from "../pages/Notifications";

const renderNotifs = () =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <AuthProvider>
        <Notifications />
      </AuthProvider>
    </QueryClientProvider>,
  );

beforeEach(() => {
  h.items = [
    {
      id: "n1",
      type: "task.completed",
      title: "Task completed",
      body: "Marcia serviced the boiler",
      subjectType: "task",
      subjectId: null,
      channels: ["in_app", "push"],
      read: false,
      createdAt: new Date().toISOString(),
    },
    {
      id: "n2",
      type: "bill.variance_flagged",
      title: "A bill is outside its expected range",
      body: "British Gas +15%",
      subjectType: "bill",
      subjectId: null,
      channels: ["in_app"],
      read: true,
      createdAt: new Date(Date.now() - 3 * 3600_000).toISOString(),
    },
  ];
  h.dlq = {
    emails: [
      {
        id: "e-dlq-1",
        channel: "email",
        recipient: "owner@kanzen.family",
        title: "Weekly digest",
        attempts: 5,
        lastError: "SES 503 Service Unavailable",
        createdAt: new Date().toISOString(),
      },
    ],
    pushes: [],
    totalCount: 1,
  };
  h.replayCalls = [];
  localStorage.setItem("kanzen.token", "t");
});

describe("Notifications & Delivery DLQ (#15)", () => {
  it("lists notifications with an unread count and marks one read", async () => {
    renderNotifs();
    expect(screen.getByRole("heading", { name: "Notifications" })).toBeInTheDocument();
    expect(await screen.findByText("1 unread")).toBeInTheDocument();
    expect(screen.getAllByTestId("notification-row")).toHaveLength(2);
    expect(screen.getByText("Marcia serviced the boiler")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Mark read" }));
    await waitFor(() => expect(screen.queryByText("1 unread")).not.toBeInTheDocument());
  });

  it("shows the Principal delivery health & dead-letter replay card and replays dead-lettered items", async () => {
    localStorage.setItem("kanzen.token", makeJwt("principal"));
    renderNotifs();

    const dlqCard = await screen.findByTestId("dlq-card");
    expect(dlqCard).toHaveTextContent("1 dead-lettered");
    expect(dlqCard).toHaveTextContent("Weekly digest");
    expect(dlqCard).toHaveTextContent("SES 503 Service Unavailable");

    fireEvent.click(screen.getByTestId("dlq-replay-all"));
    await waitFor(() => expect(h.replayCalls).toHaveLength(1));
    await waitFor(() => expect(screen.getByTestId("dlq-card")).toHaveTextContent("Healthy"));
  });
});
