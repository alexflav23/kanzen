import { z } from "zod";
import { api, API_URL } from "./http";

export type RecurrenceScope = "this" | "future" | "series";

/** F07 / Issue #34 — a merged calendar event (native/Google recurring or single) or a read-only overlay (task / maintenance). */
export const CalEventSchema = z.object({
  id: z.string(),
  title: z.string(),
  startOn: z.string().nullable(),
  startTime: z.string().nullable(),
  endTime: z.string().nullable(),
  category: z.string(),
  source: z.string(),
  readOnly: z.boolean(),
  timezone: z.string().optional(),
  timeZone: z.string().optional(),
  allDay: z.boolean().optional(),
  rrule: z.string().nullable().optional(),
  exdates: z.array(z.string()).optional(),
  recurrenceMasterId: z.string().nullable().optional(),
  occurrenceAt: z.string().nullable().optional(),
  isOverride: z.boolean().optional(),
});
export type CalEvent = z.infer<typeof CalEventSchema>;

export const RecurrenceSpecSchema = z.object({
  supportedFreq: z.array(z.string()),
  supportedParts: z.array(z.string()),
  unsupportedParts: z.array(z.string()),
  leapDayBehavior: z.string(),
  dstBehavior: z.string(),
  allDayBehavior: z.string(),
});
export type RecurrenceSpec = z.infer<typeof RecurrenceSpecSchema>;

export function getRecurrenceSpec(token: string | null): Promise<RecurrenceSpec> {
  return api("/api/calendar/recurrence-spec", RecurrenceSpecSchema, { token });
}

export function listEvents(token: string | null, from: string, to: string, category?: string | null): Promise<CalEvent[]> {
  const qs = new URLSearchParams({ from, to });
  if (category) qs.set("category", category);
  return api(`/api/calendar/events?${qs.toString()}`, z.array(CalEventSchema), { token });
}

export type CreateEventReq = {
  title: string;
  on: string;
  category: string | null;
  propertyId: string | null;
  startTime?: string | null;
  endTime?: string | null;
  timezone?: string;
  timeZone?: string;
  allDay?: boolean;
  rrule?: string | null;
  exdates?: string[];
};

export function createEvent(token: string | null, req: CreateEventReq): Promise<CalEvent> {
  return api("/api/calendar/events", CalEventSchema, { method: "POST", token, body: req });
}

export type UpdateEventReq = {
  title: string;
  on: string;
  category: string;
  startTime?: string | null;
  endTime?: string | null;
  timezone?: string;
  timeZone?: string;
  allDay?: boolean;
  rrule?: string | null;
  clearRRule?: boolean;
  exdates?: string[];
  scope?: RecurrenceScope;
  occurrenceAt?: string | null;
};

export function updateEvent(
  token: string | null,
  id: string,
  req: UpdateEventReq,
  opts?: { scope?: RecurrenceScope; occurrenceAt?: string | null },
): Promise<unknown> {
  const qs = new URLSearchParams();
  if (opts?.scope) qs.set("scope", opts.scope);
  if (opts?.occurrenceAt) qs.set("occurrenceAt", opts.occurrenceAt);
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return api(`/api/calendar/events/${id}${suffix}`, z.unknown(), { method: "PATCH", token, body: req });
}

export type RescheduleEventReq = {
  on: string;
  startTime?: string | null;
  endTime?: string | null;
  allDay?: boolean;
  timeZone?: string;
  scope?: RecurrenceScope;
  occurrenceAt?: string | null;
};

export function rescheduleEvent(token: string | null, id: string, req: RescheduleEventReq): Promise<unknown> {
  return api(`/api/calendar/events/${id}/reschedule`, z.unknown(), { method: "POST", token, body: req });
}

export function deleteEvent(
  token: string | null,
  id: string,
  opts?: { scope?: RecurrenceScope; occurrenceAt?: string | null },
): Promise<unknown> {
  const qs = new URLSearchParams();
  if (opts?.scope) qs.set("scope", opts.scope);
  if (opts?.occurrenceAt) qs.set("occurrenceAt", opts.occurrenceAt);
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return api(`/api/calendar/events/${id}${suffix}`, z.unknown(), { method: "DELETE", token });
}

export const FeedUrlSchema = z.object({ path: z.string() });
export async function getCalendarFeed(token: string | null): Promise<{ httpUrl: string; webcalUrl: string }> {
  const { path } = await api("/api/calendar/feed-url", FeedUrlSchema, { token });
  const httpUrl = `${API_URL}${path}`;
  return { httpUrl, webcalUrl: httpUrl.replace(/^https?:\/\//, "webcal://") };
}
