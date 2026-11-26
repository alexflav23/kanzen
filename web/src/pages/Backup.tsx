import * as stylex from "@stylexjs/stylex";
import { useRef, useState } from "react";
import { useMutation } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { Card, CardHeader, CardTitle } from "../components/Card";
import { Pill } from "../components/Pill";
import { ErrorState } from "../components/states";
import { useAuth } from "../state/AuthContext";
import {
  ArchiveSchema,
  restoreDryRun,
  restoreFull,
  runExport,
  validateArchive,
  type Archive,
  type ExportResult,
  type RestoreResult,
  type ValidateResult,
} from "../services/backup";

const styles = stylex.create({
  header: { marginBottom: "20px" },
  eyebrow: { fontSize: "11px", letterSpacing: "0.08em", textTransform: "uppercase", color: colors.ink3, marginBottom: "8px", fontWeight: 600 },
  title: { fontSize: "30px", fontWeight: 600, letterSpacing: "-0.02em", color: colors.ink },
  desc: { color: colors.ink3, marginTop: "6px", fontSize: "14px", maxWidth: "680px" },
  controlsRow: { display: "flex", gap: "12px", flexWrap: "wrap", alignItems: "center", padding: "14px 18px 4px" },
  input: {
    padding: "8px 12px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bg,
    color: colors.ink,
    fontSize: "13px",
    minWidth: "260px",
  },
  checkboxLabel: { display: "inline-flex", alignItems: "center", gap: "7px", fontSize: "13px", color: colors.ink2, cursor: "pointer" },
  actions: { display: "flex", gap: "10px", flexWrap: "wrap", alignItems: "center" },
  btn: { padding: "9px 16px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, cursor: "pointer", fontSize: "13.5px", color: colors.ink },
  primary: { backgroundColor: colors.accent, color: colors.accentInk, borderColor: colors.accent },
  dangerBtn: { backgroundColor: colors.dangerSoft, color: colors.danger, borderColor: colors.danger },
  hiddenInput: { display: "none" },
  table: { width: "100%", borderCollapse: "collapse" },
  td: { padding: "10px 16px", borderBottom: `1px solid ${colors.line}`, fontSize: "13.5px" },
  tdR: { textAlign: "right", fontVariantNumeric: "tabular-nums", fontWeight: 500 },
  note: { padding: "14px 18px", fontSize: "13px", color: colors.ink3 },
  err: { padding: "10px 18px", fontSize: "13px", color: colors.danger },
  gap: { height: "20px" },
  confirmBox: {
    margin: "0 18px 16px",
    padding: "14px 16px",
    borderRadius: radius.md,
    border: `1px solid ${colors.warn}`,
    backgroundColor: colors.warnSoft,
    display: "flex",
    flexWrap: "wrap",
    gap: "10px",
    alignItems: "center",
  },
  confirmText: { fontSize: "13px", color: colors.ink, flex: "1 1 260px" },
});

function fmtBytes(bytes: number | null | undefined): string {
  if (!bytes || bytes <= 0) return "0 B";
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

/** F30 / #6 — Complete tenant-scoped backup, AES-256-GCM encryption, S3 blob bundling, checksum validation,
  * dry-run preview, and guarded idempotent restore. Principal-only. */
export function Backup() {
  const { token } = useAuth();
  const [archive, setArchive] = useState<Archive | null>(null);
  const [passphrase, setPassphrase] = useState("");
  const [includeBlobs, setIncludeBlobs] = useState(true);
  const [importError, setImportError] = useState<string | null>(null);
  const [confirmOpen, setConfirmOpen] = useState(false);
  const [confirmWord, setConfirmWord] = useState("");
  const fileRef = useRef<HTMLInputElement>(null);

  const cleanPassphrase = passphrase.trim() || undefined;

  const exp = useMutation<ExportResult>({
    mutationFn: () =>
      runExport(
        token,
        cleanPassphrase || !includeBlobs ? { passphrase: cleanPassphrase, includeBlobs } : undefined,
      ),
    onSuccess: (r) => {
      setArchive(r.archive);
      setImportError(null);
    },
  });
  const val = useMutation<ValidateResult>({
    mutationFn: () => validateArchive(token, archive!, cleanPassphrase),
  });
  const dry = useMutation<RestoreResult>({
    mutationFn: () => restoreDryRun(token, archive!, cleanPassphrase),
  });
  const full = useMutation<RestoreResult>({
    mutationFn: () => restoreFull(token, archive!, cleanPassphrase),
    onSuccess: () => {
      setConfirmOpen(false);
      setConfirmWord("");
    },
  });

  const activeManifest = archive?.manifest ?? exp.data?.manifest;
  const counts = activeManifest ? Object.entries(activeManifest.object_counts) : [];
  const checksums = activeManifest ? Object.keys(activeManifest.section_checksums).length : 0;
  const isEncrypted = Boolean(activeManifest?.encrypted || archive?.encrypted);

  const downloadArchive = () => {
    if (!archive) return;
    const blob = new Blob([JSON.stringify(archive, null, 2)], { type: "application/json" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = `kanzen-backup-${new Date().toISOString().slice(0, 10)}.json`;
    a.click();
    URL.revokeObjectURL(url);
  };

  const onImportFile = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file) return;
    try {
      const text = await file.text();
      const parsed = ArchiveSchema.parse(JSON.parse(text));
      setArchive(parsed);
      setImportError(null);
    } catch {
      setImportError("Invalid backup file — expected a Kanzen archive JSON manifest.");
    } finally {
      e.target.value = "";
    }
  };

  return (
    <div>
      <header {...stylex.props(styles.header)}>
        <div {...stylex.props(styles.eyebrow)}>Finance &amp; System · Backup</div>
        <h1 {...stylex.props(styles.title)}>Backup &amp; restore</h1>
        <div {...stylex.props(styles.desc)}>
          Take the entire workspace — relational domain tables and S3 source-document blobs — as a verifiable, AES-256-GCM encrypted archive restorable into a clean install.
        </div>
      </header>

      <Card>
        <CardHeader>
          <CardTitle>Full export &amp; archive</CardTitle>
          {activeManifest && (
            <Pill tone={isEncrypted ? "positive" : "default"}>
              {isEncrypted ? "AES-256-GCM encrypted" : "Signed manifest"}
            </Pill>
          )}
        </CardHeader>

        <div {...stylex.props(styles.controlsRow)}>
          <input
            type="password"
            {...stylex.props(styles.input)}
            aria-label="Encryption passphrase"
            data-testid="backup-passphrase"
            placeholder="Encryption passphrase (AES-256-GCM, optional)"
            value={passphrase}
            onChange={(e) => setPassphrase(e.target.value)}
            autoComplete="new-password"
          />
          <label {...stylex.props(styles.checkboxLabel)}>
            <input
              type="checkbox"
              checked={includeBlobs}
              onChange={(e) => setIncludeBlobs(e.target.checked)}
              data-testid="backup-include-blobs"
            />
            <span>Include S3 document blobs</span>
          </label>
        </div>

        <div {...stylex.props(styles.note, styles.actions)}>
          <button type="button" {...stylex.props(styles.btn, styles.primary)} onClick={() => exp.mutate()} disabled={exp.isPending} data-testid="run-export">
            {exp.isPending ? "Exporting…" : "Run full export"}
          </button>
          <button type="button" {...stylex.props(styles.btn)} onClick={() => fileRef.current?.click()} data-testid="import-archive-btn">
            Load archive file
          </button>
          <input
            ref={fileRef}
            type="file"
            accept=".json,application/json"
            {...stylex.props(styles.hiddenInput)}
            onChange={(e) => void onImportFile(e)}
            aria-label="Import archive file"
            data-testid="import-archive-input"
          />
          {archive && (
            <button type="button" {...stylex.props(styles.btn)} onClick={downloadArchive} data-testid="download-archive">
              Download archive
            </button>
          )}
          {archive && (
            <button type="button" {...stylex.props(styles.btn)} onClick={() => val.mutate()} disabled={val.isPending} data-testid="validate">
              Validate
            </button>
          )}
          {archive && (
            <button type="button" {...stylex.props(styles.btn)} onClick={() => dry.mutate()} disabled={dry.isPending} data-testid="dry-run">
              Restore (dry-run)
            </button>
          )}
          {archive && (
            <button
              type="button"
              {...stylex.props(styles.btn, styles.dangerBtn)}
              onClick={() => setConfirmOpen((o) => !o)}
              data-testid="full-restore-open"
            >
              Apply restore…
            </button>
          )}
        </div>

        {confirmOpen && archive && (
          <div {...stylex.props(styles.confirmBox)} data-testid="full-restore-box">
            <span {...stylex.props(styles.confirmText)}>
              Idempotently replays missing rows and document blobs in dependency order for this workspace. Type <strong>RESTORE</strong> to confirm:
            </span>
            <input
              type="text"
              {...stylex.props(styles.input)}
              aria-label="Confirm restore"
              placeholder="RESTORE"
              value={confirmWord}
              onChange={(e) => setConfirmWord(e.target.value)}
              data-testid="full-restore-word"
            />
            <button
              type="button"
              {...stylex.props(styles.btn, styles.primary)}
              disabled={confirmWord !== "RESTORE" || full.isPending}
              onClick={() => full.mutate()}
              data-testid="full-restore-confirm"
            >
              {full.isPending ? "Restoring…" : "Confirm restore"}
            </button>
          </div>
        )}

        {importError && <div {...stylex.props(styles.err)} role="alert">{importError}</div>}
        {exp.isError && <ErrorState error={exp.error} />}
        {full.isError && <ErrorState error={full.error} />}

        {activeManifest && (
          <div data-testid="export-result">
            <div {...stylex.props(styles.note)}>
              Manifest v{activeManifest.export_version} · schema {activeManifest.schema_version} · {checksums} section checksums
              {activeManifest.blob_count != null && ` · ${activeManifest.blob_count} S3 blob(s) (${fmtBytes(activeManifest.blob_bytes)})`}
            </div>
            <table {...stylex.props(styles.table)} data-testid="manifest-counts">
              <tbody>
                {counts.map(([section, n]) => (
                  <tr key={section}>
                    <td {...stylex.props(styles.td)}>{section}</td>
                    <td {...stylex.props(styles.td, styles.tdR)}>{n}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Card>

      {val.data && (
        <>
          <div {...stylex.props(styles.gap)} />
          <Card>
            <CardHeader><CardTitle>Validation</CardTitle>{val.data.valid ? <Pill>valid</Pill> : <Pill tone="danger">invalid</Pill>}</CardHeader>
            <div {...stylex.props(styles.note)} data-testid="validate-result">
              {val.data.valid ? "All section & blob checksums verified; schema and tenant compatible." : ""}
            </div>
            {val.data.errors.map((e) => <div key={e} {...stylex.props(styles.err)}>{e}</div>)}
          </Card>
        </>
      )}

      {dry.data && (
        <>
          <div {...stylex.props(styles.gap)} />
          <Card>
            <CardHeader><CardTitle>Restore dry-run</CardTitle><Pill tone="warn">nothing written</Pill></CardHeader>
            {dry.data.wouldRestoreBlobs != null && (
              <div {...stylex.props(styles.note)}>Document blobs in plan: {dry.data.wouldRestoreBlobs}</div>
            )}
            <table {...stylex.props(styles.table)} data-testid="dryrun-result">
              <tbody>
                {Object.entries(dry.data.wouldApply).map(([section, n]) => (
                  <tr key={section}><td {...stylex.props(styles.td)}>{section}</td><td {...stylex.props(styles.td, styles.tdR)}>{n} rows</td></tr>
                ))}
              </tbody>
            </table>
          </Card>
        </>
      )}

      {full.data && (
        <>
          <div {...stylex.props(styles.gap)} />
          <Card>
            <CardHeader><CardTitle>Restore applied</CardTitle><Pill tone="positive">completed</Pill></CardHeader>
            {full.data.blobsRestored != null && (
              <div {...stylex.props(styles.note)}>Document blobs restored: {full.data.blobsRestored}</div>
            )}
            <table {...stylex.props(styles.table)} data-testid="restore-applied">
              <tbody>
                {Object.entries(full.data.applied).map(([section, n]) => (
                  <tr key={section}><td {...stylex.props(styles.td)}>{section}</td><td {...stylex.props(styles.td, styles.tdR)}>{n} rows inserted</td></tr>
                ))}
              </tbody>
            </table>
          </Card>
        </>
      )}
    </div>
  );
}
