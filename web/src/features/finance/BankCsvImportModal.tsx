import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Pill } from "../../components/Pill";
import { fmtMoney } from "../../data/money";
import {
  commitBankCsv,
  previewBankCsv,
  type CsvCommitRow,
  type CsvPreviewResult,
  type CsvPreviewRow,
} from "../../services/finance";

const styles = stylex.create({
  overlay: { position: "fixed", inset: 0, backgroundColor: "rgba(0,0,0,0.45)", display: "grid", placeItems: "center", zIndex: 60 },
  modal: { width: "760px", maxWidth: "94vw", maxHeight: "88vh", overflowY: "auto", backgroundColor: colors.bgElev, borderRadius: radius.lg, border: `1px solid ${colors.line}`, padding: "24px" },
  title: { fontSize: "18px", fontWeight: 600, color: colors.ink, marginBottom: "6px" },
  sub: { fontSize: "13px", color: colors.ink3, marginBottom: "16px" },
  grid3: { display: "grid", gridTemplateColumns: "repeat(3, 1fr)", gap: "10px", marginBottom: "12px" },
  field: { display: "block", marginBottom: "12px" },
  label: { display: "block", fontSize: "12px", color: colors.ink3, marginBottom: "5px" },
  control: { width: "100%", padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13px", boxSizing: "border-box" },
  textarea: { width: "100%", minHeight: "96px", padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "12.5px", fontFamily: "monospace", boxSizing: "border-box" },
  summaryBar: { display: "flex", alignItems: "center", gap: "8px", padding: "10px 12px", borderRadius: radius.sm, backgroundColor: colors.bgSunken, marginBottom: "12px", flexWrap: "wrap" },
  table: { width: "100%", borderCollapse: "collapse", marginBottom: "14px" },
  th: { textAlign: "left", fontSize: "11px", textTransform: "uppercase", letterSpacing: "0.04em", color: colors.ink3, padding: "8px 10px", borderBottom: `1px solid ${colors.line}` },
  td: { padding: "8px 10px", borderBottom: `1px solid ${colors.line}`, fontSize: "12.5px", verticalAlign: "top" },
  cellInput: { width: "100%", padding: "5px 7px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "12.5px", boxSizing: "border-box" },
  errText: { color: colors.danger, fontSize: "11.5px", marginTop: "4px" },
  actions: { display: "flex", justifyContent: "flex-end", gap: "10px", marginTop: "16px" },
  ghost: { padding: "8px 14px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "13px" },
  secondary: { padding: "8px 14px", borderRadius: radius.sm, border: `1px solid ${colors.accent}`, backgroundColor: colors.accentSoft, color: colors.accent, cursor: "pointer", fontSize: "13px", fontWeight: 500 },
  primary: { padding: "8px 14px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px", fontWeight: 500 },
});

type EditablePreviewRow = {
  rowNumber: number;
  include: boolean;
  postedOn: string;
  description: string;
  signedMajor: string;
  currency: string;
  providerTxId: string | null;
  duplicateInFile: boolean;
  duplicateInDb: boolean;
  errors: string[];
  status: string;
};

function parseMajorToSignedMinor(raw: string): number | null {
  const cleaned = raw.replace(/[£$€,\s]/g, "").trim();
  if (!cleaned) return null;
  const num = Number(cleaned);
  if (!Number.isFinite(num)) return null;
  return Math.round(num * 100);
}

function toEditable(r: CsvPreviewRow, defaultCurrency: string): EditablePreviewRow {
  const signedMajor = r.signedAmountMinor != null ? (r.signedAmountMinor / 100).toFixed(2) : "";
  return {
    rowNumber: r.rowNumber,
    include: r.status === "ready",
    postedOn: r.postedOn ?? "",
    description: r.description ?? "",
    signedMajor,
    currency: r.currency ?? defaultCurrency,
    providerTxId: r.providerTxId,
    duplicateInFile: r.duplicateInFile,
    duplicateInDb: r.duplicateInDb,
    errors: r.errors,
    status: r.status,
  };
}

function detectHeaders(csv: string): string[] {
  const firstLine = csv.split(/\r?\n/).find((l) => l.trim().length > 0) ?? "";
  return firstLine.split(",").map((h) => h.replace(/^"|"$/g, "").trim()).filter(Boolean);
}

export function BankCsvImportModal({
  token,
  accountId,
  accountCurrency,
  onClose,
}: {
  token: string | null;
  accountId: string;
  accountCurrency: string;
  onClose: () => void;
}) {
  const qc = useQueryClient();
  const [csv, setCsv] = useState("");
  const [dateCol, setDateCol] = useState("Date");
  const [descriptionCol, setDescriptionCol] = useState("Description");
  const [amountMode, setAmountMode] = useState<"single" | "split">("single");
  const [amountCol, setAmountCol] = useState("Amount");
  const [debitCol, setDebitCol] = useState("Debit");
  const [creditCol, setCreditCol] = useState("Credit");
  const [currencyCol, setCurrencyCol] = useState("");
  const [dateFormat, setDateFormat] = useState("");
  const [preview, setPreview] = useState<CsvPreviewResult | null>(null);
  const [editableRows, setEditableRows] = useState<EditablePreviewRow[]>([]);
  const [committedCount, setCommittedCount] = useState<number | null>(null);

  const applyDetectedHeaders = (raw: string) => {
    const hdrs = detectHeaders(raw);
    const findMatch = (candidates: string[]) =>
      hdrs.find((h) => candidates.some((c) => h.toLowerCase().includes(c)));
    const d = findMatch(["date", "booked", "posted"]);
    const desc = findMatch(["description", "narrative", "payee", "memo", "details"]);
    const amt = findMatch(["amount", "value"]);
    const deb = findMatch(["debit", "money out", "out"]);
    const cred = findMatch(["credit", "money in", "in"]);
    const ccy = findMatch(["currency", "ccy"]);
    if (d) setDateCol(d);
    if (desc) setDescriptionCol(desc);
    if (deb && cred && !amt) {
      setAmountMode("split");
      setDebitCol(deb);
      setCreditCol(cred);
    } else if (amt) {
      setAmountMode("single");
      setAmountCol(amt);
    }
    if (ccy) setCurrencyCol(ccy);
  };

  const handleFileChange = (file: File | undefined) => {
    if (!file) return;
    const reader = new FileReader();
    reader.onload = () => {
      const text = typeof reader.result === "string" ? reader.result : "";
      setCsv(text);
      applyDetectedHeaders(text);
    };
    reader.readAsText(file);
  };

  const previewMut = useMutation({
    mutationFn: () =>
      previewBankCsv(token, accountId, csv, {
        dateCol: dateCol.trim(),
        descriptionCol: descriptionCol.trim(),
        amountCol: amountMode === "single" ? amountCol.trim() : null,
        debitCol: amountMode === "split" ? debitCol.trim() : null,
        creditCol: amountMode === "split" ? creditCol.trim() : null,
        currencyCol: currencyCol.trim() || null,
        dateFormat: dateFormat.trim() || null,
        defaultCurrency: accountCurrency,
        hasHeader: true,
      }),
    onSuccess: (res) => {
      setPreview(res);
      setEditableRows(res.rows.map((r) => toEditable(r, accountCurrency)));
      setCommittedCount(null);
    },
  });

  const buildCommittableRows = (): CsvCommitRow[] =>
    editableRows
      .filter((r) => r.include)
      .flatMap((r) => {
        const signedMinor = parseMajorToSignedMinor(r.signedMajor);
        const dateOk = /^\d{4}-\d{2}-\d{2}$/.test(r.postedOn.trim());
        const descOk = r.description.trim().length > 0;
        const ccyOk = /^[A-Z]{3}$/.test(r.currency.trim().toUpperCase());
        if (!dateOk || !descOk || signedMinor === null || !ccyOk) return [];
        return [
          {
            postedOn: r.postedOn.trim(),
            description: r.description.trim(),
            signedAmountMinor: signedMinor,
            currency: r.currency.trim().toUpperCase(),
            providerTxId: r.providerTxId,
          },
        ];
      });

  const committable = buildCommittableRows();

  const commitMut = useMutation({
    mutationFn: () => commitBankCsv(token, accountId, committable),
    onSuccess: (res) => {
      setCommittedCount(res.inserted);
      qc.invalidateQueries({ queryKey: ["bank", "txns"] });
      qc.invalidateQueries({ queryKey: ["bank", "suggest"] });
    },
  });

  const updateRow = (idx: number, patch: Partial<EditablePreviewRow>) => {
    setEditableRows((prev) =>
      prev.map((row, i) => {
        if (i !== idx) return row;
        const next = { ...row, ...patch };
        const signed = parseMajorToSignedMinor(next.signedMajor);
        const validNow =
          /^\d{4}-\d{2}-\d{2}$/.test(next.postedOn.trim()) &&
          next.description.trim().length > 0 &&
          signed !== null &&
          /^[A-Z]{3}$/.test(next.currency.trim().toUpperCase());
        if (validNow && next.status === "invalid") {
          return { ...next, errors: [], status: "ready", include: patch.include ?? true };
        }
        return next;
      }),
    );
  };

  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" onClick={onClose}>
      <div {...stylex.props(styles.modal)} data-testid="csv-import-modal" onClick={(e) => e.stopPropagation()}>
        <div {...stylex.props(styles.title)}>Import bank statement CSV</div>
        <div {...stylex.props(styles.sub)}>
          Map columns, validate every row, inspect duplicates, and correct issues before committing. Kanzen is read-only AIS — never moves money.
        </div>

        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.label)}>Statement CSV file (optional)</span>
          <input
            type="file"
            accept=".csv,text/csv"
            aria-label="CSV file"
            onChange={(e) => handleFileChange(e.target.files?.[0])}
          />
        </label>

        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.label)}>Raw CSV content</span>
          <textarea
            {...stylex.props(styles.textarea)}
            aria-label="Raw CSV"
            value={csv}
            onChange={(e) => {
              setCsv(e.target.value);
              applyDetectedHeaders(e.target.value);
            }}
            placeholder={"Date,Description,Amount,Currency\n2026-11-20,Waitrose Canary Wharf,-42.50,GBP"}
          />
        </label>

        <div {...stylex.props(styles.grid3)}>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>Date column</span>
            <input {...stylex.props(styles.control)} aria-label="Date column" value={dateCol} onChange={(e) => setDateCol(e.target.value)} />
          </label>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>Description column</span>
            <input {...stylex.props(styles.control)} aria-label="Description column" value={descriptionCol} onChange={(e) => setDescriptionCol(e.target.value)} />
          </label>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>Amount mode</span>
            <select
              {...stylex.props(styles.control)}
              aria-label="Amount mode"
              value={amountMode}
              onChange={(e) => setAmountMode(e.target.value as "single" | "split")}
            >
              <option value="single">Single signed Amount column</option>
              <option value="split">Separate Debit / Credit columns</option>
            </select>
          </label>
        </div>

        <div {...stylex.props(styles.grid3)}>
          {amountMode === "single" ? (
            <label {...stylex.props(styles.field)}>
              <span {...stylex.props(styles.label)}>Amount column</span>
              <input {...stylex.props(styles.control)} aria-label="Amount column" value={amountCol} onChange={(e) => setAmountCol(e.target.value)} />
            </label>
          ) : (
            <>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Debit column</span>
                <input {...stylex.props(styles.control)} aria-label="Debit column" value={debitCol} onChange={(e) => setDebitCol(e.target.value)} />
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Credit column</span>
                <input {...stylex.props(styles.control)} aria-label="Credit column" value={creditCol} onChange={(e) => setCreditCol(e.target.value)} />
              </label>
            </>
          )}
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>Currency column (optional)</span>
            <input {...stylex.props(styles.control)} aria-label="Currency column" value={currencyCol} onChange={(e) => setCurrencyCol(e.target.value)} placeholder={`Default ${accountCurrency}`} />
          </label>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.label)}>Date format (optional)</span>
            <input {...stylex.props(styles.control)} aria-label="Date format" value={dateFormat} onChange={(e) => setDateFormat(e.target.value)} placeholder="yyyy-MM-dd or dd/MM/yyyy" />
          </label>
        </div>

        {previewMut.isError && (
          <div {...stylex.props(styles.errText)} role="alert">
            {(previewMut.error as Error).message}
          </div>
        )}

        {preview && (
          <div data-testid="csv-preview-results">
            <div {...stylex.props(styles.summaryBar)}>
              <Pill tone="positive">{preview.validCount} ready</Pill>
              <Pill tone="warn">{preview.duplicateCount} duplicates</Pill>
              <Pill tone={preview.errorCount > 0 ? "danger" : "default"}>{preview.errorCount} invalid</Pill>
              <span>· {committable.length} selected for commit</span>
            </div>

            <table {...stylex.props(styles.table)}>
              <thead>
                <tr>
                  <th {...stylex.props(styles.th)}>Import</th>
                  <th {...stylex.props(styles.th)}>#</th>
                  <th {...stylex.props(styles.th)}>Date (YYYY-MM-DD)</th>
                  <th {...stylex.props(styles.th)}>Description</th>
                  <th {...stylex.props(styles.th)}>Signed Amount</th>
                  <th {...stylex.props(styles.th)}>Status</th>
                </tr>
              </thead>
              <tbody>
                {editableRows.map((r, idx) => {
                  const signedMinor = parseMajorToSignedMinor(r.signedMajor);
                  return (
                    <tr key={r.rowNumber} data-testid="csv-preview-row">
                      <td {...stylex.props(styles.td)}>
                        <input
                          type="checkbox"
                          aria-label={`Include row ${r.rowNumber}`}
                          checked={r.include}
                          onChange={(e) => updateRow(idx, { include: e.target.checked })}
                        />
                      </td>
                      <td {...stylex.props(styles.td)}>{r.rowNumber}</td>
                      <td {...stylex.props(styles.td)}>
                        <input
                          {...stylex.props(styles.cellInput)}
                          aria-label={`Row ${r.rowNumber} date`}
                          value={r.postedOn}
                          onChange={(e) => updateRow(idx, { postedOn: e.target.value })}
                        />
                      </td>
                      <td {...stylex.props(styles.td)}>
                        <input
                          {...stylex.props(styles.cellInput)}
                          aria-label={`Row ${r.rowNumber} description`}
                          value={r.description}
                          onChange={(e) => updateRow(idx, { description: e.target.value })}
                        />
                      </td>
                      <td {...stylex.props(styles.td)}>
                        <input
                          {...stylex.props(styles.cellInput)}
                          aria-label={`Row ${r.rowNumber} amount`}
                          value={r.signedMajor}
                          onChange={(e) => updateRow(idx, { signedMajor: e.target.value })}
                        />
                        {signedMinor !== null && (
                          <div>{signedMinor < 0 ? "−" : "+"}{fmtMoney(Math.abs(signedMinor), r.currency || accountCurrency)}</div>
                        )}
                      </td>
                      <td {...stylex.props(styles.td)}>
                        {r.status === "ready" && <Pill tone="positive">ready</Pill>}
                        {r.duplicateInDb && <Pill tone="warn">existing duplicate</Pill>}
                        {r.duplicateInFile && <Pill tone="warn">in-file duplicate</Pill>}
                        {r.status === "invalid" && <Pill tone="danger">needs fix</Pill>}
                        {r.errors.length > 0 && (
                          <div {...stylex.props(styles.errText)}>{r.errors.join("; ")}</div>
                        )}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}

        {committedCount !== null && (
          <div {...stylex.props(styles.summaryBar)} data-testid="csv-commit-banner">
            <Pill tone="positive">Imported {committedCount} new transaction(s)</Pill>
          </div>
        )}

        <div {...stylex.props(styles.actions)}>
          <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>
            {committedCount !== null ? "Done" : "Cancel"}
          </button>
          <button
            type="button"
            {...stylex.props(styles.secondary)}
            data-testid="csv-preview-btn"
            disabled={!csv.trim() || !dateCol.trim() || !descriptionCol.trim() || previewMut.isPending}
            onClick={() => previewMut.mutate()}
          >
            {previewMut.isPending ? "Validating…" : "Preview & validate"}
          </button>
          <button
            type="button"
            {...stylex.props(styles.primary)}
            data-testid="csv-commit-btn"
            disabled={committable.length === 0 || commitMut.isPending}
            onClick={() => commitMut.mutate()}
          >
            {commitMut.isPending ? "Importing…" : `Commit ${committable.length} row(s)`}
          </button>
        </div>
      </div>
    </div>
  );
}
