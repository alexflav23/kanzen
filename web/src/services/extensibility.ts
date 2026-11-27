import { z } from "zod";
import { api } from "./http";

/** F33 / #29 — Principal-define extensibility: tags with usage counts + guarded delete/merge,
 *  user-defined taxonomies (rename/reorder/reparent/safe-delete), and typed custom-field definitions
 *  with enum/select stable option IDs, display labels, and key/option migrations. */

export const ENTITY_TYPES = ["asset", "vendor", "product", "person", "property", "document", "list_item"] as const;
export const FIELD_TYPES = ["text", "number", "money", "date", "bool", "enum", "select", "url"] as const;
const Ok = z.object({ ok: z.boolean() });

// ── tags with usage counts & deletion guard ──────────────────────────────────
export const ExtTagSchema = z.object({
  id: z.string(),
  name: z.string(),
  usageCount: z.number().optional().default(0),
});
export type ExtTag = z.infer<typeof ExtTagSchema>;

export const MergeTagResultSchema = z.object({
  deletedTagId: z.string(),
  targetTagId: z.string(),
  migratedCount: z.number(),
});

export const listExtTags = (token: string | null) =>
  api("/api/extensibility/tags", z.array(ExtTagSchema), { token });

export const deleteExtTag = (
  token: string | null,
  tagId: string,
  opts?: { force?: boolean; mergeIntoTagId?: string },
) => {
  const qs = new URLSearchParams();
  if (opts?.force) qs.set("force", "true");
  if (opts?.mergeIntoTagId) qs.set("mergeIntoTagId", opts.mergeIntoTagId);
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return api(`/api/extensibility/tags/${tagId}${suffix}`, Ok, { method: "DELETE", token });
};

export const mergeExtTag = (token: string | null, tagId: string, mergeIntoTagId: string) =>
  api(`/api/extensibility/tags/${tagId}/merge`, MergeTagResultSchema, {
    method: "POST",
    token,
    body: { mergeIntoTagId },
  });

// ── taxonomies (trees) ───────────────────────────────────────────────────────
export const TaxonomySchema = z.object({
  id: z.string(),
  name: z.string(),
  appliesTo: z.string(),
  isSystem: z.boolean(),
});
export type Taxonomy = z.infer<typeof TaxonomySchema>;

export const NodeSchema = z.object({
  id: z.string(),
  parentId: z.string().nullable(),
  name: z.string(),
  sortOrder: z.number().optional().default(0),
  usageCount: z.number().optional().default(0),
});
export type TaxonomyNode = z.infer<typeof NodeSchema>;

export const DeleteNodeResultSchema = z.object({
  deletedNodeId: z.string(),
  reassignedChildren: z.number(),
  migratedLinks: z.number(),
});

export const listTaxonomies = (token: string | null) =>
  api("/api/taxonomies", z.array(TaxonomySchema), { token });

export const createTaxonomy = (token: string | null, name: string, appliesTo: string) =>
  api("/api/taxonomies", TaxonomySchema, { method: "POST", token, body: { name, appliesTo } });

export const listNodes = (token: string | null, taxonomyId: string) =>
  api(`/api/taxonomies/${taxonomyId}/nodes`, z.array(NodeSchema), { token });

export const addNode = (
  token: string | null,
  taxonomyId: string,
  parentId: string | null,
  name: string,
  sortOrder?: number,
) =>
  api(`/api/taxonomies/${taxonomyId}/nodes`, NodeSchema, {
    method: "POST",
    token,
    body: { parentId, name, ...(sortOrder !== undefined ? { sortOrder } : {}) },
  });

export const updateNode = (
  token: string | null,
  taxonomyId: string,
  nodeId: string,
  body: { name?: string; sortOrder?: number; parentId?: string | null; clearParent?: boolean },
) =>
  api(`/api/extensibility/taxonomies/${taxonomyId}/nodes/${nodeId}`, NodeSchema, {
    method: "PATCH",
    token,
    body,
  });

export const deleteNode = (
  token: string | null,
  taxonomyId: string,
  nodeId: string,
  opts?: { reassignToNodeId?: string; force?: boolean },
) => {
  const qs = new URLSearchParams();
  if (opts?.reassignToNodeId) qs.set("reassignToNodeId", opts.reassignToNodeId);
  if (opts?.force) qs.set("force", "true");
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  return api(`/api/extensibility/taxonomies/${taxonomyId}/nodes/${nodeId}${suffix}`, DeleteNodeResultSchema, {
    method: "DELETE",
    token,
  });
};

// ── custom-field definitions ─────────────────────────────────────────────────
export const EnumOptionSchema = z.object({
  id: z.string(),
  value: z.string(),
  label: z.string(),
  sortOrder: z.number().default(0),
  deprecated: z.boolean().default(false),
});
export type EnumOption = z.infer<typeof EnumOptionSchema>;

export const CustomFieldSchema = z.object({
  id: z.string(),
  entityType: z.string(),
  key: z.string(),
  label: z.string(),
  type: z.string(),
  enumValues: z.array(z.string()).nullable(),
  sensitive: z.boolean(),
  displayLabel: z.string().nullable().optional().default(null),
  options: z.array(EnumOptionSchema).optional().default([]),
  required: z.boolean().optional().default(false),
  sortOrder: z.number().optional().default(0),
});
export type CustomField = z.infer<typeof CustomFieldSchema>;

export const FieldMigrationResultSchema = z.object({
  field: CustomFieldSchema,
  fromValue: z.string(),
  toValue: z.string(),
  recordsMigrated: z.number(),
});

export const RenameFieldKeyResultSchema = z.object({
  field: CustomFieldSchema,
  oldKey: z.string(),
  newKey: z.string(),
  recordsMigrated: z.number(),
});

export const listCustomFields = (token: string | null, entityType: string) =>
  api(`/api/custom-fields?${new URLSearchParams({ entityType }).toString()}`, z.array(CustomFieldSchema), { token });

export const createCustomField = (
  token: string | null,
  body: {
    entityType: string;
    key: string;
    label: string;
    type: string;
    enumValues: string[] | null;
    sensitive: boolean;
    displayLabel?: string | null;
    options?: EnumOption[];
    required?: boolean;
  },
) => api("/api/custom-fields", CustomFieldSchema, { method: "POST", token, body });

export const updateCustomField = (
  token: string | null,
  id: string,
  body: {
    label?: string;
    displayLabel?: string | null;
    sensitive?: boolean;
    required?: boolean;
    sortOrder?: number;
    options?: EnumOption[];
  },
) => api(`/api/custom-fields/${id}`, CustomFieldSchema, { method: "PATCH", token, body });

export const migrateCustomFieldOption = (
  token: string | null,
  id: string,
  body: { fromValue: string; toValue: string; deprecateOld?: boolean },
) =>
  api(`/api/extensibility/fields/${id}/migrate-option`, FieldMigrationResultSchema, {
    method: "POST",
    token,
    body,
  });

export const renameCustomFieldKey = (
  token: string | null,
  id: string,
  body: { newKey: string; newDisplayLabel?: string | null },
) =>
  api(`/api/extensibility/fields/${id}/rename-key`, RenameFieldKeyResultSchema, {
    method: "POST",
    token,
    body,
  });

export const deleteCustomField = (token: string | null, id: string) =>
  api(`/api/custom-fields/${id}`, Ok, { method: "DELETE", token });
