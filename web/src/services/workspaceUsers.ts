import { z } from "zod";
import { api } from "./http";

/** F01 / F46 / #11 — Workspace user invitations, onboarding member setup, and public invite acceptance. */

export const WorkspaceUserSchema = z.object({
  id: z.string(),
  displayName: z.string(),
  email: z.string(),
  role: z.string(),
  status: z.string(),
  colour: z.string(),
  propertyIds: z.array(z.string()),
  providers: z.array(z.string()),
  pendingInviteExpiresAt: z.string().nullable(),
  createdAt: z.string(),
});
export type WorkspaceUser = z.infer<typeof WorkspaceUserSchema>;

export const InviteUserRespSchema = z.object({
  user: WorkspaceUserSchema,
  invitePath: z.string(),
  expiresAt: z.string(),
});
export type InviteUserResp = z.infer<typeof InviteUserRespSchema>;

export type InviteUserReq = {
  displayName: string;
  email: string;
  role: string;
  propertyIds?: string[];
  createPersonRecord?: boolean;
  jobTitle?: string | null;
};

export const InvitePreviewSchema = z.object({
  tenantName: z.string(),
  tenantSlug: z.string(),
  displayName: z.string(),
  email: z.string(),
  role: z.string(),
  status: z.string(),
  expiresAt: z.string(),
});
export type InvitePreview = z.infer<typeof InvitePreviewSchema>;

export const AcceptInviteRespSchema = z.object({
  accepted: z.boolean(),
  userId: z.string(),
  email: z.string(),
  role: z.string(),
  tenantName: z.string(),
  linkedProvider: z.string(),
  sessionToken: z.string().nullable().optional(),
});
export type AcceptInviteResp = z.infer<typeof AcceptInviteRespSchema>;

const OkSchema = z.object({ ok: z.boolean() });

export const listWorkspaceUsers = (token: string | null) =>
  api("/api/workspace/users", z.array(WorkspaceUserSchema), { token });

export const inviteWorkspaceUser = (token: string | null, req: InviteUserReq) =>
  api("/api/workspace/users/invite", InviteUserRespSchema, {
    method: "POST",
    token,
    body: req,
  });

export const resendWorkspaceInvite = (token: string | null, userId: string) =>
  api(`/api/workspace/users/${userId}/resend-invite`, InviteUserRespSchema, {
    method: "POST",
    token,
  });

export const revokeWorkspaceInvite = (token: string | null, userId: string) =>
  api(`/api/workspace/users/${userId}/invite`, OkSchema, {
    method: "DELETE",
    token,
  });

export const previewWorkspaceInvite = (inviteToken: string) =>
  api(`/api/invites/${encodeURIComponent(inviteToken)}`, InvitePreviewSchema);

export const acceptWorkspaceInvite = (req: {
  token: string;
  displayName?: string;
  idToken?: string;
}) =>
  api("/api/invites/accept", AcceptInviteRespSchema, {
    method: "POST",
    body: req,
  });
