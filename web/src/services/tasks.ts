import { z } from "zod";
import { api } from "./http";

/** What a task is about — a linked asset or property, with its resolved display label. */
export const TaskLinkSchema = z.object({ targetType: z.string(), targetId: z.string(), label: z.string() });
export type TaskLink = z.infer<typeof TaskLinkSchema>;

export const TaskSchema = z.object({
  id: z.string(),
  projectId: z.string().nullable(),
  title: z.string(),
  status: z.string(),
  dueOn: z.string().nullable(),
  recurrence: z.string().nullable(),
  priority: z.string(),
  assigneeId: z.string().nullable(),
  links: z.array(TaskLinkSchema),
  rrule: z.string().nullable().optional(),
  exdates: z.array(z.string()).optional(),
  timeZone: z.string().optional(),
  recurrenceMasterId: z.string().nullable().optional(),
  originalOccurrenceOn: z.string().nullable().optional(),
});
export type Task = z.infer<typeof TaskSchema>;
export type CreateTaskReq = {
  projectId: string;
  title: string;
  dueOn: string | null;
  recurrence: string | null;
  priority: string;
  assigneeId: string | null;
  propertyId?: string | null;
  assetIds?: string[];
  rrule?: string | null;
  exdates?: string[];
  timeZone?: string;
};

export const ProjectSchema = z.object({ id: z.string(), name: z.string(), propertyId: z.string().nullable() });
export type Project = z.infer<typeof ProjectSchema>;

const CompleteSchema = z.object({ completed: z.string(), nextTaskId: z.string().nullable() });

export const listTasks = (token: string | null) => api("/api/tasks", z.array(TaskSchema), { token });
export const listProjects = (token: string | null) => api("/api/task-projects", z.array(ProjectSchema), { token });
export const createTask = (req: CreateTaskReq, token: string | null) =>
  api("/api/tasks", TaskSchema, { method: "POST", body: req, token });
export const completeTask = (id: string, token: string | null) =>
  api(`/api/tasks/${id}/complete`, CompleteSchema, { method: "POST", token });

export type UpdateTaskReq = {
  projectId: string;
  title: string;
  dueOn: string | null;
  recurrence: string | null;
  priority: string;
  assigneeId: string | null;
  rrule?: string | null;
  exdates?: string[];
  timeZone?: string;
  scope?: "this" | "future" | "series";
  occurrenceOn?: string | null;
};
export const updateTask = (
  id: string,
  req: UpdateTaskReq,
  token: string | null,
  opts?: { scope?: "this" | "future" | "series"; occurrenceOn?: string | null },
) => {
  const qs = new URLSearchParams();
  if (opts?.scope) qs.set("scope", opts.scope);
  if (opts?.occurrenceOn) qs.set("occurrenceOn", opts.occurrenceOn);
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return api(`/api/tasks/${id}${suffix}`, TaskSchema, { method: "PATCH", body: req, token });
};
export const deleteTask = (
  id: string,
  token: string | null,
  opts?: { scope?: "this" | "future" | "series"; occurrenceOn?: string | null },
) => {
  const qs = new URLSearchParams();
  if (opts?.scope) qs.set("scope", opts.scope);
  if (opts?.occurrenceOn) qs.set("occurrenceOn", opts.occurrenceOn);
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return api(`/api/tasks/${id}${suffix}`, z.unknown(), { method: "DELETE", token });
};
export const addTaskLink = (id: string, targetType: string, targetId: string, token: string | null) =>
  api(`/api/tasks/${id}/links`, z.unknown(), { method: "POST", body: { targetType, targetId }, token });
export const removeTaskLink = (id: string, targetType: string, targetId: string, token: string | null) =>
  api(`/api/tasks/${id}/links/${targetType}/${targetId}`, z.unknown(), { method: "DELETE", token });
