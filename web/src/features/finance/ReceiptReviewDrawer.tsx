import * as stylex from "@stylexjs/stylex";
import { useEffect, useState } from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Pill } from "../../components/Pill";
import { fmtMoney } from "../../data/money";
import {
  postReceiptExpense,
  reparseReceipt,
  updateReceipt,
  uploadReceipt,
  type PatchLineReq,
  type ReceiptDetail,
} from "../../services/receipts";

const styles = stylex.create({
  overlay: { position: "fixed", inset: 0, backgroundColor: "rgba(0,0,0,0.45)", display: "flex", justifyContent: "flex-end", zIndex: 60 },
  modalCenter: { position: "fixed", inset: 0, backgroundColor: "rgba(0,0,0,0.45)", display: "grid", placeItems: "center", zIndex: 60 },
  uploadModal: { width: "440px", maxWidth: "92vw", backgroundColor: colors.bgElev, borderRadius: radius.lg, border: `1px solid ${colors.line}`, padding: "24px" },
  drawer: { width: "580px", maxWidth: "95vw", height: "100%", overflowY: "auto", backgroundColor: colors.bgElev, borderLeft: `1px solid ${colors.line}`, padding: "24px", boxSizing: "border-box" },
  headRow: { display: "flex", alignItems: "center", justifyContent: "space-between", gap: "12px", marginBottom: "12px" },
  title: { fontSize: "18px", fontWeight: 600, color: colors.ink },
  sub: { fontSize: "12.5px", color: colors.ink3, marginBottom: "16px" },
  section: { padding: "14px", borderRadius: radius.md, backgroundColor: colors.bgSunken, marginBottom: "16px" },
  sectionTitle: { fontSize: "11px", fontWeight: 600, letterSpacing: "0.06em", textTransform: "uppercase", color: colors.ink3, marginBottom: "8px" },
  grid2: { display: "grid", gridTemplateColumns: "1fr 1fr", gap: "10px" },
  field: { display: "block", marginBottom: "12px" },
  labelRow: { display: "flex", alignItems: "center", gap: "6px", fontSize: "12px", color: colors.ink3, marginBottom: "5px" },
  control: { width: "100%", padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13px", boxSizing: "border-box" },
  lineRow: { display: "grid", gridTemplateColumns: "2fr 1fr 1fr auto", gap: "8px", alignItems: "center", marginBottom: "8px" },
  runRow: { display: "flex", alignItems: "center", justifyContent: "space-between", gap: "8px", padding: "6px 0", borderBottom: `1px solid ${colors.line}`, fontSize: "12.5px" },
  checkRow: { display: "flex", alignItems: "center", gap: "8px", fontSize: "13px", color: colors.ink2, marginBottom: "8px" },
  actions: { display: "flex", flexWrap: "wrap", justifyContent: "flex-end", gap: "8px", marginTop: "14px" },
  ghost: { padding: "7px 12px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "13px" },
  secondary: { padding: "7px 12px", borderRadius: radius.sm, border: `1px solid ${colors.accent}`, backgroundColor: colors.accentSoft, color: colors.accent, cursor: "pointer", fontSize: "13px", fontWeight: 500 },
  primary: { padding: "7px 14px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "13px", fontWeight: 500 },
  link: { color: colors.accent, fontSize: "12.5px", textDecoration: "underline" },
  errText: { color: colors.danger, fontSize: "12.5px", marginTop: "8px" },
});

const CURRENCIES = ["GBP", "SGD", "USD", "EUR", "CHF"];

function minorToMajorStr(m: number | null | undefined): string {
  return m != null ? (m / 100).toFixed(2) : "";
}

function majorStrToMinor(s: string): number | null {
  const trimmed = s.trim();
  if (!trimmed) return null;
  const n = Number(trimmed);
  if (!Number.isFinite(n)) return null;
  return Math.round(n * 100);
}

export function UploadReceiptModal({
  token,
  onUploaded,
  onClose,
}: {
  token: string | null;
  onUploaded: (detail: ReceiptDetail) => void;
  onClose: () => void;
}) {
  const qc = useQueryClient();
  const [fileName, setFileName] = useState("");
  const [contentType, setContentType] = useState("application/pdf");
  const [contentBase64, setContentBase64] = useState("");

  const handleFile = (file: File | undefined) => {
    if (!file) return;
    setFileName(file.name);
    setContentType(file.type || "application/octet-stream");
    const reader = new FileReader();
    reader.onload = () => {
      const dataUrl = typeof reader.result === "string" ? reader.result : "";
      const comma = dataUrl.indexOf(",");
      setContentBase64(comma >= 0 ? dataUrl.slice(comma + 1) : dataUrl);
    };
    reader.readAsDataURL(file);
  };

  const uploadMut = useMutation({
    mutationFn: () =>
      uploadReceipt(token, {
        name: fileName,
        contentType,
        contentBase64,
      }),
    onSuccess: (detail) => {
      qc.invalidateQueries({ queryKey: ["receipts"] });
      onUploaded(detail);
    },
  });

  return (
    <div {...stylex.props(styles.modalCenter)} role="dialog" aria-modal="true" onClick={onClose}>
      <form
        {...stylex.props(styles.uploadModal)}
        data-testid="upload-receipt-modal"
        onClick={(e) => e.stopPropagation()}
        onSubmit={(e) => {
          e.preventDefault();
          if (fileName && contentBase64) uploadMut.mutate();
        }}
      >
        <div {...stylex.props(styles.title)}>Upload receipt for OCR</div>
        <div {...stylex.props(styles.sub)}>
          Stores the write-once original in the evidence vault and runs versioned OCR extraction for human review.
        </div>
        <label {...stylex.props(styles.field)}>
          <span {...stylex.props(styles.labelRow)}>Receipt image or PDF</span>
          <input
            type="file"
            accept="image/*,application/pdf"
            aria-label="Receipt file"
            onChange={(e) => handleFile(e.target.files?.[0])}
          />
        </label>
        {uploadMut.isError && (
          <div {...stylex.props(styles.errText)} role="alert">
            {(uploadMut.error as Error).message}
          </div>
        )}
        <div {...stylex.props(styles.actions)}>
          <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>
            Cancel
          </button>
          <button
            type="submit"
            {...stylex.props(styles.primary)}
            disabled={!fileName || !contentBase64 || uploadMut.isPending}
          >
            {uploadMut.isPending ? "Extracting…" : "Upload & extract"}
          </button>
        </div>
      </form>
    </div>
  );
}

type LineDraft = {
  description: string;
  majorAmount: string;
  category: string;
};

export function ReceiptReviewDrawer({
  token,
  detail,
  onClose,
}: {
  token: string | null;
  detail: ReceiptDetail;
  onClose: () => void;
}) {
  const qc = useQueryClient();
  const r = detail.receipt;
  const lowSet = new Set(detail.lowConfidenceFields ?? []);
  const parseRuns = detail.parseRuns ?? [];

  const [merchant, setMerchant] = useState(r.merchant ?? "");
  const [receiptDate, setReceiptDate] = useState(r.receiptDate ?? "");
  const [totalMajor, setTotalMajor] = useState(minorToMajorStr(r.totalMinor));
  const [taxMajor, setTaxMajor] = useState(minorToMajorStr(r.taxMinor));
  const [currency, setCurrency] = useState(r.currency ?? "GBP");
  const [category, setCategory] = useState(r.category ?? detail.lines[0]?.confirmedCategory ?? detail.lines[0]?.suggestedCategory ?? "");
  const [lines, setLines] = useState<LineDraft[]>(() =>
    detail.lines.map((l) => ({
      description: l.description ?? "",
      majorAmount: minorToMajorStr(l.totalMinor),
      category: l.confirmedCategory ?? l.suggestedCategory ?? "",
    })),
  );
  const [deductible, setDeductible] = useState(false);
  const [vatReclaimable, setVatReclaimable] = useState((r.taxMinor ?? 0) > 0);
  const [postedExpenseId, setPostedExpenseId] = useState<string | null>(r.postedExpenseId ?? null);

  useEffect(() => {
    setMerchant(r.merchant ?? "");
    setReceiptDate(r.receiptDate ?? "");
    setTotalMajor(minorToMajorStr(r.totalMinor));
    setTaxMajor(minorToMajorStr(r.taxMinor));
    setCurrency(r.currency ?? "GBP");
    setCategory(r.category ?? detail.lines[0]?.confirmedCategory ?? detail.lines[0]?.suggestedCategory ?? "");
    setLines(
      detail.lines.map((l) => ({
        description: l.description ?? "",
        majorAmount: minorToMajorStr(l.totalMinor),
        category: l.confirmedCategory ?? l.suggestedCategory ?? "",
      })),
    );
    setPostedExpenseId(r.postedExpenseId ?? null);
  }, [detail, r]);

  const invalidateAll = () => {
    qc.invalidateQueries({ queryKey: ["receipts"] });
    qc.invalidateQueries({ queryKey: ["receipt", token, r.id] });
    qc.invalidateQueries({ queryKey: ["expenses"] });
  };

  const saveMut = useMutation({
    mutationFn: () => {
      const lineItems: PatchLineReq[] = lines
        .filter((l) => l.description.trim().length > 0)
        .map((l) => ({
          description: l.description.trim(),
          totalMinor: majorStrToMinor(l.majorAmount),
          currency,
          category: l.category.trim() || category.trim() || null,
        }));
      return updateReceipt(token, r.id, {
        merchant: merchant.trim() || null,
        receiptDate: receiptDate.trim() || null,
        totalMinor: majorStrToMinor(totalMajor),
        taxMinor: majorStrToMinor(taxMajor),
        currency,
        category: category.trim() || null,
        lineItems,
      });
    },
    onSuccess: invalidateAll,
  });

  const reparseMut = useMutation({
    mutationFn: () => reparseReceipt(token, r.id),
    onSuccess: invalidateAll,
  });

  const postMut = useMutation({
    mutationFn: async () => {
      if (saveMut.isIdle || !r.postedExpenseId) {
        const lineItems: PatchLineReq[] = lines
          .filter((l) => l.description.trim().length > 0)
          .map((l) => ({
            description: l.description.trim(),
            totalMinor: majorStrToMinor(l.majorAmount),
            currency,
            category: l.category.trim() || category.trim() || null,
          }));
        await updateReceipt(token, r.id, {
          merchant: merchant.trim() || null,
          receiptDate: receiptDate.trim() || null,
          totalMinor: majorStrToMinor(totalMajor),
          taxMinor: majorStrToMinor(taxMajor),
          currency,
          category: category.trim() || null,
          lineItems,
        });
      }
      return postReceiptExpense(token, r.id, {
        deductible,
        vatReclaimable,
        description: category.trim() || null,
      });
    },
    onSuccess: (res) => {
      setPostedExpenseId(res.expenseId);
      invalidateAll();
    },
  });

  const totalMinorVal = majorStrToMinor(totalMajor);

  return (
    <div {...stylex.props(styles.overlay)} role="dialog" aria-modal="true" onClick={onClose}>
      <div {...stylex.props(styles.drawer)} data-testid="receipt-review-drawer" onClick={(e) => e.stopPropagation()}>
        <div {...stylex.props(styles.headRow)}>
          <div {...stylex.props(styles.title)}>Review receipt · {r.merchant ?? "Unconfirmed"}</div>
          <Pill tone={r.status === "confirmed" ? "positive" : r.status === "needs_review" ? "warn" : "default"}>
            {r.status.replace("_", " ")}
          </Pill>
        </div>
        <div {...stylex.props(styles.sub)}>
          Verify OCR-extracted fields before posting to Expenses. Confirmed merchant categories train your household hints.
        </div>

        {detail.document && (
          <div {...stylex.props(styles.section)} data-testid="receipt-source-doc">
            <div {...stylex.props(styles.sectionTitle)}>Source document</div>
            <div {...stylex.props(styles.headRow)}>
              <span>{detail.document.name}</span>
              {detail.document.immutable && <Pill>write-once original</Pill>}
              {detail.document.downloadUrl && (
                <a href={detail.document.downloadUrl} target="_blank" rel="noreferrer" {...stylex.props(styles.link)}>
                  Open original
                </a>
              )}
            </div>
          </div>
        )}

        <div {...stylex.props(styles.grid2)}>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.labelRow)}>
              Merchant {lowSet.has("merchant") && <Pill tone="warn">low confidence</Pill>}
            </span>
            <input
              {...stylex.props(styles.control)}
              aria-label="Receipt merchant"
              value={merchant}
              onChange={(e) => setMerchant(e.target.value)}
            />
          </label>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.labelRow)}>
              Receipt date {lowSet.has("receiptDate") && <Pill tone="warn">low confidence</Pill>}
            </span>
            <input
              {...stylex.props(styles.control)}
              type="date"
              aria-label="Receipt date"
              value={receiptDate}
              onChange={(e) => setReceiptDate(e.target.value)}
            />
          </label>
        </div>

        <div {...stylex.props(styles.grid2)}>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.labelRow)}>
              Total {lowSet.has("totalMinor") && <Pill tone="warn">low confidence</Pill>}
            </span>
            <input
              {...stylex.props(styles.control)}
              aria-label="Receipt total"
              inputMode="decimal"
              value={totalMajor}
              onChange={(e) => setTotalMajor(e.target.value)}
            />
          </label>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.labelRow)}>
              Tax / VAT {lowSet.has("taxMinor") && <Pill tone="warn">low confidence</Pill>}
            </span>
            <input
              {...stylex.props(styles.control)}
              aria-label="Receipt tax"
              inputMode="decimal"
              value={taxMajor}
              onChange={(e) => setTaxMajor(e.target.value)}
            />
          </label>
        </div>

        <div {...stylex.props(styles.grid2)}>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.labelRow)}>
              Currency {lowSet.has("currency") && <Pill tone="warn">low confidence</Pill>}
            </span>
            <select
              {...stylex.props(styles.control)}
              aria-label="Receipt currency"
              value={currency}
              onChange={(e) => setCurrency(e.target.value)}
            >
              {CURRENCIES.map((c) => (
                <option key={c} value={c}>{c}</option>
              ))}
            </select>
          </label>
          <label {...stylex.props(styles.field)}>
            <span {...stylex.props(styles.labelRow)}>
              Category {lowSet.has("category") && <Pill tone="warn">low confidence</Pill>}
            </span>
            <input
              {...stylex.props(styles.control)}
              aria-label="Receipt category"
              value={category}
              onChange={(e) => setCategory(e.target.value)}
              placeholder="e.g. Groceries, Utilities, Travel"
            />
          </label>
        </div>

        <div {...stylex.props(styles.section)}>
          <div {...stylex.props(styles.headRow)}>
            <div {...stylex.props(styles.sectionTitle)}>Line items ({lines.length})</div>
            <button
              type="button"
              {...stylex.props(styles.ghost)}
              onClick={() => setLines((prev) => [...prev, { description: "", majorAmount: "", category }])}
            >
              + Add line
            </button>
          </div>
          {lines.map((line, i) => (
            <div key={i} {...stylex.props(styles.lineRow)} data-testid="drawer-line-row">
              <input
                {...stylex.props(styles.control)}
                aria-label={`Line ${i + 1} description`}
                value={line.description}
                placeholder="Item description"
                onChange={(e) =>
                  setLines((prev) => prev.map((x, idx) => (idx === i ? { ...x, description: e.target.value } : x)))
                }
              />
              <input
                {...stylex.props(styles.control)}
                aria-label={`Line ${i + 1} amount`}
                value={line.majorAmount}
                placeholder="0.00"
                onChange={(e) =>
                  setLines((prev) => prev.map((x, idx) => (idx === i ? { ...x, majorAmount: e.target.value } : x)))
                }
              />
              <input
                {...stylex.props(styles.control)}
                aria-label={`Line ${i + 1} category`}
                value={line.category}
                placeholder="Category"
                onChange={(e) =>
                  setLines((prev) => prev.map((x, idx) => (idx === i ? { ...x, category: e.target.value } : x)))
                }
              />
              <button
                type="button"
                {...stylex.props(styles.ghost)}
                aria-label={`Remove line ${i + 1}`}
                onClick={() => setLines((prev) => prev.filter((_, idx) => idx !== i))}
              >
                ×
              </button>
            </div>
          ))}
        </div>

        {parseRuns.length > 0 && (
          <div {...stylex.props(styles.section)} data-testid="parse-run-history">
            <div {...stylex.props(styles.sectionTitle)}>OCR parse-run history</div>
            {parseRuns.map((pr) => (
              <div key={pr.id} {...stylex.props(styles.runRow)} data-testid="parse-run-row">
                <span>
                  Run #{pr.runNumber} · {pr.modelVersion} ({Math.round(pr.overallConfidence * 100)}% confidence)
                </span>
                {pr.supersededByRunId ? (
                  <Pill tone="default">superseded</Pill>
                ) : (
                  <Pill tone="accent">active</Pill>
                )}
              </div>
            ))}
          </div>
        )}

        <div {...stylex.props(styles.section)}>
          <div {...stylex.props(styles.sectionTitle)}>Expense posting</div>
          <label {...stylex.props(styles.checkRow)}>
            <input type="checkbox" checked={deductible} onChange={(e) => setDeductible(e.target.checked)} />
            <span>Tax-deductible</span>
          </label>
          <label {...stylex.props(styles.checkRow)}>
            <input type="checkbox" checked={vatReclaimable} onChange={(e) => setVatReclaimable(e.target.checked)} />
            <span>VAT reclaimable</span>
          </label>
          {postedExpenseId && (
            <div data-testid="posted-expense-badge">
              <Pill tone="positive">
                Posted to Expense {totalMinorVal != null ? `(${fmtMoney(totalMinorVal, currency)})` : ""}
              </Pill>
            </div>
          )}
        </div>

        {(saveMut.isError || reparseMut.isError || postMut.isError) && (
          <div {...stylex.props(styles.errText)} role="alert">
            {((saveMut.error ?? reparseMut.error ?? postMut.error) as Error).message}
          </div>
        )}

        <div {...stylex.props(styles.actions)}>
          <button type="button" {...stylex.props(styles.ghost)} onClick={onClose}>
            Close
          </button>
          {detail.document && (
            <button
              type="button"
              {...stylex.props(styles.ghost)}
              data-testid="reparse-receipt-btn"
              disabled={reparseMut.isPending}
              onClick={() => reparseMut.mutate()}
            >
              {reparseMut.isPending ? "Re-parsing…" : "Re-parse OCR"}
            </button>
          )}
          <button
            type="button"
            {...stylex.props(styles.secondary)}
            data-testid="save-receipt-btn"
            disabled={saveMut.isPending}
            onClick={() => saveMut.mutate()}
          >
            {saveMut.isPending ? "Saving…" : "Save review"}
          </button>
          <button
            type="button"
            {...stylex.props(styles.primary)}
            data-testid="post-expense-btn"
            disabled={totalMinorVal === null || totalMinorVal <= 0 || postMut.isPending}
            onClick={() => postMut.mutate()}
          >
            {postMut.isPending ? "Posting…" : postedExpenseId ? "Posted (verify)" : "Accept & post to Expense"}
          </button>
        </div>
      </div>
    </div>
  );
}
