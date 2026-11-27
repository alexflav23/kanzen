import { z } from "zod";
import { api } from "./http";

/** F22 / #29 — Category templates with enum/select stable options, display labels, and atomic key/option migrations. */

export const TemplateEnumOptionSchema = z.object({
  id: z.string(),
  value: z.string(),
  label: z.string(),
  sortOrder: z.number().default(0),
  deprecated: z.boolean().default(false),
});
export type TemplateEnumOption = z.infer<typeof TemplateEnumOptionSchema>;

export const TemplateFieldSchema = z.object({
  key: z.string(),
  fieldType: z.string(),
  required: z.boolean(),
  displayLabel: z.string().nullable().optional().default(null),
  options: z.array(TemplateEnumOptionSchema).optional().default([]),
});
export type TemplateField = z.infer<typeof TemplateFieldSchema>;

export const TemplateSummarySchema = z.object({
  id: z.string(),
  verticalKey: z.string(),
  name: z.string().nullable(),
  version: z.number(),
  isTenantOverride: z.boolean(),
  fields: z.array(TemplateFieldSchema),
});
export type TemplateSummary = z.infer<typeof TemplateSummarySchema>;

export const MigrateTemplateKeyResultSchema = z.object({
  templateId: z.string(),
  verticalKey: z.string(),
  fromKey: z.string(),
  toKey: z.string(),
  recordsMigrated: z.number(),
  fields: z.array(TemplateFieldSchema),
});

export const MigrateTemplateOptionResultSchema = z.object({
  templateId: z.string(),
  verticalKey: z.string(),
  fieldKey: z.string(),
  fromValue: z.string(),
  toValue: z.string(),
  recordsMigrated: z.number(),
  fields: z.array(TemplateFieldSchema),
});

export const TEMPLATE_FIELD_TYPES = [
  "string",
  "text",
  "number",
  "money",
  "date",
  "bool",
  "enum",
  "select",
  "url",
] as const;

export const listTemplates = (token: string | null) =>
  api("/api/templates", z.array(TemplateSummarySchema), { token });

export const getTemplateSchema = (token: string | null, vertical: string) =>
  api(`/api/templates/${encodeURIComponent(vertical)}`, z.array(TemplateFieldSchema), { token });

export const saveTemplate = (
  token: string | null,
  body: { verticalKey: string; name: string | null; fields: TemplateField[] },
) => api("/api/templates", z.array(TemplateFieldSchema), { method: "POST", token, body });

export const migrateTemplateKey = (
  token: string | null,
  vertical: string,
  body: { fromKey: string; toKey: string; newDisplayLabel?: string | null },
) =>
  api(`/api/templates/${encodeURIComponent(vertical)}/migrate-key`, MigrateTemplateKeyResultSchema, {
    method: "POST",
    token,
    body,
  });

export const migrateTemplateOption = (
  token: string | null,
  vertical: string,
  body: { fieldKey: string; fromValue: string; toValue: string; deprecateOld?: boolean },
) =>
  api(`/api/templates/${encodeURIComponent(vertical)}/migrate-option`, MigrateTemplateOptionResultSchema, {
    method: "POST",
    token,
    body,
  });
