import * as stylex from "@stylexjs/stylex";
import { useState, type ChangeEvent } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Card, CardHeader, CardTitle } from "../../components/Card";
import { Pill } from "../../components/Pill";
import { useAuth } from "../../state/AuthContext";
import { fmtMoney } from "../../data/money";
import {
  IMPORT_DOMAINS,
  listImportBatches,
  getImportBatch,
  uploadImportCsv,
  applyImportMapping,
  updateImportRow,
  commitImportBatch,
  undoImportBatch,
  type ImportBatchDetail,
  type ImportRow,
} from "../../services/onboarding";

const styles = stylex.create({
  card: { marginBottom: "20px" },
  grid2: { display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(220px, 1fr))", gap: "12px", marginBottom: "14px" },
  fieldGroup: { display: "flex", flexDirection: "column", gap: "5px" },
  label: { fontSize: "12px", color: colors.ink3, fontWeight: 500 },
  input: { padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13px" },
  textarea: { width: "100%", boxSizing: "border-box", minHeight: "120px", padding: "10px 12px", borderRadius: radius.md, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "12.5px", fontFamily: "monospace", marginBottom: "12px" },
  select: { padding: "7px 9px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, fontSize: "13px", cursor: "pointer" },
  btn: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "9px 15px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px", fontWeight: 600 },
  btnSecondary: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "7px 12px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "12.5px" },
  btnDanger: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "7px 12px", borderRadius: radius.sm, border: `1px solid ${colors.danger}`, backgroundColor: colors.dangerSoft, color: colors.danger, cursor: "pointer", fontSize: "12.5px", fontWeight: 600 },
  disabled: { opacity: 0.5, cursor: "not-allowed" },
  actions: { display: "flex", alignItems: "center", gap: "10px", flexWrap: "wrap", marginTop: "14px" },
  mapGrid: { display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(230px, 1fr))", gap: "10px", padding: "8px 0" },
  mapCard: { padding: "10px 12px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgSunken, display: "flex", flexDirection: "column", gap: "6px" },
  summaryStrip: { display: "flex", gap: "8px", flexWrap: "wrap", marginBottom: "14px" },
  rowCard: { padding: "12px 14px", borderTop: `1px solid ${colors.line}`, display: "flex", flexDirection: "column", gap: "8px" },
  rowTop: { display: "flex", alignItems: "center", gap: "10px", flexWrap: "wrap" },
  rowNum: { fontSize: "12px", fontWeight: 700, color: colors.ink3, fontVariantNumeric: "tabular-nums" },
  grow: { flex: 1, minWidth: 0 },
  rawPreview: { fontSize: "12.5px", color: colors.ink2 },
  errList: { fontSize: "12px", color: colors.danger },
  dupNote: { fontSize: "12px", color: colors.warn },
  inlineEditGrid: { display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(150px, 1fr))", gap: "8px", padding: "8px", borderRadius: radius.sm, backgroundColor: colors.bgSunken },
  confirmBox: { marginTop: "14px", padding: "12px 14px", borderRadius: radius.md, border: `1px solid ${colors.line}`, backgroundColor: colors.bgSunken, display: "flex", flexDirection: "column", gap: "10px" },
  checkLabel: { display: "flex", alignItems: "center", gap: "8px", fontSize: "13px", color: colors.ink },
  reportBox: { padding: "14px 16px", borderRadius: radius.md, backgroundColor: colors.positiveSoft, border: `1px solid ${colors.line}`, display: "flex", flexDirection: "column", gap: "8px" },
  reportTitle: { fontSize: "14px", fontWeight: 600, color: colors.positive },
  reportMeta: { fontSize: "13px", color: colors.ink2 },
  errBanner: { marginTop: "10px", padding: "8px 10px", borderRadius: radius.sm, backgroundColor: colors.dangerSoft, color: colors.danger, fontSize: "12.5px" },
  batchListRow: { display: "flex", alignItems: "center", gap: "10px", padding: "8px 4px", borderTop: `1px solid ${colors.line}`, flexWrap: "wrap" },
});

const SAMPLE_CSV: Record<string, string> = {
  assets: "title,maker,cost_minor,currency,serial\nRoyal Oak Jumbo,Audemars Piguet,4200000,GBP,AP-15202-01\nNautilus 5711,Patek Philippe,5500000,GBP,PP-5711-09",
  vendors: "name,type,trade,rating\nMayfair Horology Ltd,business,Watch servicing,5",
  products: "name,preferred_spec,unit,stock_status\nSan Pellegrino,750ml glass,case,in_stock",
  people: "name,role,jurisdiction,contract_type,payroll_ref\nClara Sterling,Estate Manager,uk,Full-time,UK-PR-101",
};

export function BulkImportWizard() {
  const { token } = useAuth();
  const qc = useQueryClient();

  const [targetDomain, setTargetDomain] = useState<string>("assets");
  const [filename, setFilename] = useState<string>("estate-import.csv");
  const [csvContent, setCsvContent] = useState<string>(SAMPLE_CSV.assets);
  const [activeDetail, setActiveDetail] = useState<ImportBatchDetail | null>(null);
  const [mappingDraft, setMappingDraft] = useState<Record<string, string>>({});
  const [editingRowId, setEditingRowId] = useState<string | null>(null);
  const [rowDraft, setRowDraft] = useState<Record<string, string>>({});
  const [confirmedCheck, setConfirmedCheck] = useState(false);

  const batchesQ = useQuery({
    queryKey: ["onboarding-imports", token],
    queryFn: () => listImportBatches(token),
  });

  const refreshBatches = () => qc.invalidateQueries({ queryKey: ["onboarding-imports"] });

  const loadBatch = async (id: string) => {
    const det = await getImportBatch(token, id);
    setActiveDetail(det);
    setMappingDraft(det.batch.columnMapping);
    setConfirmedCheck(false);
  };

  const stageMut = useMutation({
    mutationFn: () =>
      uploadImportCsv(token, {
        targetDomain,
        filename: filename.trim() || `${targetDomain}.csv`,
        csvContent,
      }),
    onSuccess: (det) => {
      setActiveDetail(det);
      setMappingDraft(det.batch.columnMapping);
      setConfirmedCheck(false);
      refreshBatches();
    },
  });

  const mapMut = useMutation({
    mutationFn: () => applyImportMapping(token, activeDetail!.batch.id, mappingDraft),
    onSuccess: (det) => {
      setActiveDetail(det);
      refreshBatches();
    },
  });

  const rowMut = useMutation({
    mutationFn: (args: { rowId: string; rawData?: Record<string, string>; resolution?: "import" | "skip" | "update_existing" }) =>
      updateImportRow(token, activeDetail!.batch.id, args.rowId, {
        rawData: args.rawData,
        resolution: args.resolution,
      }),
    onSuccess: (updatedRow) => {
      setEditingRowId(null);
      setActiveDetail((prev) =>
        prev
          ? {
              ...prev,
              rows: prev.rows.map((r) => (r.id === updatedRow.id ? updatedRow : r)),
            }
          : null,
      );
    },
  });

  const commitMut = useMutation({
    mutationFn: () => commitImportBatch(token, activeDetail!.batch.id, { confirmed: true }),
    onSuccess: (res) => {
      setActiveDetail((prev) => (prev ? { ...prev, batch: res.batch } : null));
      setConfirmedCheck(false);
      refreshBatches();
    },
  });

  const undoMut = useMutation({
    mutationFn: (batchId: string) => undoImportBatch(token, batchId),
    onSuccess: (res) => {
      setActiveDetail((prev) => (prev && prev.batch.id === res.batch.id ? { ...prev, batch: res.batch } : prev));
      refreshBatches();
    },
  });

  const handleFileUpload = (e: ChangeEvent<HTMLInputElement>) => {
    const f = e.target.files?.[0];
    if (!f) return;
    setFilename(f.name);
    const reader = new FileReader();
    reader.onload = () => {
      if (typeof reader.result === "string") setCsvContent(reader.result);
    };
    reader.readAsText(f);
  };

  const downloadReport = () => {
    if (!activeDetail) return;
    const blob = new Blob([JSON.stringify(activeDetail.batch.summaryReport, null, 2)], { type: "application/json" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = `${activeDetail.batch.filename}-audit-report.json`;
    a.click();
    URL.revokeObjectURL(url);
  };

  const rows = activeDetail?.rows ?? [];
  const blockingErrors = rows.filter((r) => r.resolution !== "skip" && r.validationErrors.length > 0).length;
  const duplicateRows = rows.filter((r) => Boolean(r.duplicateReason)).length;
  const readyRows = rows.filter((r) => r.resolution !== "skip" && r.validationErrors.length === 0).length;

  const startEditRow = (r: ImportRow) => {
    setEditingRowId(r.id);
    setRowDraft({ ...r.rawData });
  };

  const mutError =
    (stageMut.error as Error | null) ??
    (mapMut.error as Error | null) ??
    (rowMut.error as Error | null) ??
    (commitMut.error as Error | null) ??
    (undoMut.error as Error | null);

  return (
    <div data-testid="bulk-import-wizard">
      <Card style={styles.card}>
        <CardHeader>
          <CardTitle>1 · Stage CSV into isolated import batch</CardTitle>
        </CardHeader>
        <div {...stylex.props(styles.grid2)}>
          <div {...stylex.props(styles.fieldGroup)}>
            <label {...stylex.props(styles.label)} htmlFor="imp-domain">
              Target domain
            </label>
            <select
              id="imp-domain"
              {...stylex.props(styles.select)}
              value={targetDomain}
              onChange={(e) => {
                const dom = e.target.value;
                setTargetDomain(dom);
                setCsvContent(SAMPLE_CSV[dom] ?? "");
              }}
            >
              {IMPORT_DOMAINS.map((d) => (
                <option key={d} value={d}>
                  {d}
                </option>
              ))}
            </select>
          </div>
          <div {...stylex.props(styles.fieldGroup)}>
            <label {...stylex.props(styles.label)} htmlFor="imp-filename">
              Batch filename
            </label>
            <input
              id="imp-filename"
              {...stylex.props(styles.input)}
              value={filename}
              onChange={(e) => setFilename(e.target.value)}
            />
          </div>
          <div {...stylex.props(styles.fieldGroup)}>
            <label {...stylex.props(styles.label)} htmlFor="imp-file">
              Upload CSV file
            </label>
            <input id="imp-file" type="file" accept=".csv,.tsv,text/csv" onChange={handleFileUpload} />
          </div>
        </div>

        <label {...stylex.props(styles.label)} htmlFor="imp-csv">
          CSV / TSV content
        </label>
        <textarea
          id="imp-csv"
          {...stylex.props(styles.textarea)}
          value={csvContent}
          onChange={(e) => setCsvContent(e.target.value)}
        />
        <div {...stylex.props(styles.actions)}>
          <button
            type="button"
            {...stylex.props(styles.btn, (!csvContent.trim() || stageMut.isPending) && styles.disabled)}
            disabled={!csvContent.trim() || stageMut.isPending}
            onClick={() => stageMut.mutate()}
            data-testid="stage-csv-btn"
          >
            {stageMut.isPending ? "Staging…" : "Stage CSV for review"}
          </button>
        </div>
      </Card>

      {activeDetail && (
        <Card style={styles.card}>
          <CardHeader>
            <CardTitle>
              2 · Map columns &amp; validate ({activeDetail.batch.filename} · {activeDetail.batch.status})
            </CardTitle>
          </CardHeader>

          {activeDetail.batch.status !== "committed" && activeDetail.batch.status !== "undone" && (
            <>
              <div {...stylex.props(styles.mapGrid)}>
                {activeDetail.batch.headers.map((hdr) => (
                  <div key={hdr} {...stylex.props(styles.mapCard)}>
                    <label {...stylex.props(styles.label)} htmlFor={`map-${hdr}`}>
                      CSV column: <strong>{hdr}</strong>
                    </label>
                    <select
                      id={`map-${hdr}`}
                      {...stylex.props(styles.select)}
                      value={mappingDraft[hdr] ?? "_ignore"}
                      onChange={(e) => setMappingDraft({ ...mappingDraft, [hdr]: e.target.value })}
                    >
                      <option value="_ignore">— ignore column —</option>
                      {activeDetail.canonicalFields.map((cf) => (
                        <option key={cf} value={cf}>
                          {cf}
                        </option>
                      ))}
                      <option value={`attr:${hdr}`}>attr:{hdr} (custom)</option>
                    </select>
                  </div>
                ))}
              </div>
              <div {...stylex.props(styles.actions)}>
                <button
                  type="button"
                  {...stylex.props(styles.btn, mapMut.isPending && styles.disabled)}
                  disabled={mapMut.isPending}
                  onClick={() => mapMut.mutate()}
                  data-testid="apply-mapping-btn"
                >
                  {mapMut.isPending ? "Validating…" : "Validate & preview rows"}
                </button>
              </div>
            </>
          )}

          <div {...stylex.props(styles.summaryStrip)}>
            <Pill>{rows.length} total row(s)</Pill>
            <Pill tone="default">{readyRows} ready</Pill>
            {blockingErrors > 0 && <Pill tone="danger">{blockingErrors} with validation errors</Pill>}
            {duplicateRows > 0 && <Pill tone="warn">{duplicateRows} suspected duplicate(s)</Pill>}
          </div>

          {rows.map((r) => (
            <div key={r.id} {...stylex.props(styles.rowCard)} data-testid={`import-row-${r.rowNumber}`}>
              <div {...stylex.props(styles.rowTop)}>
                <span {...stylex.props(styles.rowNum)}>Row #{r.rowNumber}</span>
                <span {...stylex.props(styles.grow, styles.rawPreview)}>
                  {Object.entries(r.rawData)
                    .map(([k, v]) => `${k}: ${v || "—"}`)
                    .join(" · ")}
                </span>
                {activeDetail.batch.status !== "committed" && activeDetail.batch.status !== "undone" && (
                  <>
                    <select
                      aria-label={`Resolution for row ${r.rowNumber}`}
                      {...stylex.props(styles.select)}
                      value={r.resolution}
                      onChange={(e) =>
                        rowMut.mutate({
                          rowId: r.id,
                          resolution: e.target.value as "import" | "skip" | "update_existing",
                        })
                      }
                    >
                      <option value="import">Import as new</option>
                      <option value="skip">Skip row</option>
                      {r.duplicateOfId && <option value="update_existing">Update existing match</option>}
                    </select>
                    <button type="button" {...stylex.props(styles.btnSecondary)} onClick={() => startEditRow(r)}>
                      Edit inline
                    </button>
                  </>
                )}
              </div>

              {r.validationErrors.length > 0 && (
                <div {...stylex.props(styles.errList)} data-testid="row-validation-errors">
                  Errors: {r.validationErrors.join("; ")}
                </div>
              )}
              {r.duplicateReason && (
                <div {...stylex.props(styles.dupNote)} data-testid="row-duplicate-warning">
                  Duplicate check: {r.duplicateReason}
                </div>
              )}

              {editingRowId === r.id && (
                <div {...stylex.props(styles.inlineEditGrid)} data-testid="inline-row-editor">
                  {activeDetail.batch.headers.map((hdr) => (
                    <div key={hdr} {...stylex.props(styles.fieldGroup)}>
                      <label {...stylex.props(styles.label)} htmlFor={`edit-${r.id}-${hdr}`}>
                        {hdr}
                      </label>
                      <input
                        id={`edit-${r.id}-${hdr}`}
                        {...stylex.props(styles.input)}
                        value={rowDraft[hdr] ?? ""}
                        onChange={(e) => setRowDraft({ ...rowDraft, [hdr]: e.target.value })}
                      />
                    </div>
                  ))}
                  <div {...stylex.props(styles.actions)}>
                    <button
                      type="button"
                      {...stylex.props(styles.btn)}
                      onClick={() => rowMut.mutate({ rowId: r.id, rawData: rowDraft })}
                    >
                      Save row fix
                    </button>
                    <button type="button" {...stylex.props(styles.btnSecondary)} onClick={() => setEditingRowId(null)}>
                      Cancel
                    </button>
                  </div>
                </div>
              )}
            </div>
          ))}

          {activeDetail.batch.status === "validated" && (
            <div {...stylex.props(styles.confirmBox)} data-testid="commit-confirmation-box">
              <label {...stylex.props(styles.checkLabel)}>
                <input
                  type="checkbox"
                  checked={confirmedCheck}
                  onChange={(e) => setConfirmedCheck(e.target.checked)}
                />
                I have reviewed all staged rows, minor-unit cost provenance, and duplicate resolutions.
              </label>
              <div {...stylex.props(styles.actions)}>
                <button
                  type="button"
                  {...stylex.props(
                    styles.btn,
                    (!confirmedCheck || blockingErrors > 0 || commitMut.isPending) && styles.disabled,
                  )}
                  disabled={!confirmedCheck || blockingErrors > 0 || commitMut.isPending}
                  onClick={() => commitMut.mutate()}
                  data-testid="commit-import-btn"
                >
                  {commitMut.isPending ? "Committing…" : "Confirm & commit import"}
                </button>
              </div>
            </div>
          )}

          {(activeDetail.batch.status === "committed" || activeDetail.batch.status === "undone") && (
            <div {...stylex.props(styles.reportBox)} data-testid="import-audit-report">
              <div {...stylex.props(styles.reportTitle)}>
                Batch {activeDetail.batch.status === "undone" ? "undone" : "committed"} · Audit summary report
              </div>
              <div {...stylex.props(styles.reportMeta)}>
                Imported: <strong>{activeDetail.batch.summaryReport?.importedCount ?? 0}</strong> · Updated:{" "}
                <strong>{activeDetail.batch.summaryReport?.updatedCount ?? 0}</strong> · Skipped:{" "}
                <strong>{activeDetail.batch.summaryReport?.skippedCount ?? 0}</strong>
                {activeDetail.batch.summaryReport?.totalCostMinorByCurrency &&
                  Object.entries(activeDetail.batch.summaryReport.totalCostMinorByCurrency).map(([ccy, minor]) => (
                    <span key={ccy}>
                      {" "}
                      · Basis ({ccy}): <strong>{fmtMoney(minor, ccy)}</strong>
                    </span>
                  ))}
              </div>
              <div {...stylex.props(styles.actions)}>
                <button type="button" {...stylex.props(styles.btnSecondary)} onClick={downloadReport}>
                  Download JSON audit report
                </button>
                {activeDetail.batch.status === "committed" && (
                  <button
                    type="button"
                    {...stylex.props(styles.btnDanger)}
                    disabled={undoMut.isPending}
                    onClick={() => undoMut.mutate(activeDetail.batch.id)}
                    data-testid="undo-import-btn"
                  >
                    Undo batch
                  </button>
                )}
              </div>
            </div>
          )}
        </Card>
      )}

      {batchesQ.data && batchesQ.data.length > 0 && (
        <Card style={styles.card}>
          <CardHeader>
            <CardTitle>Recent import batches</CardTitle>
          </CardHeader>
          {batchesQ.data.map((b) => (
            <div key={b.id} {...stylex.props(styles.batchListRow)} data-testid="recent-batch-row">
              <span {...stylex.props(styles.grow)}>
                <strong>{b.filename}</strong> · {b.targetDomain} · <Pill>{b.status}</Pill>
              </span>
              <button type="button" {...stylex.props(styles.btnSecondary)} onClick={() => void loadBatch(b.id)}>
                Inspect
              </button>
              {b.status === "committed" && (
                <button type="button" {...stylex.props(styles.btnDanger)} onClick={() => undoMut.mutate(b.id)}>
                  Undo
                </button>
              )}
            </div>
          ))}
        </Card>
      )}

      {mutError && (
        <div {...stylex.props(styles.errBanner)} role="alert">
          {mutError.message}
        </div>
      )}
    </div>
  );
}
