import * as stylex from "@stylexjs/stylex";
import { useRef, useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../../styles/tokens.stylex";
import { Pill } from "../../components/Pill";
import { Check, Documents as DocIcon, External, Search, Shield, X } from "../../components/icons";
import { Loading } from "../../components/states";
import { useFocusTrap } from "../../components/useFocusTrap";
import { ApiError } from "../../services/http";
import type { Document } from "../../services/documents";
import {
  exportDocumentToDrive,
  importDriveFile,
  listDriveFiles,
  type DriveExportResult,
  type DriveFile,
  type DriveImportResult,
} from "../../services/drive";

const CATEGORIES = ["receipt", "invoice", "warranty", "appraisal", "statement", "insurance", "service", "legal", "other"];

/** Issue #27 — Google Drive browse/import (`drive.readonly`) & idempotent export (`drive.file`) modal. */
export function DriveModal(props: {
  token: string | null;
  documents: Document[];
  initialTab?: "import" | "export";
  initialDocumentId?: string;
  onClose: () => void;
}) {
  const { token, documents, onClose } = props;
  const qc = useQueryClient();
  const modalRef = useRef<HTMLDivElement>(null);
  useFocusTrap({ open: true, containerRef: modalRef, onEscape: onClose });

  const [tab, setTab] = useState<"import" | "export">(props.initialTab ?? "import");
  const [query, setQuery] = useState("");
  const [category, setCategory] = useState("legal");
  const [lastImport, setLastImport] = useState<DriveImportResult | null>(null);

  const [docId, setDocId] = useState<string>(props.initialDocumentId ?? documents[0]?.id ?? "");
  const [folder, setFolder] = useState("Kanzen / Household Exports");
  const [forceNewVersion, setForceNewVersion] = useState(false);
  const [lastExport, setLastExport] = useState<DriveExportResult | null>(null);

  const filesQ = useQuery({
    queryKey: ["drive-files", query, token],
    queryFn: () => listDriveFiles(token, query),
    enabled: tab === "import",
    retry: false,
  });

  const importMut = useMutation({
    mutationFn: (file: DriveFile) =>
      importDriveFile({ fileId: file.id, category }, token),
    onSuccess: (res) => {
      setLastImport(res);
      qc.invalidateQueries({ queryKey: ["documents"] });
    },
  });

  const exportMut = useMutation({
    mutationFn: () =>
      exportDocumentToDrive({ documentId: docId, destinationFolder: folder.trim(), forceNewVersion }, token),
    onSuccess: (res) => {
      setLastExport(res);
    },
  });

  const errDetail = (err: unknown): string =>
    err instanceof ApiError ? err.detail : err instanceof Error ? err.message : "Google Drive request failed.";

  return (
    <div
      {...stylex.props(styles.overlay)}
      role="dialog"
      aria-modal="true"
      aria-label="Google Drive import and export"
      onClick={onClose}
    >
      <div
        ref={modalRef}
        tabIndex={-1}
        {...stylex.props(styles.modal)}
        data-testid="drive-modal"
        onClick={(e) => e.stopPropagation()}
      >
        <div {...stylex.props(styles.head)}>
          <div>
            <div {...stylex.props(styles.eyebrow)}>Workspace · Minimized Drive Scopes</div>
            <h2 {...stylex.props(styles.title)}>Google Drive</h2>
          </div>
          <button
            type="button"
            {...stylex.props(styles.closeBtn)}
            aria-label="Close Google Drive modal"
            onClick={onClose}
          >
            <X size={16} />
          </button>
        </div>

        <div {...stylex.props(styles.tabs)} role="tablist" aria-label="Google Drive workflow">
          <button
            type="button"
            role="tab"
            aria-selected={tab === "import"}
            data-testid="drive-tab-import"
            {...stylex.props(styles.tab, tab === "import" && styles.tabOn)}
            onClick={() => setTab("import")}
          >
            Import from Drive
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={tab === "export"}
            data-testid="drive-tab-export"
            {...stylex.props(styles.tab, tab === "export" && styles.tabOn)}
            onClick={() => setTab("export")}
          >
            Export to Drive
          </button>
        </div>

        {tab === "import" ? (
          <div {...stylex.props(styles.body)}>
            <div {...stylex.props(styles.scopeNote)}>
              <Shield size={13} /> Read-only scope <code>drive.readonly</code> — imports store an immutable original in S3 and record Drive revision provenance.
            </div>

            <div {...stylex.props(styles.controlsRow)}>
              <div {...stylex.props(styles.searchWrap)}>
                <Search size={14} />
                <input
                  {...stylex.props(styles.searchInput)}
                  aria-label="Search Google Drive"
                  placeholder="Search authorized Drive files…"
                  value={query}
                  onChange={(e) => setQuery(e.target.value)}
                />
              </div>
              <select
                {...stylex.props(styles.select)}
                aria-label="Import category"
                value={category}
                onChange={(e) => setCategory(e.target.value)}
              >
                {CATEGORIES.map((c) => (
                  <option key={c} value={c}>{c}</option>
                ))}
              </select>
            </div>

            {filesQ.isPending ? (
              <Loading label="Browsing Google Drive…" />
            ) : filesQ.isError ? (
              <div {...stylex.props(styles.errorBox)} role="alert" data-testid="drive-error">
                <div>{errDetail(filesQ.error)}</div>
                <button type="button" {...stylex.props(styles.ghostBtn)} onClick={() => filesQ.refetch()}>
                  Retry
                </button>
              </div>
            ) : (
              <div {...stylex.props(styles.fileList)} data-testid="drive-file-list">
                {filesQ.data.files.length === 0 ? (
                  <div {...stylex.props(styles.empty)}>No matching Google Drive files found.</div>
                ) : (
                  filesQ.data.files.map((f) => (
                    <div key={f.id} {...stylex.props(styles.fileRow)} data-testid="drive-file-row">
                      <span {...stylex.props(styles.fileIcon)}><DocIcon size={15} /></span>
                      <div {...stylex.props(styles.fileMain)}>
                        <div {...stylex.props(styles.fileName)}>{f.name}</div>
                        <div {...stylex.props(styles.fileMeta)}>
                          Rev {f.headRevisionId} · {f.mimeType}
                        </div>
                      </div>
                      <button
                        type="button"
                        {...stylex.props(styles.primaryBtn)}
                        data-testid={`drive-import-${f.id}`}
                        disabled={importMut.isPending}
                        onClick={() => importMut.mutate(f)}
                      >
                        Import
                      </button>
                    </div>
                  ))
                )}
              </div>
            )}

            {importMut.isError && (
              <div {...stylex.props(styles.errorBox)} role="alert" data-testid="drive-import-error">
                {errDetail(importMut.error)}
              </div>
            )}

            {lastImport && (
              <div {...stylex.props(styles.successBox)} data-testid="drive-import-result">
                <div {...stylex.props(styles.successHead)}>
                  <Check size={14} />
                  <span>
                    {lastImport.deduped ? "Already imported (idempotent match)" : "Imported immutable original to S3"}
                  </span>
                  <Pill tone="accent">{lastImport.provenance.driveRevision}</Pill>
                </div>
                <div {...stylex.props(styles.fileMeta)}>
                  {lastImport.document.name} · Account {lastImport.provenance.sourceAccount}
                </div>
              </div>
            )}
          </div>
        ) : (
          <div {...stylex.props(styles.body)}>
            <div {...stylex.props(styles.scopeNote)}>
              <Shield size={13} /> Per-file scope <code>drive.file</code> — Kanzen never requests full write access to your existing Drive folders.
            </div>

            <label {...stylex.props(styles.field)}>
              <span {...stylex.props(styles.fieldLabel)}>Kanzen document</span>
              <select
                {...stylex.props(styles.input)}
                aria-label="Document to export"
                value={docId}
                onChange={(e) => setDocId(e.target.value)}
              >
                {documents.length === 0 && <option value="">No documents available</option>}
                {documents.map((d) => (
                  <option key={d.id} value={d.id}>{d.name}</option>
                ))}
              </select>
            </label>

            <label {...stylex.props(styles.field)}>
              <span {...stylex.props(styles.fieldLabel)}>Destination Drive folder</span>
              <input
                {...stylex.props(styles.input)}
                aria-label="Destination Drive folder"
                placeholder="Folder ID or path"
                value={folder}
                onChange={(e) => setFolder(e.target.value)}
              />
            </label>

            <label {...stylex.props(styles.checkRow)}>
              <input
                type="checkbox"
                checked={forceNewVersion}
                onChange={(e) => setForceNewVersion(e.target.checked)}
              />
              <span>Create a new numbered version (e.g. <code>(v2)</code>) if already exported</span>
            </label>

            <div {...stylex.props(styles.actions)}>
              <button type="button" {...stylex.props(styles.ghostBtn)} onClick={onClose}>
                Close
              </button>
              <button
                type="button"
                {...stylex.props(styles.primaryBtn)}
                data-testid="drive-export-submit"
                disabled={!docId || !folder.trim() || exportMut.isPending}
                onClick={() => exportMut.mutate()}
              >
                {exportMut.isPending ? "Exporting…" : "Export to Drive"}
              </button>
            </div>

            {exportMut.isError && (
              <div {...stylex.props(styles.errorBox)} role="alert" data-testid="drive-export-error">
                <div>{errDetail(exportMut.error)}</div>
                <button
                  type="button"
                  {...stylex.props(styles.ghostBtn)}
                  data-testid="drive-export-retry"
                  onClick={() => exportMut.mutate()}
                >
                  Retry safely
                </button>
              </div>
            )}

            {lastExport && (
              <div {...stylex.props(styles.successBox)} data-testid="drive-export-result">
                <div {...stylex.props(styles.successHead)}>
                  <Check size={14} />
                  <span>
                    {lastExport.deduped
                      ? `Already exported (${lastExport.exportRecord.exportName})`
                      : `Exported ${lastExport.exportRecord.exportName}`}
                  </span>
                  <Pill tone="accent">v{lastExport.exportRecord.versionNo}</Pill>
                </div>
                {lastExport.exportRecord.driveWebUrl && (
                  <a
                    {...stylex.props(styles.link)}
                    href={lastExport.exportRecord.driveWebUrl}
                    target="_blank"
                    rel="noreferrer"
                  >
                    Open in Google Drive <External size={11} />
                  </a>
                )}
              </div>
            )}
          </div>
        )}
      </div>
    </div>
  );
}

const styles = stylex.create({
  overlay: {
    position: "fixed",
    inset: 0,
    backgroundColor: colors.scrim,
    display: "grid",
    placeItems: "center",
    zIndex: 70,
    padding: "24px",
  },
  modal: {
    width: "min(620px, 94vw)",
    maxHeight: "86vh",
    overflowY: "auto",
    backgroundColor: colors.bgElev,
    borderRadius: radius.lg,
    border: `1px solid ${colors.line}`,
    boxShadow: colors.shadowPop,
    display: "flex",
    flexDirection: "column",
  },
  head: {
    display: "flex",
    alignItems: "flex-start",
    justifyContent: "space-between",
    padding: "18px 22px 12px",
  },
  eyebrow: {
    fontSize: "10.5px",
    letterSpacing: "0.08em",
    textTransform: "uppercase",
    color: colors.ink3,
    fontWeight: 600,
  },
  title: {
    fontSize: "20px",
    fontWeight: 600,
    color: colors.ink,
    margin: "4px 0 0",
  },
  closeBtn: {
    width: "30px",
    height: "30px",
    display: "grid",
    placeItems: "center",
    border: 0,
    borderRadius: radius.sm,
    backgroundColor: "transparent",
    color: colors.ink3,
    cursor: "pointer",
  },
  tabs: {
    display: "flex",
    gap: "4px",
    padding: "0 22px",
    borderBottom: `1px solid ${colors.line}`,
  },
  tab: {
    padding: "9px 14px",
    border: 0,
    borderBottom: "2px solid transparent",
    marginBottom: "-1px",
    backgroundColor: "transparent",
    color: colors.ink3,
    fontSize: "13px",
    fontFamily: "inherit",
    cursor: "pointer",
  },
  tabOn: {
    color: colors.ink,
    borderBottomColor: colors.accent,
    fontWeight: 600,
  },
  body: {
    padding: "18px 22px 22px",
    display: "flex",
    flexDirection: "column",
    gap: "14px",
  },
  scopeNote: {
    display: "flex",
    alignItems: "center",
    gap: "8px",
    fontSize: "12px",
    color: colors.ink3,
    padding: "8px 12px",
    borderRadius: radius.sm,
    backgroundColor: colors.bgSunken,
    lineHeight: 1.4,
  },
  controlsRow: {
    display: "flex",
    gap: "8px",
    alignItems: "center",
  },
  searchWrap: {
    flex: 1,
    display: "flex",
    alignItems: "center",
    gap: "8px",
    padding: "0 10px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink3,
  },
  searchInput: {
    flex: 1,
    height: "34px",
    border: 0,
    backgroundColor: "transparent",
    color: colors.ink,
    fontSize: "13px",
    outline: "none",
  },
  select: {
    height: "36px",
    padding: "0 10px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "13px",
    textTransform: "capitalize",
  },
  fileList: {
    border: `1px solid ${colors.line}`,
    borderRadius: radius.md,
    maxHeight: "260px",
    overflowY: "auto",
  },
  fileRow: {
    display: "flex",
    alignItems: "center",
    gap: "10px",
    padding: "10px 12px",
    borderBottom: `1px solid ${colors.line}`,
  },
  fileIcon: {
    color: colors.ink3,
    display: "inline-flex",
  },
  fileMain: {
    flex: 1,
    minWidth: 0,
  },
  fileName: {
    fontSize: "13px",
    fontWeight: 500,
    color: colors.ink,
    overflow: "hidden",
    textOverflow: "ellipsis",
    whiteSpace: "nowrap",
  },
  fileMeta: {
    fontSize: "11.5px",
    color: colors.ink3,
    marginTop: "2px",
  },
  empty: {
    padding: "24px",
    textAlign: "center",
    fontSize: "13px",
    color: colors.ink3,
  },
  field: {
    display: "flex",
    flexDirection: "column",
    gap: "5px",
  },
  fieldLabel: {
    fontSize: "12px",
    color: colors.ink3,
  },
  input: {
    padding: "8px 10px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "13px",
    width: "100%",
    boxSizing: "border-box",
  },
  checkRow: {
    display: "flex",
    alignItems: "center",
    gap: "8px",
    fontSize: "12.5px",
    color: colors.ink2,
  },
  actions: {
    display: "flex",
    justifyContent: "flex-end",
    gap: "8px",
    marginTop: "4px",
  },
  primaryBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "6px",
    padding: "7px 13px",
    borderRadius: radius.sm,
    border: 0,
    backgroundColor: colors.accent,
    color: colors.accentInk,
    fontSize: "12.5px",
    fontWeight: 500,
    fontFamily: "inherit",
    cursor: "pointer",
    ":disabled": { opacity: 0.5, cursor: "not-allowed" },
  },
  ghostBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "5px",
    padding: "7px 12px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink2,
    fontSize: "12.5px",
    fontFamily: "inherit",
    cursor: "pointer",
  },
  errorBox: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    gap: "10px",
    padding: "10px 12px",
    borderRadius: radius.sm,
    backgroundColor: colors.dangerSoft,
    color: colors.danger,
    fontSize: "12.5px",
  },
  successBox: {
    padding: "10px 12px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgSunken,
    display: "flex",
    flexDirection: "column",
    gap: "4px",
  },
  successHead: {
    display: "flex",
    alignItems: "center",
    gap: "8px",
    fontSize: "13px",
    fontWeight: 600,
    color: colors.ink,
  },
  link: {
    display: "inline-flex",
    alignItems: "center",
    gap: "4px",
    fontSize: "12px",
    color: colors.accent,
    textDecoration: "underline",
  },
});
