import { z } from "zod";
import { api } from "./http";
import { fileToBase64, linkDocument, uploadDocument } from "./documents";

/** F10 — a person/HR record (mirrors api.People.PersonView). */
export const PersonSchema = z.object({
  id: z.string(),
  userId: z.string().nullable(),
  name: z.string(),
  role: z.string().nullable(),
  jurisdiction: z.string().nullable(),
  propertyId: z.string().nullable(),
  permitExpiry: z.string().nullable(), // ISO date
  reviewDue: z.string().nullable(),
  // F47 — the underlying login user's identity colour (palette key or hex). null if no user_id or no colour set.
  colour: z.string().nullable().default(null),
  photoUrl: z.string().nullable().optional(),
  status: z.string().optional().default("active"),
});
export type Person = z.infer<typeof PersonSchema>;

export function listPeople(token: string | null): Promise<Person[]> {
  return api("/api/people", z.array(PersonSchema), { token });
}

/** F47 — update *your own* identity colour (palette key or hex). The server validates the format. */
export function setMyColour(token: string | null, colour: string): Promise<unknown> {
  return api("/api/me/colour", z.unknown(), { method: "PATCH", token, body: { colour } });
}

// F10 detail (W7.1) — the richer HR record behind a person row.
export const EmergencyContactSchema = z.object({
  name: z.string(),
  relation: z.string().nullable(),
  phone: z.string().nullable(),
});
export type EmergencyContact = z.infer<typeof EmergencyContactSchema>;

export const PersonDetailSchema = PersonSchema.extend({
  contractType: z.string().nullable(),
  startDate: z.string().nullable(),
  endDate: z.string().nullable(),
  workPermitNo: z.string().nullable(),
  emergencyContacts: z.array(EmergencyContactSchema),
  payrollRef: z.string().nullable(),
  notes: z.string().nullable(),
});
export type PersonDetail = z.infer<typeof PersonDetailSchema>;

export function getPerson(id: string, token: string | null): Promise<PersonDetail> {
  return api(`/api/people/${id}`, PersonDetailSchema, { token });
}

/** F10 / Issue #35 — remove a person's profile avatar photo (`DELETE /api/people/:id/photo`). */
export function removePersonPhoto(id: string, token: string | null): Promise<PersonDetail> {
  return api(`/api/people/${id}/photo`, PersonDetailSchema, { method: "DELETE", token });
}

/** F10 — set or clear a person's profile avatar photo (Manager+ or self). */
export function setPersonPhoto(id: string, token: string | null, documentId: string | null): Promise<PersonDetail> {
  if (documentId === null) return removePersonPhoto(id, token);
  return api(`/api/people/${id}/photo`, PersonDetailSchema, { method: "POST", token, body: { documentId } });
}

export type CreatePersonReq = {
  name: string;
  role: string | null;
  jurisdiction: string | null;
  propertyId: string | null;
  permitExpiry: string | null;
  reviewDue: string | null;
};

/** Add a household team member (Manager+). */
export function createPerson(req: CreatePersonReq, token: string | null): Promise<Person> {
  return api("/api/people", PersonSchema, { method: "POST", body: { ...req, userId: null }, token });
}

// ---- Issue #20: Leave requests, approval & calendar propagation ----

export const LeaveRequestSchema = z.object({
  id: z.string(),
  employmentRecordId: z.string(),
  startDate: z.string(),
  endDate: z.string(),
  leaveType: z.string(),
  daysCount: z.number(),
  notes: z.string().nullable(),
  status: z.string(),
  requestedBy: z.string().nullable(),
  requestedByName: z.string().nullable(),
  reviewedBy: z.string().nullable(),
  reviewedByName: z.string().nullable(),
  reviewedAt: z.string().nullable(),
  reviewNote: z.string().nullable(),
  calendarEventId: z.string().nullable(),
  createdAt: z.string(),
});
export type LeaveRequest = z.infer<typeof LeaveRequestSchema>;

export type SubmitLeaveReq = {
  startDate: string;
  endDate: string;
  leaveType: "annual" | "sick" | "compassionate" | "unpaid" | "other";
  daysCount?: number | null;
  notes?: string | null;
};

export type ReviewLeaveReq = {
  action: "approve" | "reject" | "cancel";
  note?: string | null;
};

export function listPersonLeave(personId: string, token: string | null): Promise<LeaveRequest[]> {
  return api(`/api/people/${personId}/leave`, z.array(LeaveRequestSchema), { token });
}

export function submitPersonLeave(
  personId: string,
  req: SubmitLeaveReq,
  token: string | null,
): Promise<LeaveRequest> {
  return api(`/api/people/${personId}/leave`, LeaveRequestSchema, { method: "POST", body: req, token });
}

export function reviewPersonLeave(
  personId: string,
  leaveId: string,
  req: ReviewLeaveReq,
  token: string | null,
): Promise<LeaveRequest> {
  return api(`/api/people/${personId}/leave/${leaveId}/review`, LeaveRequestSchema, {
    method: "POST",
    body: req,
    token,
  });
}

// ---- Issue #20: Offboarding workflows & checklists ----

export const OffboardingItemSchema = z.object({
  id: z.string(),
  workflowId: z.string(),
  kind: z.string(),
  title: z.string(),
  targetAssetId: z.string().nullable(),
  targetAssetTitle: z.string().nullable(),
  targetTaskId: z.string().nullable(),
  targetTaskTitle: z.string().nullable(),
  sortOrder: z.number(),
  completed: z.boolean(),
  completedBy: z.string().nullable(),
  completedByName: z.string().nullable(),
  completedAt: z.string().nullable(),
});
export type OffboardingItem = z.infer<typeof OffboardingItemSchema>;

export const OffboardingWorkflowSchema = z.object({
  id: z.string(),
  employmentRecordId: z.string(),
  effectiveDate: z.string(),
  status: z.string(),
  deactivateAccount: z.boolean(),
  notes: z.string().nullable(),
  initiatedBy: z.string().nullable(),
  initiatedByName: z.string().nullable(),
  completedBy: z.string().nullable(),
  completedByName: z.string().nullable(),
  completedAt: z.string().nullable(),
  createdAt: z.string(),
  items: z.array(OffboardingItemSchema),
});
export type OffboardingWorkflow = z.infer<typeof OffboardingWorkflowSchema>;

export type InitiateOffboardingReq = {
  effectiveDate: string;
  deactivateAccount?: boolean;
  notes?: string | null;
  customItems?: string[];
};

export function listPersonOffboarding(personId: string, token: string | null): Promise<OffboardingWorkflow[]> {
  return api(`/api/people/${personId}/offboarding`, z.array(OffboardingWorkflowSchema), { token });
}

export function initiatePersonOffboarding(
  personId: string,
  req: InitiateOffboardingReq,
  token: string | null,
): Promise<OffboardingWorkflow> {
  return api(`/api/people/${personId}/offboarding`, OffboardingWorkflowSchema, {
    method: "POST",
    body: req,
    token,
  });
}

export function addPersonOffboardingItem(
  personId: string,
  wfId: string,
  req: { kind?: string; title: string },
  token: string | null,
): Promise<OffboardingWorkflow> {
  return api(`/api/people/${personId}/offboarding/${wfId}/items`, OffboardingWorkflowSchema, {
    method: "POST",
    body: req,
    token,
  });
}

export function togglePersonOffboardingItem(
  personId: string,
  wfId: string,
  itemId: string,
  completed: boolean,
  token: string | null,
): Promise<OffboardingWorkflow> {
  return api(`/api/people/${personId}/offboarding/${wfId}/items/${itemId}`, OffboardingWorkflowSchema, {
    method: "PATCH",
    body: { completed },
    token,
  });
}

export function completePersonOffboarding(
  personId: string,
  wfId: string,
  token: string | null,
): Promise<OffboardingWorkflow> {
  return api(`/api/people/${personId}/offboarding/${wfId}/complete`, OffboardingWorkflowSchema, {
    method: "POST",
    token,
  });
}

// ---- Issue #20: HR Documents (`hr_private` isolated) ----

export const PersonDocumentSchema = z.object({
  id: z.string(),
  name: z.string(),
  category: z.string(),
  contentType: z.string().nullable(),
  sizeBytes: z.number().nullable(),
  visibility: z.string(),
  role: z.string().nullable(),
  url: z.string().nullable(),
  expiresInSeconds: z.number(),
  createdAt: z.string(),
});
export type PersonDocument = z.infer<typeof PersonDocumentSchema>;

export function listPersonDocuments(personId: string, token: string | null): Promise<PersonDocument[]> {
  return api(`/api/people/${personId}/documents`, z.array(PersonDocumentSchema), { token });
}

export async function uploadPersonDocument(
  personId: string,
  file: File,
  opts: {
    category?: string;
    visibility?: "household" | "hr_private";
    propertyId?: string | null;
    role?: string | null;
  },
  token: string | null,
): Promise<string> {
  const contentBase64 = await fileToBase64(file);
  const { document } = await uploadDocument(
    {
      name: file.name,
      category: opts.category ?? "hr",
      contentType: file.type || "application/octet-stream",
      contentBase64,
      visibility: opts.visibility ?? "household",
      propertyId: opts.propertyId ?? null,
    },
    token,
  );
  await linkDocument(document.id, "person", personId, token, opts.role ?? null);
  return document.id;
}

/** Whole days from today until an ISO date (negative if past), or null. */
export function daysUntil(iso: string | null): number | null {
  if (!iso) return null;
  const then = Date.parse(iso);
  if (Number.isNaN(then)) return null;
  return Math.ceil((then - Date.now()) / 86_400_000);
}
