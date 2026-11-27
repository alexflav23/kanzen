import { z } from "zod";
import { api } from "./http";

/** F44 / Issue #12 — Google Workspace connection, operational mailboxes, and Gmail/Calendar queue health. */
export const WorkspaceQueueItemSchema = z.object({
  id: z.string(),
  queue: z.string(),
  subjectId: z.string(),
  op: z.string(),
  status: z.string(),
  attempts: z.number(),
  maxAttempts: z.number(),
  lastError: z.string().nullable(),
  nextAttemptAt: z.string(),
  deadLetteredAt: z.string().nullable(),
});
export type WorkspaceQueueItem = z.infer<typeof WorkspaceQueueItemSchema>;

export const WorkspaceQueueSummarySchema = z.object({
  pending: z.number(),
  retrying: z.number(),
  deadLetter: z.number(),
  failed: z.number(),
});

export const WorkspaceQueueHealthSchema = z.object({
  gmail: WorkspaceQueueSummarySchema,
  calendar: WorkspaceQueueSummarySchema,
  items: z.array(WorkspaceQueueItemSchema),
});
export type WorkspaceQueueHealth = z.infer<typeof WorkspaceQueueHealthSchema>;

export const WorkspaceStatus = z.object({
  connected: z.boolean(),
  domain: z.string().nullable(),
  validated: z.boolean(),
  validationError: z.string().nullable(),
  calendarId: z.string().nullable().optional(),
  calendarDirection: z.string().nullable().optional(),
  encryptedAtRest: z.boolean().optional(),
  keyVersion: z.number().nullable().optional(),
  operationalMailboxes: z.array(z.string()).optional(),
  queues: WorkspaceQueueHealthSchema.nullable().optional(),
});
export type WorkspaceStatus = z.infer<typeof WorkspaceStatus>;

export const RetryQueueResultSchema = z.object({
  gmailRetried: z.number(),
  calendarRetried: z.number(),
  queues: WorkspaceQueueHealthSchema,
});

export const CalendarSyncResultSchema = z.object({
  pushed: z.number(),
  pulledUpserted: z.number(),
  pulledDeleted: z.number(),
  nextSyncToken: z.string().nullable(),
});

export const getWorkspaceStatus = (token: string | null) =>
  api("/api/workspace", WorkspaceStatus, { token });

export const getWorkspaceQueues = (token: string | null) =>
  api("/api/workspace/queues", WorkspaceQueueHealthSchema, { token });

export const retryWorkspaceQueues = (
  req: { queue?: "gmail" | "calendar" | "all"; itemId?: string | null },
  token: string | null,
) =>
  api("/api/workspace/queues/retry", RetryQueueResultSchema, {
    method: "POST",
    body: req,
    token,
  });

export const syncWorkspaceCalendar = (token: string | null) =>
  api("/api/workspace/calendar/sync", CalendarSyncResultSchema, {
    method: "POST",
    token,
  });

export const setWorkspaceCalendar = (
  googleCalendarId: string,
  token: string | null,
  direction?: "push" | "pull" | "two_way",
) =>
  api("/api/workspace/calendar", WorkspaceStatus, {
    method: "POST",
    body: direction ? { googleCalendarId, direction } : { googleCalendarId },
    token,
  });

export type ConnectWorkspaceReq = {
  domain: string;
  serviceAccountEmail: string;
  serviceAccountJson: string;
};

export const connectWorkspace = (req: ConnectWorkspaceReq, token: string | null) =>
  api("/api/workspace/connect", WorkspaceStatus, { method: "POST", body: req, token });

export const ProvisionMailboxesResultSchema = z.object({
  mailboxes: z.array(z.string()),
});

export const provisionWorkspaceMailboxes = (token: string | null) =>
  api("/api/workspace/mailboxes/provision", ProvisionMailboxesResultSchema, {
    method: "POST",
    token,
  });
