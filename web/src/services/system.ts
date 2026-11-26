import { z } from "zod";
import { api } from "./http";

export const IntegrationItemSchema = z.object({
  key: z.string(),
  name: z.string(),
  status: z.string(),
  state: z.enum(["connected", "local", "not_configured"]),
});
export type IntegrationItem = z.infer<typeof IntegrationItemSchema>;

export const RuntimeInfoSchema = z.object({
  tenantName: z.string(),
  tenantSlug: z.string(),
  environment: z.string(),
  postgresVersion: z.string(),
  schemaVersion: z.string(),
  s3Bucket: z.string(),
  s3Region: z.string(),
  authMode: z.string(),
});
export type RuntimeInfo = z.infer<typeof RuntimeInfoSchema>;

export const SecurityInfoSchema = z.object({
  authMode: z.string(),
  mfaPolicy: z.string(),
  activeUsers: z.number(),
  linkedIdentities: z.number(),
  auditEntries: z.number(),
  immutableDocuments: z.number(),
});
export type SecurityInfo = z.infer<typeof SecurityInfoSchema>;

export const SystemStatusSchema = z.object({
  integrations: z.array(IntegrationItemSchema),
  runtime: RuntimeInfoSchema,
  security: SecurityInfoSchema,
});
export type SystemStatus = z.infer<typeof SystemStatusSchema>;

export const TenantPreferencesSchema = z.object({
  approvalThresholdGbpMinor: z.number(),
  approvalThresholdSgdMinor: z.number(),
  displayCurrency: z.string(),
  varianceFlagPct: z.number(),
  billReminderDays: z.number(),
  onepasswordVaults: z.array(z.string()),
});
export type TenantPreferences = z.infer<typeof TenantPreferencesSchema>;

export const getSystemStatus = (token: string | null) =>
  api("/api/system/status", SystemStatusSchema, { token });

export const getTenantPreferences = (token: string | null) =>
  api("/api/tenant/preferences", TenantPreferencesSchema, { token });

export const updateTenantPreferences = (token: string | null, patch: TenantPreferences) =>
  api("/api/tenant/preferences", TenantPreferencesSchema, {
    method: "PATCH",
    token,
    body: patch,
  });
