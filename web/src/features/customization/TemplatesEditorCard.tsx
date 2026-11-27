import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Card, CardHeader, CardTitle } from "../../components/Card";
import { Pill } from "../../components/Pill";
import { Plus } from "../../components/icons";
import { Loading, ErrorState } from "../../components/states";
import { useAuth } from "../../state/AuthContext";
import {
  listTemplates,
  saveTemplate,
  migrateTemplateKey,
  migrateTemplateOption,
  TEMPLATE_FIELD_TYPES,
  type TemplateField,
} from "../../services/templates";

const styles = stylex.create({
  card: { marginBottom: "20px" },
  row: { display: "flex", alignItems: "center", gap: "10px", padding: "9px 4px", borderTop: `1px solid ${colors.line}`, flexWrap: "wrap" },
  grow: { flex: 1, minWidth: 0 },
  name: { fontSize: "13.5px", color: colors.ink, fontWeight: 500 },
  meta: { fontSize: "12px", color: colors.ink3 },
  addRow: { display: "flex", gap: "8px", alignItems: "flex-end", flexWrap: "wrap", paddingTop: "14px" },
  fieldGroup: { display: "flex", flexDirection: "column", gap: "4px" },
  label: { fontSize: "11px", color: colors.ink3 },
  input: { padding: "7px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13px", minWidth: "130px" },
  select: { padding: "7px 9px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, fontSize: "13px", cursor: "pointer" },
  btn: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "8px 12px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px" },
  btnSecondary: { display: "inline-flex", alignItems: "center", gap: "5px", padding: "5px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "12px" },
  disabled: { opacity: 0.5, cursor: "not-allowed" },
  check: { display: "inline-flex", alignItems: "center", gap: "6px", fontSize: "13px", color: colors.ink2 },
  empty: { padding: "12px 4px", fontSize: "13px", color: colors.ink3 },
  subBox: { marginTop: "10px", padding: "10px 12px", borderRadius: radius.md, backgroundColor: colors.bgSunken, border: `1px solid ${colors.line}` },
  optChips: { display: "flex", flexWrap: "wrap", gap: "6px", marginTop: "6px" },
  notice: { marginTop: "8px", fontSize: "12px", color: colors.positive },
  err: { marginTop: "8px", fontSize: "12px", color: colors.danger },
});

export function TemplatesEditorCard({ canWrite }: { canWrite: boolean }) {
  const { token } = useAuth();
  const qc = useQueryClient();
  const tplQ = useQuery({
    queryKey: ["templates", token],
    queryFn: () => listTemplates(token),
  });

  const [selectedVertical, setSelectedVertical] = useState<string>("");
  const activeVertical = selectedVertical || tplQ.data?.[0]?.verticalKey || "watch";
  const currentTpl = tplQ.data?.find((t) => t.verticalKey === activeVertical) ?? null;

  const [newField, setNewField] = useState({
    key: "",
    displayLabel: "",
    fieldType: "string",
    required: false,
    optionsCsv: "",
  });
  const [renameForm, setRenameForm] = useState<{ fromKey: string; toKey: string; displayLabel: string } | null>(null);
  const [migrateOptForm, setMigrateOptForm] = useState<{ fieldKey: string; fromValue: string; toValue: string } | null>(null);
  const [statusMsg, setStatusMsg] = useState<string | null>(null);

  const inv = () => qc.invalidateQueries({ queryKey: ["templates"] });

  const appendFieldMut = useMutation({
    mutationFn: () => {
      const existing: TemplateField[] = currentTpl?.fields ?? [];
      const isEnum = newField.fieldType === "enum" || newField.fieldType === "select";
      const parsedOpts = isEnum
        ? newField.optionsCsv
            .split(",")
            .map((s) => s.trim())
            .filter(Boolean)
            .map((v, i) => ({ id: `${newField.key.trim()}-${i}`, value: v, label: v, sortOrder: i, deprecated: false }))
        : [];
      const nextFields: TemplateField[] = [
        ...existing.filter((f) => f.key !== newField.key.trim()),
        {
          key: newField.key.trim(),
          fieldType: newField.fieldType,
          required: newField.required,
          displayLabel: newField.displayLabel.trim() || null,
          options: parsedOpts,
        },
      ];
      return saveTemplate(token, {
        verticalKey: activeVertical,
        name: currentTpl?.name ?? activeVertical,
        fields: nextFields,
      });
    },
    onSuccess: () => {
      setNewField({ key: "", displayLabel: "", fieldType: "string", required: false, optionsCsv: "" });
      setStatusMsg("Template version saved.");
      inv();
    },
  });

  const migrateKeyMut = useMutation({
    mutationFn: () =>
      migrateTemplateKey(token, activeVertical, {
        fromKey: renameForm!.fromKey,
        toKey: renameForm!.toKey.trim(),
        newDisplayLabel: renameForm!.displayLabel.trim() || null,
      }),
    onSuccess: (res) => {
      setRenameForm(null);
      setStatusMsg(`Renamed '${res.fromKey}' → '${res.toKey}' (${res.recordsMigrated} asset(s) migrated).`);
      inv();
    },
  });

  const migrateOptMut = useMutation({
    mutationFn: () =>
      migrateTemplateOption(token, activeVertical, {
        fieldKey: migrateOptForm!.fieldKey,
        fromValue: migrateOptForm!.fromValue,
        toValue: migrateOptForm!.toValue.trim(),
        deprecateOld: true,
      }),
    onSuccess: (res) => {
      setMigrateOptForm(null);
      setStatusMsg(`Migrated '${res.fromValue}' → '${res.toValue}' (${res.recordsMigrated} asset(s) updated).`);
      inv();
    },
  });

  return (
    <Card style={styles.card}>
      <CardHeader>
        <CardTitle>Category templates</CardTitle>
        {tplQ.data && tplQ.data.length > 0 && (
          <select
            {...stylex.props(styles.select)}
            aria-label="Template vertical"
            value={activeVertical}
            onChange={(e) => {
              setSelectedVertical(e.target.value);
              setStatusMsg(null);
            }}
          >
            {tplQ.data.map((t) => (
              <option key={t.verticalKey} value={t.verticalKey}>
                {t.name ?? t.verticalKey} (v{t.version}{t.isTenantOverride ? " · custom" : ""})
              </option>
            ))}
          </select>
        )}
      </CardHeader>

      {tplQ.isPending ? (
        <Loading />
      ) : tplQ.isError ? (
        <ErrorState error={tplQ.error} />
      ) : !currentTpl || currentTpl.fields.length === 0 ? (
        <div {...stylex.props(styles.empty)}>No template fields defined for {activeVertical}.</div>
      ) : (
        currentTpl.fields.map((f) => {
          const isEnum = f.fieldType === "enum" || f.fieldType === "select";
          return (
            <div key={f.key} {...stylex.props(styles.row)} data-testid="template-field-row">
              <div {...stylex.props(styles.grow)}>
                <span {...stylex.props(styles.name)}>{f.displayLabel ?? f.key}</span>{" "}
                <span {...stylex.props(styles.meta)}>
                  · {f.key} · {f.fieldType}
                  {f.required ? " · required" : ""}
                </span>
                {isEnum && f.options.length > 0 && (
                  <div {...stylex.props(styles.optChips)}>
                    {f.options.map((o) => (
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
                  <button
                    type="button"
                    {...stylex.props(styles.btnSecondary)}
                    onClick={() =>
                      setRenameForm({
                        fromKey: f.key,
                        toKey: f.key,
                        displayLabel: f.displayLabel ?? "",
                      })
                    }
                  >
                    Rename key
                  </button>
                  {isEnum && f.options.length > 0 && (
                    <button
                      type="button"
                      {...stylex.props(styles.btnSecondary)}
                      onClick={() =>
                        setMigrateOptForm({
                          fieldKey: f.key,
                          fromValue: f.options[0].value,
                          toValue: "",
                        })
                      }
                    >
                      Migrate option
                    </button>
                  )}
                </>
              )}
            </div>
          );
        })
      )}

      {renameForm && canWrite && (
        <div {...stylex.props(styles.subBox)} data-testid="template-rename-box">
          <div {...stylex.props(styles.addRow)}>
            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.label)} htmlFor="tpl-rename-to">
                Rename '{renameForm.fromKey}' to key
              </label>
              <input
                id="tpl-rename-to"
                {...stylex.props(styles.input)}
                value={renameForm.toKey}
                onChange={(e) => setRenameForm({ ...renameForm, toKey: e.target.value })}
              />
            </div>
            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.label)} htmlFor="tpl-rename-lbl">
                Display label
              </label>
              <input
                id="tpl-rename-lbl"
                {...stylex.props(styles.input)}
                value={renameForm.displayLabel}
                onChange={(e) => setRenameForm({ ...renameForm, displayLabel: e.target.value })}
              />
            </div>
            <button
              type="button"
              {...stylex.props(styles.btn, (!renameForm.toKey.trim() || migrateKeyMut.isPending) && styles.disabled)}
              disabled={!renameForm.toKey.trim() || migrateKeyMut.isPending}
              onClick={() => migrateKeyMut.mutate()}
            >
              Migrate key
            </button>
            <button type="button" {...stylex.props(styles.btnSecondary)} onClick={() => setRenameForm(null)}>
              Cancel
            </button>
          </div>
        </div>
      )}

      {migrateOptForm && canWrite && (
        <div {...stylex.props(styles.subBox)} data-testid="template-migrate-opt-box">
          <div {...stylex.props(styles.addRow)}>
            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.label)} htmlFor="tpl-opt-from">
                From value ({migrateOptForm.fieldKey})
              </label>
              <input
                id="tpl-opt-from"
                {...stylex.props(styles.input)}
                value={migrateOptForm.fromValue}
                onChange={(e) => setMigrateOptForm({ ...migrateOptForm, fromValue: e.target.value })}
              />
            </div>
            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.label)} htmlFor="tpl-opt-to">
                Migrate to value
              </label>
              <input
                id="tpl-opt-to"
                {...stylex.props(styles.input)}
                value={migrateOptForm.toValue}
                onChange={(e) => setMigrateOptForm({ ...migrateOptForm, toValue: e.target.value })}
              />
            </div>
            <button
              type="button"
              {...stylex.props(styles.btn, (!migrateOptForm.toValue.trim() || migrateOptMut.isPending) && styles.disabled)}
              disabled={!migrateOptForm.toValue.trim() || migrateOptMut.isPending}
              onClick={() => migrateOptMut.mutate()}
            >
              Apply option migration
            </button>
            <button type="button" {...stylex.props(styles.btnSecondary)} onClick={() => setMigrateOptForm(null)}>
              Cancel
            </button>
          </div>
        </div>
      )}

      {canWrite && (
        <div {...stylex.props(styles.addRow)}>
          <div {...stylex.props(styles.fieldGroup)}>
            <label {...stylex.props(styles.label)} htmlFor="tpl-key">
              Template key
            </label>
            <input
              id="tpl-key"
              {...stylex.props(styles.input)}
              value={newField.key}
              onChange={(e) => setNewField({ ...newField, key: e.target.value })}
              placeholder="e.g. dial_finish"
            />
          </div>
          <div {...stylex.props(styles.fieldGroup)}>
            <label {...stylex.props(styles.label)} htmlFor="tpl-disp">
              Display label
            </label>
            <input
              id="tpl-disp"
              {...stylex.props(styles.input)}
              value={newField.displayLabel}
              onChange={(e) => setNewField({ ...newField, displayLabel: e.target.value })}
              placeholder="e.g. Dial finish"
            />
          </div>
          <div {...stylex.props(styles.fieldGroup)}>
            <label {...stylex.props(styles.label)} htmlFor="tpl-type">
              Field type
            </label>
            <select
              id="tpl-type"
              {...stylex.props(styles.select)}
              value={newField.fieldType}
              onChange={(e) => setNewField({ ...newField, fieldType: e.target.value })}
            >
              {TEMPLATE_FIELD_TYPES.map((t) => (
                <option key={t} value={t}>
                  {t}
                </option>
              ))}
            </select>
          </div>
          {(newField.fieldType === "enum" || newField.fieldType === "select") && (
            <div {...stylex.props(styles.fieldGroup)}>
              <label {...stylex.props(styles.label)} htmlFor="tpl-opts">
                Options (comma-separated)
              </label>
              <input
                id="tpl-opts"
                {...stylex.props(styles.input)}
                value={newField.optionsCsv}
                onChange={(e) => setNewField({ ...newField, optionsCsv: e.target.value })}
                placeholder="lacquer, tapisserie, enamel"
              />
            </div>
          )}
          <label {...stylex.props(styles.check)}>
            <input
              type="checkbox"
              checked={newField.required}
              onChange={(e) => setNewField({ ...newField, required: e.target.checked })}
            />{" "}
            Required
          </label>
          <button
            type="button"
            {...stylex.props(styles.btn, (!newField.key.trim() || appendFieldMut.isPending) && styles.disabled)}
            disabled={!newField.key.trim() || appendFieldMut.isPending}
            onClick={() => appendFieldMut.mutate()}
          >
            <Plus size={13} /> Save template field
          </button>
        </div>
      )}

      {statusMsg && <div {...stylex.props(styles.notice)}>{statusMsg}</div>}
      {(appendFieldMut.isError || migrateKeyMut.isError || migrateOptMut.isError) && (
        <div {...stylex.props(styles.err)} role="alert">
          {((appendFieldMut.error || migrateKeyMut.error || migrateOptMut.error) as Error)?.message ?? "Template update failed."}
        </div>
      )}
    </Card>
  );
}
