import { z } from "zod";
import { api } from "./http";

/** F34 / Issues #15 & #36 — In-app notifications, per-channel/per-event preferences, quiet hours, deferred queue,
  * push device revocation, and Principal policy & DLQ inspection/replay. */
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

export const TenantPolicySchema = z.object({
  allowedChannels: z.array(z.string()),
  mandatoryEventTypes: z.array(z.string()),
  urgentEventTypes: z.array(z.string()),
  updatedBy: z.string().nullable().optional(),
  updatedAt: z.string().nullable().optional(),
});
export type TenantPolicy = z.infer<typeof TenantPolicySchema>;

export const UserPreferencesSchema = z.object({
  timeZone: z.string(),
  quietHoursEnabled: z.boolean(),
  quietStartLocal: z.string(),
  quietEndLocal: z.string(),
  channelMatrix: z.record(z.string(), z.array(z.string())),
  updatedAt: z.string().nullable().optional(),
});
export type UserPreferences = z.infer<typeof UserPreferencesSchema>;

export const DeferredNotificationSchema = z.object({
  id: z.string(),
  channel: z.string(),
  eventType: z.string(),
  title: z.string(),
  deliverAfter: z.string(),
  status: z.string(),
  attempts: z.number(),
  lastError: z.string().nullable().optional(),
  createdAt: z.string(),
  deliveredAt: z.string().nullable().optional(),
});
export type DeferredNotification = z.infer<typeof DeferredNotificationSchema>;

export const PreferencesBundleSchema = z.object({
  preferences: UserPreferencesSchema,
  policy: TenantPolicySchema,
  deferred: z.array(DeferredNotificationSchema),
  supportedEventTypes: z.array(z.string()),
});
export type PreferencesBundle = z.infer<typeof PreferencesBundleSchema>;

export const ReleaseSummarySchema = z.object({
  processed: z.number(),
  delivered: z.number(),
  cancelledByPreference: z.number(),
  skippedRevokedDevice: z.number(),
  retried: z.number(),
  failed: z.number(),
});
export type ReleaseSummary = z.infer<typeof ReleaseSummarySchema>;

export const getNotifications = (token: string | null) => api("/api/notifications", InboxSchema, { token });

export const markRead = (id: string, token: string | null) =>
  api(`/api/notifications/${id}/read`, OkSchema, { method: "POST", token });

export const getNotificationPreferences = (token: string | null) =>
  api("/api/notifications/preferences", PreferencesBundleSchema, { token });

export const updateNotificationPreferences = (
  body: {
    timeZone: string;
    quietHoursEnabled: boolean;
    quietStartLocal: string;
    quietEndLocal: string;
    channelMatrix: Record<string, string[]>;
  },
  token: string | null,
) => api("/api/notifications/preferences", PreferencesBundleSchema, { method: "PUT", body, token });

export const getNotificationPolicy = (token: string | null) =>
  api("/api/notifications/policy", TenantPolicySchema, { token });

export const updateNotificationPolicy = (
  body: {
    allowedChannels: string[];
    mandatoryEventTypes: string[];
    urgentEventTypes: string[];
  },
  token: string | null,
) => api("/api/notifications/policy", TenantPolicySchema, { method: "PUT", body, token });

export const releaseDeferredNotifications = (token: string | null, asOf?: string | null) =>
  api("/api/notifications/deferred/release", ReleaseSummarySchema, {
    method: "POST",
    body: asOf ? { asOf } : {},
    token,
  });

export const getDeliveryDlq = (token: string | null) =>
  api("/api/notifications/dlq", DlqOverviewSchema, { token });

export const replayDeliveryDlq = (
  body: { channel?: "email" | "push"; ids?: string[] },
  token: string | null,
) => api("/api/notifications/dlq/replay", ReplayDlqResultSchema, { method: "POST", body, token });

export const revokePushDevice = (deviceToken: string, token: string | null) =>
  api(`/api/notifications/devices/${encodeURIComponent(deviceToken)}`, OkSchema, { method: "DELETE", token });
