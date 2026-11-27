import { z } from "zod";
import { api } from "./http";

/** F32 / Issue #17 — Citation-aware, permission-filtered NL answer + guarded NL action proposals. */
export const NlItemSchema = z.object({
  title: z.string(),
  subtitle: z.string().nullable(),
});

export const NlCitationSchema = z.object({
  entityType: z.string(),
  entityId: z.string(),
  title: z.string(),
  passage: z.string(),
  documentId: z.string().nullable().optional(),
  route: z.string(),
});
export type NlCitation = z.infer<typeof NlCitationSchema>;

export const NlActionProposalSchema = z.object({
  proposalId: z.string(),
  actionType: z.string(),
  summary: z.string(),
  fields: z.record(z.string(), z.string()).default({}),
  status: z.string().default("pending"),
  requiresConfirmation: z.boolean().default(true),
});
export type NlActionProposal = z.infer<typeof NlActionProposalSchema>;

export const NlAnswerSchema = z.object({
  prompt: z.string(),
  intent: z.string(),
  answer: z.string(),
  count: z.number().nullable(),
  items: z.array(NlItemSchema).default([]),
  citations: z.array(NlCitationSchema).default([]),
  confidence: z.number().default(1),
  abstained: z.boolean().default(false),
  proposedAction: NlActionProposalSchema.nullable().optional(),
});
export type NlAnswer = z.infer<typeof NlAnswerSchema>;

export const ConfirmProposalResultSchema = z.object({
  proposalId: z.string(),
  status: z.string(),
  entityType: z.string(),
  entityId: z.string(),
  summary: z.string(),
});
export type ConfirmProposalResult = z.infer<typeof ConfirmProposalResultSchema>;

const OkSchema = z.object({ ok: z.boolean() });

export const nlQuery = (prompt: string, token: string | null) =>
  api("/api/nl/query", NlAnswerSchema, { method: "POST", body: { prompt }, token });

export const confirmNlProposal = (proposalId: string, token: string | null) =>
  api(`/api/nl/proposals/${encodeURIComponent(proposalId)}/confirm`, ConfirmProposalResultSchema, {
    method: "POST",
    token,
  });

export const dismissNlProposal = (proposalId: string, token: string | null) =>
  api(`/api/nl/proposals/${encodeURIComponent(proposalId)}/dismiss`, OkSchema, {
    method: "POST",
    token,
  });
