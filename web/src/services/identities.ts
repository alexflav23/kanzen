import { z } from "zod";
import { api } from "./http";

/** F01 / #11 — Self-service multi-login identity management for the authenticated user (`/api/me/identities`). */

export const IdentityViewSchema = z.object({
  id: z.string(),
  provider: z.string(),
  providerLabel: z.string(),
  emailAtLink: z.string().nullable(),
  displayLabel: z.string().nullable(),
  emailVerified: z.boolean(),
  createdAt: z.string(),
  lastUsedAt: z.string().nullable(),
  isCurrent: z.boolean(),
});
export type IdentityView = z.infer<typeof IdentityViewSchema>;

export const AvailableProviderSchema = z.object({
  id: z.string(),
  cognitoName: z.string(),
  label: z.string(),
  kind: z.string(),
});
export type AvailableProvider = z.infer<typeof AvailableProviderSchema>;

export const IdentitiesRespSchema = z.object({
  identities: z.array(IdentityViewSchema),
  availableProviders: z.array(AvailableProviderSchema),
  canUnlink: z.boolean(),
});
export type IdentitiesResp = z.infer<typeof IdentitiesRespSchema>;

const OkSchema = z.object({ ok: z.boolean() });

export const getMyIdentities = (token: string | null) =>
  api("/api/me/identities", IdentitiesRespSchema, { token });

export const linkMyIdentity = (
  token: string | null,
  req: { idToken: string; displayLabel?: string | null },
) =>
  api("/api/me/identities/link", IdentityViewSchema, {
    method: "POST",
    token,
    body: {
      idToken: req.idToken,
      ...(req.displayLabel ? { displayLabel: req.displayLabel } : {}),
    },
  });

export const unlinkMyIdentity = (token: string | null, id: string) =>
  api(`/api/me/identities/${id}`, OkSchema, { method: "DELETE", token });
