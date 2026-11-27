import { z } from "zod";
import { api } from "./http";

/** F34 / Issue #15 — In-app notifications, push device revocation, and Principal DLQ inspection & replay. */
export const NotificationSchema = z.object({
  id: z.string(),
  type: z.string(),
  title: z.string(),
  body: z.string().nullable(),
  subjectType: z.string().nullable(),
  subjectId: z.string().nullable(),
  channels: z.array(z.string()),
  read: z.boolean(),
  createdAt: z.string(),
});
export type Notification = z.infer<typeof NotificationSchema>;

export const InboxSchema = z.object({ unread: z.number(), items: z.array(NotificationSchema) });
export type Inbox = z.infer<typeof InboxSchema>;
const OkSchema = z.object({ ok: z.boolean() });

export const DlqItemSchema = z.object({
  id: z.string(),
  channel: z.string(),
  recipient: z.string(),
  title: z.string(),
  attempts: z.number(),
  lastError: z.string().nullable(),
  createdAt: z.string(),
});
export type DlqItem = z.infer<typeof DlqItemSchema>;

export const DlqOverviewSchema = z.object({
  emails: z.array(DlqItemSchema),
  pushes: z.array(DlqItemSchema),
  totalCount: z.number(),
});
export type DlqOverview = z.infer<typeof DlqOverviewSchema>;

export const ReplayDlqResultSchema = z.object({
  replayedEmails: z.number(),
  replayedPushes: z.number(),
});
export type ReplayDlqResult = z.infer<typeof ReplayDlqResultSchema>;

export const getNotifications = (token: string | null) => api("/api/notifications", InboxSchema, { token });

export const markRead = (id: string, token: string | null) =>
  api(`/api/notifications/${id}/read`, OkSchema, { method: "POST", token });

export const getDeliveryDlq = (token: string | null) =>
  api("/api/notifications/dlq", DlqOverviewSchema, { token });

export const replayDeliveryDlq = (
  body: { channel?: "email" | "push"; ids?: string[] },
  token: string | null,
) => api("/api/notifications/dlq/replay", ReplayDlqResultSchema, { method: "POST", body, token });

export const revokePushDevice = (deviceToken: string, token: string | null) =>
  api(`/api/notifications/devices/${encodeURIComponent(deviceToken)}`, OkSchema, { method: "DELETE", token });
