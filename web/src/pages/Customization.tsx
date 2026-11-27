import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { Card, CardHeader, CardTitle } from "../components/Card";
import { Pill } from "../components/Pill";
import { Plus, Trash } from "../components/icons";
import { Loading, EmptyState, ErrorState } from "../components/states";
import { useAuth } from "../state/AuthContext";
import { listTags, createTag } from "../services/tags";
import {
  listExtTags,
  deleteExtTag,
  mergeExtTag,
  listTaxonomies,
  createTaxonomy,
  listNodes,
  addNode,
  updateNode,
  deleteNode,
  listCustomFields,
  createCustomField,
  updateCustomField,
  migrateCustomFieldOption,
  renameCustomFieldKey,
  deleteCustomField,
  ENTITY_TYPES,
  FIELD_TYPES,
  type ExtTag,
  type CustomField,
  type EnumOption,
  type TaxonomyNode,
} from "../services/extensibility";
import { TemplatesEditorCard } from "../features/customization/TemplatesEditorCard";

const styles = stylex.create({
  header: { marginBottom: "20px" },
  eyebrow: { fontSize: "11px", letterSpacing: "0.08em", textTransform: "uppercase", color: colors.ink3, marginBottom: "8px", fontWeight: 600 },
  title: { fontSize: "30px", fontWeight: 600, letterSpacing: "-0.02em", color: colors.ink },
  desc: { color: colors.ink3, marginTop: "6px", fontSize: "14px", maxWidth: "680px" },
  card: { marginBottom: "20px" },
  chips: { display: "flex", flexWrap: "wrap", gap: "8px", padding: "4px 4px 0" },
  tagItem: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "4px 10px", borderRadius: radius.pill, border: `1px solid ${colors.line}`, backgroundColor: colors.bgSunken, fontSize: "12.5px", color: colors.ink },
  tagCount: { fontSize: "11px", color: colors.ink3, fontVariantNumeric: "tabular-nums" },
  row: { display: "flex", alignItems: "center", gap: "10px", padding: "9px 4px", borderTop: `1px solid ${colors.line}`, flexWrap: "wrap" },
  indent: (px: number) => ({ paddingLeft: `${px}px` }),
  grow: { flex: 1, minWidth: 0 },
  name: { fontSize: "13.5px", color: colors.ink, fontWeight: 500 },
  meta: { fontSize: "12px", color: colors.ink3 },
  del: { border: 0, background: "transparent", color: colors.ink4, cursor: "pointer", padding: "2px", display: "inline-flex", alignItems: "center" },
  miniBtn: { padding: "4px 8px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "11.5px" },
  dangerBtn: { padding: "5px 10px", borderRadius: radius.sm, border: `1px solid ${colors.danger}`, backgroundColor: colors.dangerSoft, color: colors.danger, cursor: "pointer", fontSize: "12px", fontWeight: 500 },
  addRow: { display: "flex", gap: "8px", alignItems: "flex-end", flexWrap: "wrap", paddingTop: "14px" },
  fieldGroup: { display: "flex", flexDirection: "column", gap: "4px" },
  label: { fontSize: "11px", color: colors.ink3 },
  input: { padding: "7px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13px", minWidth: "145px" },
  select: { padding: "7px 9px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, fontSize: "13px", cursor: "pointer" },
  btn: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "8px 12px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px" },
  disabled: { opacity: 0.5, cursor: "not-allowed" },
  check: { display: "inline-flex", alignItems: "center", gap: "6px", fontSize: "13px", color: colors.ink2 },
  err: { fontSize: "12.5px", color: colors.danger, padding: "8px 4px" },
  notice: { fontSize: "12.5px", color: colors.positive, padding: "8px 4px" },
  empty: { padding: "12px 4px", fontSize: "13px", color: colors.ink3 },
  guardBox: { marginTop: "12px", padding: "12px 14px", borderRadius: radius.md, backgroundColor: colors.warnSoft, border: `1px solid ${colors.line}`, display: "flex", flexDirection: "column", gap: "8px" },
  guardTitle: { fontSize: "13px", fontWeight: 600, color: colors.warn },
  guardRow: { display: "flex", gap: "8px", alignItems: "center", flexWrap: "wrap" },
  subPanel: { marginTop: "10px", padding: "12px 14px", borderRadius: radius.md, backgroundColor: colors.bgSunken, border: `1px solid ${colors.line}`, display: "flex", flexDirection: "column", gap: "8px" },
  optRow: { display: "flex", gap: "8px", alignItems: "center", flexWrap: "wrap", padding: "4px 0" },
  optChips: { display: "flex", flexWrap: "wrap", gap: "5px", marginTop: "4px" },
});

function TagsCard({ canWrite }: { canWrite: boolean }) {
  const { token } = useAuth();
  const qc = useQueryClient();
  const q = useQuery({
    queryKey: ["tags", token],
    queryFn: async (): Promise<ExtTag[]> => {
      if (typeof listExtTags === "function") {
        const ext = await listExtTags(token);
        if (Array.isArray(ext)) return ext;
      }
      const basic = await listTags(token);
      return basic.map((t) => ({
        id: t.id,
        name: t.name,
        usageCount: (t as ExtTag).usageCount ?? 0,
      }));
    },
  });
  const [name, setName] = useState("");
  const [guardedTag, setGuardedTag] = useState<ExtTag | null>(null);
  const [mergeTargetId, setMergeTargetId] = useState<string>("");

  const inv = () => qc.invalidateQueries({ queryKey: ["tags"] });

  const add = useMutation({
    mutationFn: () => createTag(name.trim(), token),
    onSuccess: () => {
      setName("");
      inv();
    },
  });

  const delMut = useMutation({
    mutationFn: (args: { id: string; force?: boolean }) => deleteExtTag(token, args.id, { force: args.force }),
    onSuccess: () => {
      setGuardedTag(null);
      inv();
    },
  });

  const mergeMut = useMutation({
    mutationFn: (args: { id: string; targetId: string }) => mergeExtTag(token, args.id, args.targetId),
    onSuccess: () => {
      setGuardedTag(null);
      setMergeTargetId("");
      inv();
    },
  });

  const handleRequestDelete = (t: ExtTag) => {
    if ((t.usageCount ?? 0) > 0) {
      const candidates = (q.data ?? []).filter((other) => other.id !== t.id);
      setGuardedTag(t);
      setMergeTargetId(candidates[0]?.id ?? "");
    } else {
      delMut.mutate({ id: t.id, force: false });
    }
  };

  const otherTags = (q.data ?? []).filter((o) => o.id !== guardedTag?.id);

  return (
    <Card style={styles.card}>
      <CardHeader>
        <CardTitle>Tags</CardTitle>
      </CardHeader>
      {q.isPending ? (
        <Loading />
      ) : q.isError ? (
        <ErrorState error={q.error} />
      ) : (
        <div {...stylex.props(styles.chips)}>
          {q.data.length === 0 && <span {...stylex.props(styles.empty)}>No tags yet.</span>}
          {q.data.map((t) => (
            <span key={t.id} {...stylex.props(styles.tagItem)} data-testid="tag-pill">
              <span>{t.name}</span>
              <span {...stylex.props(styles.tagCount)} data-testid={`tag-usage-${t.name}`}>
                ({t.usageCount ?? 0})
              </span>
              {canWrite && (
                <button
                  type="button"
                  {...stylex.props(styles.del)}
                  aria-label={`Delete tag ${t.name}`}
                  onClick={() => handleRequestDelete(t)}
                >
                  <Trash size={12} />
                </button>
              )}
            </span>
          ))}
        </div>
      )}

      {guardedTag && canWrite && (
        <div {...stylex.props(styles.guardBox)} role="region" aria-label="Tag deletion guard" data-testid="tag-delete-guard">
          <div {...stylex.props(styles.guardTitle)}>
            Tag "{guardedTag.name}" is used on {guardedTag.usageCount} record(s). Merge into another tag or confirm force removal:
          </div>
          <div {...stylex.props(styles.guardRow)}>
            {otherTags.length > 0 && (
              <>
                <select
                  {...stylex.props(styles.select)}
                  aria-label="Merge into tag"
                  value={mergeTargetId}
                  onChange={(e) => setMergeTargetId(e.target.value)}
                >
                  {otherTags.map((ot) => (
                    <option key={ot.id} value={ot.id}>
                      {ot.name} ({ot.usageCount ?? 0})
                    </option>
                  ))}
                </select>
                <button
                  type="button"
                  {...stylex.props(styles.btn, !mergeTargetId && styles.disabled)}
                  disabled={!mergeTargetId || mergeMut.isPending}
                  onClick={() => mergeMut.mutate({ id: guardedTag.id, targetId: mergeTargetId })}
                >
                  Merge &amp; delete
                </button>
              </>
            )}
            <button
              type="button"
              {...stylex.props(styles.dangerBtn)}
              disabled={delMut.isPending}
              onClick={() => delMut.mutate({ id: guardedTag.id, force: true })}
            >
              Force delete ({guardedTag.usageCount} links)
            </button>
            <button type="button" {...stylex.props(styles.miniBtn)} onClick={() => setGuardedTag(null)}>
              Cancel
            </button>
          </div>
        </div>
      )}

      {canWrite && (
        <div {...stylex.props(styles.addRow)}>
          <div {...stylex.props(styles.fieldGroup)}>
            <label {...stylex.props(styles.label)} htmlFor="new-tag">
              New tag
            </label>
            <input
              id="new-tag"
              {...stylex.props(styles.input)}
              value={name}
              onChange={(e) => setName(e.target.value)}
              placeholder="e.g. Heirloom"
            />
          </div>
          <button
            type="button"
            {...stylex.props(styles.btn, (!name.trim() || add.isPending) && styles.disabled)}
            disabled={!name.trim() || add.isPending}
            onClick={() => add.mutate()}
          >
            <Plus size={13} /> Add tag
          </button>
        </div>
      )}
    </Card>
  );
}

function CustomFieldsCard({ canWrite }: { canWrite: boolean }) {
  const { token } = useAuth();
  const qc = useQueryClient();
  const [entityType, setEntityType] = useState<string>("asset");
  const q = useQuery({
    queryKey: ["custom-fields", entityType, token],
    queryFn: () => listCustomFields(token, entityType),
  });

  const [draft, setDraft] = useState({
    key: "",
    label: "",
    displayLabel: "",
    type: "text",
    optionsCsv: "",
    sensitive: false,
  });
  const [editingField, setEditingField] = useState<CustomField | null>(null);
  const [newOptDraft, setNewOptDraft] = useState({ value: "", label: "" });
  const [migrateOpt, setMigrateOpt] = useState<{ fieldId: string; fromValue: string; toValue: string } | null>(null);
  const [renameKeyState, setRenameKeyState] = useState<{ fieldId: string; oldKey: string; newKey: string; displayLabel: string } | null>(null);
  const [feedback, setFeedback] = useState<string | null>(null);

  const inv = () => qc.invalidateQueries({ queryKey: ["custom-fields"] });

  const isEnumType = (t: string) => t === "enum" || t === "select";

  const add = useMutation({
    mutationFn: () => {
      const parsedOptions: EnumOption[] = isEnumType(draft.type)
        ? draft.optionsCsv
            .split(",")
            .map((s) => s.trim())
            .filter(Boolean)
            .map((v, idx) => ({
              id: `${draft.key.trim()}-${idx}`,
              value: v,
              label: v,
              sortOrder: idx,
              deprecated: false,
            }))
        : [];
      return createCustomField(token, {
        entityType,
        key: draft.key.trim(),
        label: draft.label.trim(),
        type: draft.type,
        enumValues: parsedOptions.length > 0 ? parsedOptions.map((o) => o.value) : null,
        sensitive: draft.sensitive,
        ...(draft.displayLabel.trim() ? { displayLabel: draft.displayLabel.trim() } : {}),
        ...(parsedOptions.length > 0 ? { options: parsedOptions } : {}),
      });
    },
    onSuccess: () => {
      setDraft({ key: "", label: "", displayLabel: "", type: "text", optionsCsv: "", sensitive: false });
      inv();
    },
  });

  const updateOptsMut = useMutation({
    mutationFn: (args: { id: string; options: EnumOption[] }) =>
      updateCustomField(token, args.id, { options: args.options }),
    onSuccess: (updated) => {
      setEditingField(updated);
      inv();
    },
  });

  const migrateMut = useMutation({
    mutationFn: (args: { id: string; fromValue: string; toValue: string }) =>
      migrateCustomFieldOption(token, args.id, {
        fromValue: args.fromValue,
        toValue: args.toValue,
        deprecateOld: true,
      }),
    onSuccess: (res) => {
      setMigrateOpt(null);
      setFeedback(`Migrated '${res.fromValue}' → '${res.toValue}' across ${res.recordsMigrated} record(s).`);
      inv();
    },
  });

  const renameKeyMut = useMutation({
    mutationFn: (args: { id: string; newKey: string; newDisplayLabel: string }) =>
      renameCustomFieldKey(token, args.id, {
        newKey: args.newKey,
        newDisplayLabel: args.newDisplayLabel || null,
      }),
    onSuccess: (res) => {
      setRenameKeyState(null);
      setFeedback(`Renamed key '${res.oldKey}' → '${res.newKey}' (${res.recordsMigrated} record(s) migrated).`);
      inv();
    },
  });

  const del = useMutation({ mutationFn: (id: string) => deleteCustomField(token, id), onSuccess: inv });

  const reorderOption = (field: CustomField, idx: number, dir: -1 | 1) => {
    const opts = [...(field.options ?? [])];
    const swapIdx = idx + dir;
    if (swapIdx < 0 || swapIdx >= opts.length) return;
    const tmp = opts[idx];
    opts[idx] = opts[swapIdx];
    opts[swapIdx] = tmp;
    const reindexed = opts.map((o, i) => ({ ...o, sortOrder: i }));
    updateOptsMut.mutate({ id: field.id, options: reindexed });
  };

  const toggleDeprecated = (field: CustomField, optId: string) => {
    const next = (field.options ?? []).map((o) =>
      o.id === optId ? { ...o, deprecated: !o.deprecated } : o,
    );
    updateOptsMut.mutate({ id: field.id, options: next });
  };

  const appendOption = (field: CustomField) => {
    const val = newOptDraft.value.trim();
    if (!val) return;
    const lbl = newOptDraft.label.trim() || val;
    const cur = field.options ?? [];
    const next: EnumOption[] = [
      ...cur,
      { id: `${field.key}-${cur.length + 1}`, value: val, label: lbl, sortOrder: cur.length, deprecated: false },
    ];
    setNewOptDraft({ value: "", label: "" });
    updateOptsMut.mutate({ id: field.id, options: next });
  };

  return (
    <Card style={styles.card}>
      <CardHeader>
        <CardTitle>Custom fields</CardTitle>
        <select
          {...stylex.props(styles.select)}
          aria-label="Entity type"
          value={entityType}
          onChange={(e) => {
            setEntityType(e.target.value);
            setEditingField(null);
          }}
        >
          {ENTITY_TYPES.map((t) => (
            <option key={t} value={t}>
              {t.replace(/_/g, " ")}
            </option>
          ))}
        </select>
      </CardHeader>

      {q.isPending ? (
        <Loading />
      ) : q.isError ? (
        <ErrorState error={q.error} />
      ) : q.data.length === 0 ? (
        <div {...stylex.props(styles.empty)}>No custom fields on {entityType.replace(/_/g, " ")}.</div>
      ) : (
        q.data.map((f) => {
          const opts = f.options ?? [];
          return (
            <div key={f.id} {...stylex.props(styles.row)} data-testid="field-row">
              <div {...stylex.props(styles.grow)}>
                <span {...stylex.props(styles.name)}>{f.displayLabel || f.label}</span>{" "}
                <span {...stylex.props(styles.meta)}>
                  · {f.key} · {f.type}
                  {f.sensitive ? " · sensitive" : ""}
                </span>
                {opts.length > 0 && (
                  <div {...stylex.props(styles.optChips)}>
                    {opts.map((o) => (
                      <Pill key={o.id} tone={o.deprecated ? "warn" : "default"}>
                        {o.label}
                        {o.deprecated ? " (deprecated)" : ""}
                      </Pill>
                    ))}
                  </div>
                )}
              </div>
              {canWrite && (
                <>
                  {isEnumType(f.type) && (
                    <button
                      type="button"
                      {...stylex.props(styles.miniBtn)}
                      onClick={() => setEditingField(editingField?.id === f.id ? null : f)}
                    >
                      Options
                    </button>
                  )}
                  <button
                    type="button"
                    {...stylex.props(styles.miniBtn)}
                    onClick={() =>
                      setRenameKeyState({
                        fieldId: f.id,
                        oldKey: f.key,
                        newKey: f.key,
                        displayLabel: f.displayLabel ?? f.label,
                      })
                    }
                  >
                    Rename key
                  </button>
                  <button
                    type="button"
                    {...stylex.props(styles.del)}
                    aria-label={`Delete field ${f.label}`}
                    onClick={() => del.mutate(f.id)}
                  >
                    <Trash size={14} />
                  </button>
                </>
              )}
            </div>
          );
        })
      )}

      {editingField && canWrite && (
        <div {...stylex.props(styles.subPanel)} data-testid="enum-options-editor">
          <div {...stylex.props(styles.name)}>Options for {editingField.displayLabel || editingField.label}</div>
          {(editingField.options ?? []).map((opt, idx) => (
            <div key={opt.id} {...stylex.props(styles.optRow)} data-testid="enum-option-row">
              <span {...stylex.props(styles.grow)}>
                <strong>{opt.label}</strong> <span {...stylex.props(styles.meta)}>({opt.value})</span>
                {opt.deprecated && <span {...stylex.props(styles.meta)}> · deprecated</span>}
              </span>
              <button type="button" {...stylex.props(styles.miniBtn)} onClick={() => reorderOption(editingField, idx, -1)}>
                ↑
              </button>
              <button type="button" {...stylex.props(styles.miniBtn)} onClick={() => reorderOption(editingField, idx, 1)}>
                ↓
              </button>
              <button type="button" {...stylex.props(styles.miniBtn)} onClick={() => toggleDeprecated(editingField, opt.id)}>
                {opt.deprecated ? "Restore" : "Deprecate"}
              </button>
              <button
                type="button"
                {...stylex.props(styles.miniBtn)}
                onClick={() => setMigrateOpt({ fieldId: editingField.id, fromValue: opt.value, toValue: "" })}
              >
                Migrate value
              </button>
            </div>
          ))}
          <div {...stylex.props(styles.addRow)}>
            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.label)} htmlFor="opt-val">
                New option value
              </label>
              <input
                id="opt-val"
                {...stylex.props(styles.input)}
                value={newOptDraft.value}
                onChange={(e) => setNewOptDraft({ ...newOptDraft, value: e.target.value })}
                placeholder="e.g. mint"
              />
            </div>
            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.label)} htmlFor="opt-lbl">
                Option label
              </label>
              <input
                id="opt-lbl"
                {...stylex.props(styles.input)}
                value={newOptDraft.label}
                onChange={(e) => setNewOptDraft({ ...newOptDraft, label: e.target.value })}
                placeholder="e.g. Mint condition"
              />
            </div>
            <button type="button" {...stylex.props(styles.btn)} onClick={() => appendOption(editingField)}>
              Add option
            </button>
          </div>
        </div>
      )}

      {migrateOpt && canWrite && (
        <div {...stylex.props(styles.subPanel)} data-testid="migrate-option-box">
          <div {...stylex.props(styles.addRow)}>
            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.label)} htmlFor="cf-mig-to">
                Migrate '{migrateOpt.fromValue}' to option value
              </label>
              <input
                id="cf-mig-to"
                {...stylex.props(styles.input)}
                value={migrateOpt.toValue}
                onChange={(e) => setMigrateOpt({ ...migrateOpt, toValue: e.target.value })}
              />
            </div>
            <button
              type="button"
              {...stylex.props(styles.btn, (!migrateOpt.toValue.trim() || migrateMut.isPending) && styles.disabled)}
              disabled={!migrateOpt.toValue.trim() || migrateMut.isPending}
              onClick={() =>
                migrateMut.mutate({
                  id: migrateOpt.fieldId,
                  fromValue: migrateOpt.fromValue,
                  toValue: migrateOpt.toValue.trim(),
                })
              }
            >
              Confirm option migration
            </button>
            <button type="button" {...stylex.props(styles.miniBtn)} onClick={() => setMigrateOpt(null)}>
              Cancel
            </button>
          </div>
        </div>
      )}

      {renameKeyState && canWrite && (
        <div {...stylex.props(styles.subPanel)} data-testid="rename-key-box">
          <div {...stylex.props(styles.addRow)}>
            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.label)} htmlFor="cf-new-key">
                New key (migrating '{renameKeyState.oldKey}')
              </label>
              <input
                id="cf-new-key"
                {...stylex.props(styles.input)}
                value={renameKeyState.newKey}
                onChange={(e) => setRenameKeyState({ ...renameKeyState, newKey: e.target.value })}
              />
            </div>
            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.label)} htmlFor="cf-new-disp">
                Display label
              </label>
              <input
                id="cf-new-disp"
                {...stylex.props(styles.input)}
                value={renameKeyState.displayLabel}
                onChange={(e) => setRenameKeyState({ ...renameKeyState, displayLabel: e.target.value })}
              />
            </div>
            <button
              type="button"
              {...stylex.props(styles.btn, (!renameKeyState.newKey.trim() || renameKeyMut.isPending) && styles.disabled)}
              disabled={!renameKeyState.newKey.trim() || renameKeyMut.isPending}
              onClick={() =>
                renameKeyMut.mutate({
                  id: renameKeyState.fieldId,
                  newKey: renameKeyState.newKey.trim(),
                  newDisplayLabel: renameKeyState.displayLabel.trim(),
                })
              }
            >
              Migrate key
            </button>
            <button type="button" {...stylex.props(styles.miniBtn)} onClick={() => setRenameKeyState(null)}>
              Cancel
            </button>
          </div>
        </div>
      )}

      {canWrite && (
        <div {...stylex.props(styles.addRow)}>
          <div {...stylex.props(styles.fieldGroup)}>
            <label {...stylex.props(styles.label)} htmlFor="cf-key">
              Key
            </label>
            <input
              id="cf-key"
              {...stylex.props(styles.input)}
              value={draft.key}
              onChange={(e) => setDraft({ ...draft, key: e.target.value })}
              placeholder="e.g. warranty_ref"
            />
          </div>
          <div {...stylex.props(styles.fieldGroup)}>
            <label {...stylex.props(styles.label)} htmlFor="cf-label">
              Label
            </label>
            <input
              id="cf-label"
              {...stylex.props(styles.input)}
              value={draft.label}
              onChange={(e) => setDraft({ ...draft, label: e.target.value })}
              placeholder="e.g. Warranty reference"
            />
          </div>
          <div {...stylex.props(styles.fieldGroup)}>
            <label {...stylex.props(styles.label)} htmlFor="cf-display-label">
              Display label
            </label>
            <input
              id="cf-display-label"
              {...stylex.props(styles.input)}
              value={draft.displayLabel}
              onChange={(e) => setDraft({ ...draft, displayLabel: e.target.value })}
              placeholder="Optional UI override"
            />
          </div>
          <div {...stylex.props(styles.fieldGroup)}>
            <label {...stylex.props(styles.label)} htmlFor="cf-type">
              Type
            </label>
            <select
              id="cf-type"
              {...stylex.props(styles.select)}
              value={draft.type}
              onChange={(e) => setDraft({ ...draft, type: e.target.value })}
            >
              {FIELD_TYPES.map((t) => (
                <option key={t} value={t}>
                  {t}
                </option>
              ))}
            </select>
          </div>
          {isEnumType(draft.type) && (
            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.label)} htmlFor="cf-options">
                Enum options
              </label>
              <input
                id="cf-options"
                {...stylex.props(styles.input)}
                value={draft.optionsCsv}
                onChange={(e) => setDraft({ ...draft, optionsCsv: e.target.value })}
                placeholder="mint, good, fair"
              />
            </div>
          )}
          <label {...stylex.props(styles.check)}>
            <input
              type="checkbox"
              checked={draft.sensitive}
              onChange={(e) => setDraft({ ...draft, sensitive: e.target.checked })}
            />{" "}
            Sensitive
          </label>
          <button
            type="button"
            {...stylex.props(styles.btn, (!draft.key.trim() || !draft.label.trim() || add.isPending) && styles.disabled)}
            disabled={!draft.key.trim() || !draft.label.trim() || add.isPending}
            onClick={() => add.mutate()}
          >
            <Plus size={13} /> Add field
          </button>
        </div>
      )}
      {feedback && <div {...stylex.props(styles.notice)}>{feedback}</div>}
    </Card>
  );
}

function TaxonomiesCard({ canWrite }: { canWrite: boolean }) {
  const { token } = useAuth();
  const qc = useQueryClient();
  const taxQ = useQuery({ queryKey: ["taxonomies", token], queryFn: () => listTaxonomies(token) });
  const [selected, setSelected] = useState<string | null>(null);
  const sel = selected ?? taxQ.data?.[0]?.id ?? null;
  const nodesQ = useQuery({
    queryKey: ["taxonomy-nodes", sel, token],
    queryFn: () => listNodes(token, sel!),
    enabled: !!sel,
  });

  const [newTax, setNewTax] = useState({ name: "", appliesTo: "asset" });
  const [node, setNode] = useState({ parentId: "", name: "" });
  const [renamingNode, setRenamingNode] = useState<{ id: string; name: string } | null>(null);
  const [guardedNode, setGuardedNode] = useState<TaxonomyNode | null>(null);
  const [reassignId, setReassignId] = useState<string>("");

  const invTax = () => qc.invalidateQueries({ queryKey: ["taxonomies"] });
  const invNodes = () => qc.invalidateQueries({ queryKey: ["taxonomy-nodes"] });

  const createTax = useMutation({
    mutationFn: () => createTaxonomy(token, newTax.name.trim(), newTax.appliesTo),
    onSuccess: (t) => {
      setNewTax({ name: "", appliesTo: "asset" });
      setSelected(t.id);
      invTax();
    },
  });

  const addNodeMut = useMutation({
    mutationFn: () => addNode(token, sel!, node.parentId || null, node.name.trim()),
    onSuccess: () => {
      setNode({ parentId: "", name: "" });
      invNodes();
    },
  });

  const patchNodeMut = useMutation({
    mutationFn: (args: { nodeId: string; name?: string; sortOrder?: number; parentId?: string | null; clearParent?: boolean }) =>
      updateNode(token, sel!, args.nodeId, {
        name: args.name,
        sortOrder: args.sortOrder,
        parentId: args.parentId,
        clearParent: args.clearParent,
      }),
    onSuccess: () => {
      setRenamingNode(null);
      invNodes();
    },
  });

  const delNodeMut = useMutation({
    mutationFn: (args: { nodeId: string; reassignToNodeId?: string; force?: boolean }) =>
      deleteNode(token, sel!, args.nodeId, { reassignToNodeId: args.reassignToNodeId, force: args.force }),
    onSuccess: () => {
      setGuardedNode(null);
      setReassignId("");
      invNodes();
    },
  });

  const depthOf = (nodes: { id: string; parentId: string | null }[], id: string | null): number => {
    let d = 0;
    let cur = nodes.find((n) => n.id === id)?.parentId ?? null;
    const seen = new Set<string>();
    while (cur && !seen.has(cur)) {
      seen.add(cur);
      d++;
      cur = nodes.find((n) => n.id === cur)?.parentId ?? null;
    }
    return d;
  };

  const requestDeleteNode = (n: TaxonomyNode, allNodes: TaxonomyNode[]) => {
    const hasChildren = allNodes.some((c) => c.parentId === n.id);
    if (hasChildren || (n.usageCount ?? 0) > 0) {
      const candidates = allNodes.filter((o) => o.id !== n.id);
      setGuardedNode(n);
      setReassignId(candidates[0]?.id ?? "");
    } else {
      delNodeMut.mutate({ nodeId: n.id });
    }
  };

  return (
    <Card style={styles.card}>
      <CardHeader>
        <CardTitle>Taxonomies</CardTitle>
        {taxQ.data && taxQ.data.length > 0 && (
          <select
            {...stylex.props(styles.select)}
            aria-label="Taxonomy"
            value={sel ?? ""}
            onChange={(e) => setSelected(e.target.value)}
          >
            {taxQ.data.map((t) => (
              <option key={t.id} value={t.id}>
                {t.name} ({t.appliesTo})
              </option>
            ))}
          </select>
        )}
      </CardHeader>
      {taxQ.isPending ? (
        <Loading />
      ) : taxQ.isError ? (
        <ErrorState error={taxQ.error} />
      ) : (
        <>
          {canWrite && (
            <div {...stylex.props(styles.addRow)}>
              <div {...stylex.props(styles.fieldGroup)}>
                <label {...stylex.props(styles.label)} htmlFor="tax-name">
                  New taxonomy
                </label>
                <input
                  id="tax-name"
                  {...stylex.props(styles.input)}
                  value={newTax.name}
                  onChange={(e) => setNewTax({ ...newTax, name: e.target.value })}
                  placeholder="e.g. Provenance regions"
                />
              </div>
              <div {...stylex.props(styles.fieldGroup)}>
                <label {...stylex.props(styles.label)} htmlFor="tax-applies">
                  Applies to
                </label>
                <select
                  id="tax-applies"
                  {...stylex.props(styles.select)}
                  value={newTax.appliesTo}
                  onChange={(e) => setNewTax({ ...newTax, appliesTo: e.target.value })}
                >
                  {ENTITY_TYPES.map((t) => (
                    <option key={t} value={t}>
                      {t.replace(/_/g, " ")}
                    </option>
                  ))}
                </select>
              </div>
              <button
                type="button"
                {...stylex.props(styles.btn, (!newTax.name.trim() || createTax.isPending) && styles.disabled)}
                disabled={!newTax.name.trim() || createTax.isPending}
                onClick={() => createTax.mutate()}
              >
                <Plus size={13} /> Add taxonomy
              </button>
            </div>
          )}
          {sel && nodesQ.data && (
            <>
              {nodesQ.data.length === 0 ? (
                <div {...stylex.props(styles.empty)}>No nodes yet — add the first below.</div>
              ) : (
                nodesQ.data.map((n, idx) => (
                  <div
                    key={n.id}
                    {...stylex.props(styles.row, styles.indent(4 + depthOf(nodesQ.data, n.id) * 18))}
                    data-testid="node-row"
                  >
                    {renamingNode?.id === n.id ? (
                      <>
                        <input
                          aria-label={`Rename node ${n.name}`}
                          {...stylex.props(styles.input)}
                          value={renamingNode.name}
                          onChange={(e) => setRenamingNode({ ...renamingNode, name: e.target.value })}
                        />
                        <button
                          type="button"
                          {...stylex.props(styles.btn)}
                          onClick={() => patchNodeMut.mutate({ nodeId: n.id, name: renamingNode.name.trim() })}
                        >
                          Save
                        </button>
                        <button type="button" {...stylex.props(styles.miniBtn)} onClick={() => setRenamingNode(null)}>
                          Cancel
                        </button>
                      </>
                    ) : (
                      <>
                        <div {...stylex.props(styles.grow)}>
                          <span {...stylex.props(styles.name)}>{n.name}</span>{" "}
                          <span {...stylex.props(styles.meta)}>· {n.usageCount ?? 0} linked</span>
                        </div>
                        {canWrite && (
                          <>
                            <button
                              type="button"
                              {...stylex.props(styles.miniBtn)}
                              aria-label={`Move up ${n.name}`}
                              onClick={() => patchNodeMut.mutate({ nodeId: n.id, sortOrder: Math.max(0, (n.sortOrder ?? idx) - 1) })}
                            >
                              ↑
                            </button>
                            <button
                              type="button"
                              {...stylex.props(styles.miniBtn)}
                              aria-label={`Move down ${n.name}`}
                              onClick={() => patchNodeMut.mutate({ nodeId: n.id, sortOrder: (n.sortOrder ?? idx) + 1 })}
                            >
                              ↓
                            </button>
                            <button
                              type="button"
                              {...stylex.props(styles.miniBtn)}
                              onClick={() => setRenamingNode({ id: n.id, name: n.name })}
                            >
                              Rename
                            </button>
                            <button
                              type="button"
                              {...stylex.props(styles.del)}
                              aria-label={`Delete node ${n.name}`}
                              onClick={() => requestDeleteNode(n, nodesQ.data)}
                            >
                              <Trash size={13} />
                            </button>
                          </>
                        )}
                      </>
                    )}
                  </div>
                ))
              )}

              {guardedNode && canWrite && (
                <div {...stylex.props(styles.guardBox)} data-testid="node-delete-guard">
                  <div {...stylex.props(styles.guardTitle)}>
                    Node "{guardedNode.name}" has child nodes or linked entities ({guardedNode.usageCount ?? 0} links). Reassign or confirm removal:
                  </div>
                  <div {...stylex.props(styles.guardRow)}>
                    {nodesQ.data.filter((o) => o.id !== guardedNode.id).length > 0 && (
                      <>
                        <select
                          {...stylex.props(styles.select)}
                          aria-label="Reassign to node"
                          value={reassignId}
                          onChange={(e) => setReassignId(e.target.value)}
                        >
                          {nodesQ.data
                            .filter((o) => o.id !== guardedNode.id)
                            .map((o) => (
                              <option key={o.id} value={o.id}>
                                {o.name}
                              </option>
                            ))}
                        </select>
                        <button
                          type="button"
                          {...stylex.props(styles.btn)}
                          onClick={() => delNodeMut.mutate({ nodeId: guardedNode.id, reassignToNodeId: reassignId })}
                        >
                          Reassign &amp; delete
                        </button>
                      </>
                    )}
                    <button
                      type="button"
                      {...stylex.props(styles.dangerBtn)}
                      onClick={() => delNodeMut.mutate({ nodeId: guardedNode.id, force: true })}
                    >
                      Force delete
                    </button>
                    <button type="button" {...stylex.props(styles.miniBtn)} onClick={() => setGuardedNode(null)}>
                      Cancel
                    </button>
                  </div>
                </div>
              )}

              {canWrite && (
                <div {...stylex.props(styles.addRow)}>
                  <div {...stylex.props(styles.fieldGroup)}>
                    <label {...stylex.props(styles.label)} htmlFor="node-parent">
                      Under
                    </label>
                    <select
                      id="node-parent"
                      {...stylex.props(styles.select)}
                      value={node.parentId}
                      onChange={(e) => setNode({ ...node, parentId: e.target.value })}
                    >
                      <option value="">— top level —</option>
                      {nodesQ.data.map((n) => (
                        <option key={n.id} value={n.id}>
                          {n.name}
                        </option>
                      ))}
                    </select>
                  </div>
                  <div {...stylex.props(styles.fieldGroup)}>
                    <label {...stylex.props(styles.label)} htmlFor="node-name">
                      Node
                    </label>
                    <input
                      id="node-name"
                      {...stylex.props(styles.input)}
                      value={node.name}
                      onChange={(e) => setNode({ ...node, name: e.target.value })}
                      placeholder="e.g. Switzerland"
                    />
                  </div>
                  <button
                    type="button"
                    {...stylex.props(styles.btn, (!node.name.trim() || addNodeMut.isPending) && styles.disabled)}
                    disabled={!node.name.trim() || addNodeMut.isPending}
                    onClick={() => addNodeMut.mutate()}
                  >
                    <Plus size={13} /> Add node
                  </button>
                </div>
              )}
            </>
          )}
        </>
      )}
    </Card>
  );
}

/** F33 / #29 — Principal-define extensibility: tags (usage counts + deletion guard/merge), typed custom fields
 *  (enum/select options + migrations), category templates, and user-defined taxonomy trees. */
export function Customization() {
  const { can } = useAuth();
  if (!can("custom_field", "read") && !can("taxonomy", "read") && !can("tag", "read")) {
    return (
      <div>
        <header {...stylex.props(styles.header)}>
          <div {...stylex.props(styles.eyebrow)}>Finance &amp; system · customization</div>
          <h1 {...stylex.props(styles.title)}>Customization</h1>
        </header>
        <EmptyState title="Not available">You don't have access to the data-model customization.</EmptyState>
      </div>
    );
  }
  return (
    <div>
      <header {...stylex.props(styles.header)}>
        <div {...stylex.props(styles.eyebrow)}>Finance &amp; system · customization</div>
        <h1 {...stylex.props(styles.title)}>Customization</h1>
        <p {...stylex.props(styles.desc)}>
          Shape the registry to the estate: define <strong>tags</strong> with usage guards, typed{" "}
          <strong>custom fields</strong> &amp; <strong>category templates</strong> with enum migrations, and your own{" "}
          <strong>taxonomy</strong> trees.
        </p>
      </header>
      <TagsCard canWrite={can("tag", "write")} />
      <CustomFieldsCard canWrite={can("custom_field", "write")} />
      <TemplatesEditorCard canWrite={can("asset", "write")} />
      <TaxonomiesCard canWrite={can("taxonomy", "write")} />
    </div>
  );
}
