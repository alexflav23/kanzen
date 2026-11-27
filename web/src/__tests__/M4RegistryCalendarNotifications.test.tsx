import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router-dom";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AuthProvider } from "../state/AuthContext";
import { ThemeProvider } from "../theme/ThemeContext";
import { ApiError } from "../services/http";

const h = vi.hoisted(() => ({
  unfurlMock: vi.fn(),
  rescheduleMock: vi.fn(async () => ({ ok: true })),
  updateEventMock: vi.fn(async () => ({ ok: true })),
  deleteEventMock: vi.fn(async () => ({ ok: true })),
  createEventMock: vi.fn(async () => ({
    id: "ev-rec",
    title: "Weekly Standup",
    startOn: "2026-06-01",
    startTime: "09:00",
    endTime: "09:30",
    category: "manual",
    source: "manual",
    readOnly: false,
    timeZone: "Europe/London",
    rrule: "FREQ=WEEKLY",
  })),
  savePrefsMock: vi.fn(async (body) => ({
    preferences: { ...body, updatedAt: "2026-06-01T10:00:00Z" },
    policy: {
      allowedChannels: ["in_app", "email", "push"],
      mandatoryEventTypes: ["security.alert"],
      urgentEventTypes: ["security.alert", "defect.urgent"],
    },
    deferred: [],
    supportedEventTypes: ["task.completed", "security.alert"],
  })),
  listAssetsMock: vi.fn(async (_tok: string | null, filters: { withPhoto?: boolean } = {}) => {
    const all = [
      {
        id: "a-photo",
        title: "Royal Oak 15500ST",
        maker: "Audemars Piguet",
        categoryId: "cat-watch",
        trackingMode: "unique",
        quantity: 1,
        ownershipStatus: "owned",
        acquisitionCostMinor: 1850000,
        acquisitionCurrency: "GBP",
        heroUrl: "https://cdn.test/blobs/tok?size=medium",
        hasPhoto: true,
        tags: [{ id: "tg-1", name: "Vaulted" }],
        attributes: {},
      },
      {
        id: "a-empty",
        title: "Unphotographed Sculpture",
        maker: "Moore",
        categoryId: "cat-watch",
        trackingMode: "unique",
        quantity: 1,
        ownershipStatus: "owned",
        acquisitionCostMinor: null,
        acquisitionCurrency: null,
        heroUrl: null,
        hasPhoto: false,
        tags: [],
        attributes: {},
      },
    ];
    return filters.withPhoto ? all.filter((x) => x.hasPhoto) : all;
  }),
}));

vi.mock("../services/unfurl", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../services/unfurl")>();
  return {
    ...actual,
    unfurlUrl: h.unfurlMock,
  };
});

vi.mock("../services/collabInbox", () => ({
  getComments: vi.fn(async () => [
    {
      id: "cm-1",
      authorId: "u-1",
      authorName: "Flavian",
      body: "Inspect /inventory/11111111-1111-1111-1111-111111111111 and /inventory/22222222-2222-2222-2222-222222222222 please",
      mentions: [],
      createdAt: new Date().toISOString(),
      updatedAt: null,
    },
  ]),
  addComment: vi.fn(),
  editComment: vi.fn(),
  listCollabLinks: vi.fn(async () => []),
  searchCollabLinkTargets: vi.fn(async () => []),
  addCollabLink: vi.fn(),
  removeCollabLink: vi.fn(),
}));

vi.mock("../services/people", () => ({
  listPeople: vi.fn(async () => []),
}));

vi.mock("../services/collections", () => ({
  listCollections: vi.fn(async () => [
    {
      id: "col-1",
      name: "Global Art",
      description: "Multi-currency works",
      memberCount: 3,
      displayCurrency: "GBP",
      displayCurrencyOverride: null,
      convertedTotalMinor: null,
      fxAsOf: "2026-06-01",
      unconvertibleCount: 1,
      nativeBreakdown: [
        { currency: "GBP", totalMinor: 1000000, assetCount: 2 },
        { currency: "AED", totalMinor: 5000000, assetCount: 1 },
      ],
    },
  ]),
  getMembers: vi.fn(async () => []),
  createCollection: vi.fn(),
  updateCollection: vi.fn(),
  removeMember: vi.fn(),
}));

vi.mock("../services/groups", () => ({
  GROUP_KINDS: ["order", "set", "rig", "other"],
  listGroups: vi.fn(async () => [
    { id: "grp-1", name: "Dining Chairs Set", kind: "set", notes: "8 chairs", memberCount: 1 },
  ]),
  getGroupMembers: vi.fn(async () => [{ assetId: "a-photo", title: "Royal Oak 15500ST" }]),
  createGroup: vi.fn(),
  addToGroup: vi.fn(),
  removeFromGroup: vi.fn(),
}));

vi.mock("../services/documents", () => ({
  listDocuments: vi.fn(async () => [
    {
      id: "doc-1",
      name: "service-photo.jpg",
      category: "service",
      contentType: "image/jpeg",
      sizeBytes: 4096,
      sha256: "abc",
      visibility: "household",
      source: "manual",
      propertyId: null,
      immutable: true,
      createdAt: "2026-06-01T10:00:00Z",
      thumbStatus: "ready",
      thumbnailUrl: "https://cdn.test/blobs/doc1?size=medium",
      attachments: [
        { targetType: "property", targetId: "p-1", status: "accessible", label: "Belgravia House", href: "/properties/p-1" },
        { targetType: "asset", targetId: "a-priv", status: "restricted", label: null, href: null },
        { targetType: "task", targetId: "t-gone", status: "deleted", label: null, href: null },
      ],
    },
  ]),
  uploadDocument: vi.fn(),
  fileToBase64: vi.fn(async () => ""),
  documentDownloadUrl: vi.fn(async () => ({ url: "https://cdn.test/blobs/doc1?size=large", expiresInSeconds: 300 })),
  regenerateThumbs: vi.fn(),
}));

vi.mock("../services/drive", () => ({
  listDriveFiles: vi.fn(async () => ({ requiredScopes: [], files: [] })),
  importDriveFile: vi.fn(),
  exportDocumentToDrive: vi.fn(),
}));

vi.mock("../services/assets", () => ({
  listAssets: h.listAssetsMock,
  createAsset: vi.fn(),
  getTemplate: vi.fn(async () => []),
}));
vi.mock("../services/categories", () => ({
  listCategories: vi.fn(async () => [{ id: "cat-watch", name: "Watches", parentId: null }]),
}));
vi.mock("../services/properties", () => ({ listProperties: vi.fn(async () => []) }));
vi.mock("../services/locations", () => ({ listLocations: vi.fn(async () => []) }));
vi.mock("../services/tags", () => ({ listTags: vi.fn(async () => []) }));
vi.mock("../services/brands", () => ({ searchBrands: vi.fn(async () => []), recordBrand: vi.fn() }));
vi.mock("../services/insights", () => ({
  getRegistryHealth: vi.fn(async () => ({ total: 2, photographedPct: 50, categorisedPct: 100, locatedPct: 50, proofPct: 50 })),
}));

vi.mock("../services/calendar", () => {
  const pad = (n: number) => String(n).padStart(2, "0");
  const today = new Date();
  const todayStr = `${today.getFullYear()}-${pad(today.getMonth() + 1)}-${pad(today.getDate())}`;
  return {
    listEvents: vi.fn(async () => [
      {
        id: "rec-1",
        title: "Weekly Estate Standup",
        startOn: todayStr,
        startTime: "09:30",
        endTime: "10:00",
        category: "manual",
        source: "manual",
        readOnly: false,
        timeZone: "Europe/London",
        rrule: "FREQ=WEEKLY;BYDAY=MO",
        occurrenceAt: `${todayStr}T08:30:00Z`,
      },
    ]),
    createEvent: h.createEventMock,
    updateEvent: h.updateEventMock,
    deleteEvent: h.deleteEventMock,
    rescheduleEvent: h.rescheduleMock,
    getCalendarFeed: vi.fn(async () => ({ httpUrl: "https://kanzen.test/feed.ics", webcalUrl: "webcal://kanzen.test/feed.ics" })),
  };
});

vi.mock("../services/notifications", () => ({
  getNotifications: vi.fn(async () => ({ unread: 0, items: [] })),
  markRead: vi.fn(async () => ({ ok: true })),
  getDeliveryDlq: vi.fn(async () => ({ emails: [], pushes: [], totalCount: 0 })),
  replayDeliveryDlq: vi.fn(async () => ({ replayedEmails: 0, replayedPushes: 0 })),
  getNotificationPreferences: vi.fn(async () => ({
    preferences: {
      timeZone: "Europe/London",
      quietHoursEnabled: true,
      quietStartLocal: "22:00",
      quietEndLocal: "07:00",
      channelMatrix: { "task.completed": ["in_app", "push"] },
      updatedAt: "2026-06-01T10:00:00Z",
    },
    policy: {
      allowedChannels: ["in_app", "email", "push"],
      mandatoryEventTypes: ["security.alert"],
      urgentEventTypes: ["security.alert", "defect.urgent"],
    },
    deferred: [
      {
        id: "def-1",
        channel: "email",
        eventType: "task.completed",
        title: "Task completed",
        deliverAfter: "2026-06-02T06:00:00Z",
        status: "queued",
        attempts: 0,
        lastError: null,
        createdAt: "2026-06-01T23:10:00Z",
        deliveredAt: null,
      },
    ],
    supportedEventTypes: ["task.completed", "security.alert"],
  })),
  updateNotificationPreferences: h.savePrefsMock,
  updateNotificationPolicy: vi.fn(),
  releaseDeferredNotifications: vi.fn(async () => ({
    processed: 1,
    delivered: 1,
    cancelledByPreference: 0,
    skippedRevokedDevice: 0,
    retried: 0,
    failed: 0,
  })),
}));

import { CollabPanel } from "../components/CollabPanel";
import { Collections } from "../pages/Collections";
import { Documents } from "../pages/Documents";
import { Inventory } from "../pages/Inventory";
import { Calendar } from "../pages/Calendar";
import { Notifications } from "../pages/Notifications";

const wrap = (ui: React.ReactNode) =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter>
        <AuthProvider>
          <ThemeProvider>{ui}</ThemeProvider>
        </AuthProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  );

beforeEach(() => {
  vi.clearAllMocks();
  localStorage.setItem("kanzen.token", "tok-m4");
});

describe("M4 (#28, #34, #36) — Unfurl, Collections/Documents/Inventory, Calendar RRULE & Notification Quiet Hours", () => {
  it("#28 — CollabPanel unfurls authorized Kanzen URLs with medium thumbnail and falls back cleanly on 404", async () => {
    h.unfurlMock.mockImplementation(async (url: string) => {
      if (url.includes("11111111")) {
        return {
          entityType: "asset",
          entityId: "11111111-1111-1111-1111-111111111111",
          title: "Patek 5711",
          subtitle: "Patek Philippe",
          thumbnailUrl: "https://cdn.test/blobs/patek?size=medium",
          href: "/inventory/11111111-1111-1111-1111-111111111111",
        };
      }
      throw new ApiError(404, "unfurl_unavailable", "unfurl_unavailable");
    });

    wrap(<CollabPanel entityType="task" entityId="t-1" />);
    const chip = await screen.findByTestId("link-preview-chip");
    expect(chip).toHaveTextContent("Patek 5711");
    expect(within(chip).getByTestId("link-preview-thumb")).toHaveAttribute(
      "src",
      "https://cdn.test/blobs/patek?size=medium",
    );

    const fallback = await screen.findByTestId("link-preview-fallback");
    expect(fallback).toHaveTextContent("/inventory/22222222-2222-2222-2222-222222222222");
  });

  it("#28 — Collections shows per-currency breakdown + missing-FX warning and switches to Asset groups tab", async () => {
    wrap(<Collections />);
    expect(await screen.findByText("Global Art")).toBeInTheDocument();
    expect(screen.getByTestId("collection-breakdown")).toHaveTextContent("GBP");
    expect(screen.getByTestId("collection-breakdown")).toHaveTextContent("AED");
    expect(screen.getByTestId("collection-unconvertible")).toHaveTextContent("1 missing FX");

    fireEvent.click(screen.getByTestId("tab-asset-groups"));
    expect(await screen.findByText("Dining Chairs Set")).toBeInTheDocument();
    fireEvent.click(screen.getByTestId("asset-group-row"));
    expect(await screen.findByTestId("asset-group-member")).toHaveTextContent("Royal Oak 15500ST");
  });

  it("#28 — Documents renders medium thumbnails and accessible / Restricted record / Deleted record attachment badges", async () => {
    wrap(<Documents />);
    const thumb = await screen.findByTestId("doc-thumb");
    expect(thumb).toHaveAttribute("src", "https://cdn.test/blobs/doc1?size=medium");

    fireEvent.click(screen.getByRole("button", { name: "List" }));
    expect(await screen.findByTestId("doc-att-accessible")).toHaveTextContent("Belgravia House");
    expect(screen.getByTestId("doc-att-restricted")).toHaveTextContent("Restricted record");
    expect(screen.getByTestId("doc-att-deleted")).toHaveTextContent("Deleted record");
  });

  it("#28 — Inventory renders batch tag pills, category placeholder, and filters by With photo", async () => {
    wrap(<Inventory />);
    expect(await screen.findAllByTestId("asset-card")).toHaveLength(2);
    expect(screen.getByTestId("asset-tag-pill")).toHaveTextContent("Vaulted");
    expect(screen.getByTestId("asset-photo-placeholder")).toHaveTextContent("Watches");

    fireEvent.click(screen.getByTestId("filter-with-photo"));
    await waitFor(() =>
      expect(h.listAssetsMock).toHaveBeenCalledWith("tok-m4", expect.objectContaining({ withPhoto: true })),
    );
  });

  it("#34 — Calendar supports keyboard Alt+Arrow rescheduling and prompts This / Future / Series scope on recurring events", async () => {
    wrap(<Calendar />);
    const chip = await screen.findByTestId("cal-chip");
    expect(chip).toHaveTextContent("Weekly Estate Standup");

    // Keyboard reschedule: Alt + ArrowRight shifts by +1 day
    fireEvent.keyDown(chip, { key: "ArrowRight", altKey: true });
    await waitFor(() =>
      expect(h.rescheduleMock).toHaveBeenCalledWith(
        "tok-m4",
        "rec-1",
        expect.objectContaining({ scope: "this" }),
      ),
    );

    // Clicking recurring event opens EventDetailModal with Recurring event scope radio group
    fireEvent.click(chip);
    const modal = await screen.findByTestId("event-detail");
    expect(within(modal).getByTestId("recurrence-scope-prompt")).toBeInTheDocument();
    fireEvent.click(within(modal).getByTestId("scope-future"));
    fireEvent.click(within(modal).getByTestId("event-delete"));
    fireEvent.click(within(modal).getByTestId("event-delete-confirm"));
    await waitFor(() =>
      expect(h.deleteEventMock).toHaveBeenCalledWith(
        "tok-m4",
        "rec-1",
        expect.objectContaining({ scope: "future" }),
      ),
    );
  });

  it("#36 — Notifications renders quiet-hours timezone controls, mandatory locked events, deferred queue & saves preferences", async () => {
    wrap(<Notifications />);
    const qhCard = await screen.findByTestId("quiet-hours-card");
    expect(qhCard).toHaveTextContent("Urgent events bypass quiet hours immediately: security.alert, defect.urgent");
    expect(screen.getByTestId("pref-row-security.alert")).toHaveTextContent("Mandatory");
    expect(screen.getByTestId("deferred-queue-card")).toHaveTextContent("Task completed");

    fireEvent.change(screen.getByLabelText("Notification timezone"), { target: { value: "Asia/Singapore" } });
    fireEvent.click(screen.getByTestId("save-notif-prefs"));
    await waitFor(() =>
      expect(h.savePrefsMock).toHaveBeenCalledWith(
        expect.objectContaining({ timeZone: "Asia/Singapore", quietHoursEnabled: true }),
        "tok-m4",
      ),
    );
  });
});
