import * as stylex from "@stylexjs/stylex";
import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { Card, CardHeader, CardTitle } from "../components/Card";
import { Pill } from "../components/Pill";
import { fmtMoney } from "../data/money";
import { useAuth } from "../state/AuthContext";
import { Loading, EmptyState, ErrorState } from "../components/states";
import * as wealthApi from "../services/wealth";
import { listAccounts, type Account } from "../services/wealth";
import { accountRegister } from "../services/ledger";
import { ConvertedBreakdownBar, DisplayCurrencyPicker } from "../features/wealth/DisplayCurrencyPicker";

const TYPE_ORDER = ["asset", "liability", "equity", "income", "expense"];

const styles = stylex.create({
  page: { maxWidth: "1080px" },
  back: { display: "inline-flex", alignItems: "center", gap: "6px", border: 0, background: "transparent", color: colors.ink3, cursor: "pointer", fontSize: "13px", marginBottom: "16px" },
  headRow: { display: "flex", alignItems: "flex-end", justifyContent: "space-between", gap: "16px", flexWrap: "wrap", marginBottom: "18px" },
  eyebrow: { fontSize: "11px", letterSpacing: "0.08em", textTransform: "uppercase", color: colors.ink3, marginBottom: "8px", fontWeight: 600 },
  title: { fontSize: "30px", fontWeight: 600, letterSpacing: "-0.02em", color: colors.ink },
  desc: { color: colors.ink3, marginTop: "6px", fontSize: "14px", maxWidth: "640px" },
  exportBar: { display: "flex", gap: "8px", flexWrap: "wrap" },
  exportBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: "6px",
    padding: "8px 14px",
    borderRadius: radius.sm,
    border: `1px solid ${colors.line}`,
    backgroundColor: colors.bgElev,
    color: colors.ink2,
    cursor: "pointer",
    fontSize: "13px",
    fontWeight: 500,
  },
  accentBtn: { border: 0, backgroundColor: colors.accent, color: colors.accentInk },
  summaryCard: { padding: "20px", marginBottom: "20px" },
  summaryGrid: { display: "grid", gridTemplateColumns: "repeat(4, 1fr)", gap: "12px", marginTop: "10px" },
  cell: { padding: "12px 14px", borderRadius: radius.md, backgroundColor: colors.bgSunken },
  cellLabel: { fontSize: "11px", color: colors.ink3, textTransform: "uppercase", letterSpacing: "0.05em" },
  cellVal: { fontSize: "18px", fontWeight: 600, color: colors.ink, fontVariantNumeric: "tabular-nums", marginTop: "4px" },
  grid: { display: "grid", gridTemplateColumns: "320px 1fr", gap: "16px", alignItems: "start" },
  groupLabel: { fontSize: "10.5px", letterSpacing: "0.08em", textTransform: "uppercase", color: colors.ink3, fontWeight: 600, padding: "12px 16px 4px" },
  acct: { display: "flex", alignItems: "baseline", gap: "8px", width: "100%", textAlign: "left", padding: "9px 16px", border: 0, background: "transparent", cursor: "pointer", borderLeft: `2px solid transparent`, ":hover": { backgroundColor: colors.bgSunken } },
  acctOn: { backgroundColor: colors.bgSunken, borderLeftColor: colors.accent },
  acctName: { flex: 1, minWidth: 0, fontSize: "13.5px", color: colors.ink, overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" },
  acctCode: { fontSize: "11px", color: colors.ink3, fontVariantNumeric: "tabular-nums" },
  acctBal: { fontSize: "13px", color: colors.ink2, fontVariantNumeric: "tabular-nums", whiteSpace: "nowrap" },
  table: { width: "100%", borderCollapse: "collapse" },
  th: { textAlign: "left", fontSize: "11px", letterSpacing: "0.04em", textTransform: "uppercase", color: colors.ink3, padding: "12px 16px", borderBottom: `1px solid ${colors.line}` },
  thR: { textAlign: "right" },
  td: { padding: "11px 16px", borderBottom: `1px solid ${colors.line}`, fontSize: "13px" },
  tdR: { textAlign: "right", fontVariantNumeric: "tabular-nums" },
  date: { color: colors.ink3, fontVariantNumeric: "tabular-nums", whiteSpace: "nowrap" },
  memo: { color: colors.ink3, fontSize: "12px" },
  pos: { color: colors.positive },
  neg: { color: colors.danger },
  hint: { padding: "40px 16px", textAlign: "center", color: colors.ink3, fontSize: "13px" },
  failureRow: { display: "flex", alignItems: "center", justifyContent: "space-between", gap: "12px", padding: "12px 16px", borderBottom: `1px solid ${colors.line}`, fontSize: "13px" },
});

const fmtDate = (iso: string) =>
  new Date(`${iso}T00:00:00`).toLocaleDateString("en-GB", { day: "numeric", month: "short", year: "numeric" });
const signed = (minor: number, ccy: string) => `${minor < 0 ? "−" : ""}${fmtMoney(Math.abs(minor), ccy)}`;

function Register({ account, token }: { account: Account; token: string | null }) {
  const reg = useQuery({
    queryKey: ["ledger-register", account.id, token],
    queryFn: () => accountRegister(account.id, token),
  });
  return (
    <Card>
      <CardHeader>
        <CardTitle>
          {account.code} · {account.name}
        </CardTitle>
      </CardHeader>
      {reg.isPending ? (
        <Loading />
      ) : reg.isError ? (
        <ErrorState error={reg.error} />
      ) : reg.data.length === 0 ? (
        <EmptyState title="No entries">This account has no register entries yet.</EmptyState>
      ) : (
        <table {...stylex.props(styles.table)}>
          <thead>
            <tr>
              <th {...stylex.props(styles.th)}>Date</th>
              <th {...stylex.props(styles.th)}>Entry</th>
              <th {...stylex.props(styles.th, styles.thR)}>Amount</th>
            </tr>
          </thead>
          <tbody>
            {reg.data.map((r) => (
              <tr key={r.transactionId} data-testid="register-row">
                <td {...stylex.props(styles.td, styles.date)}>{fmtDate(r.occurredOn)}</td>
                <td {...stylex.props(styles.td)}>
                  {r.description ?? r.kind}
                  {r.memo && <div {...stylex.props(styles.memo)}>{r.memo}</div>}
                </td>
                <td {...stylex.props(styles.td, styles.tdR, r.amountMinor < 0 ? styles.neg : styles.pos)}>
                  {signed(r.amountMinor, account.currency)}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </Card>
  );
}

/** F18/F39 + M4 (#32, #37) — Principal-only statements: multi-currency translated statement summary,
  * formal Kanzen Statement PDF & CSV downloads, reviewable domain-event exceptions, and account registers.
  * Raw double-entry manual journal postings are NEVER shown. */
export function Ledger() {
  const { token } = useAuth();
  const navigate = useNavigate();
  const qc = useQueryClient();
  const [displayCurrency, setDisplayCurrency] = useState<string | null>(null);
  const [selected, setSelected] = useState<Account | null>(null);
  const [exporting, setExporting] = useState<"pdf" | "csv" | null>(null);

  const acctsQ = useQuery({ queryKey: ["ledger-accounts", token], queryFn: () => listAccounts(token, null) });

  const hasPack = typeof wealthApi.getStatementPack === "function";
  const packQ = useQuery({
    queryKey: ["ledger", "statements", token, displayCurrency],
    queryFn: () => wealthApi.getStatementPack(token, { displayCurrency, consolidated: true }),
    enabled: hasPack,
    retry: false,
  });

  const hasFailures = typeof wealthApi.listPostingFailures === "function";
  const failuresQ = useQuery({
    queryKey: ["ledger", "failures", token],
    queryFn: () => wealthApi.listPostingFailures(token, "needs_review"),
    enabled: hasFailures,
    retry: false,
  });

  const dismissFailure = useMutation({
    mutationFn: (id: string) => wealthApi.resolvePostingFailure(id, { status: "dismissed" }, token),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["ledger", "failures"] }),
  });

  const handleDownload = async (format: "pdf" | "csv") => {
    if (typeof wealthApi.downloadStatementFile !== "function") return;
    setExporting(format);
    try {
      await wealthApi.downloadStatementFile(format, token, { displayCurrency, consolidated: true });
    } finally {
      setExporting(null);
    }
  };

  const back = (
    <button type="button" onClick={() => navigate("/wealth")} {...stylex.props(styles.back)}>
      ← Wealth
    </button>
  );
  const accounts = acctsQ.data ?? [];
  const byType = TYPE_ORDER.map((t) => ({ type: t, rows: accounts.filter((a) => a.accountType === t) })).filter(
    (g) => g.rows.length > 0,
  );
  const active = selected ?? accounts[0] ?? null;
  const pack = packQ.data;
  const failures = failuresQ.data ?? [];

  return (
    <div {...stylex.props(styles.page)}>
      {back}
      <div {...stylex.props(styles.headRow)}>
        <div>
          <div {...stylex.props(styles.eyebrow)}>Private Wealth · Principal-private</div>
          <h1 {...stylex.props(styles.title)}>Statements</h1>
          <div {...stylex.props(styles.desc)}>
            The books as statements — closing-spot Balance Sheet, historical-FX Income Statement, and account registers.
            Raw postings are never shown; corrections are reversing entries.
          </div>
        </div>
        <div {...stylex.props(styles.exportBar)}>
          <button
            type="button"
            {...stylex.props(styles.exportBtn)}
            data-testid="download-statement-csv"
            disabled={exporting !== null}
            onClick={() => void handleDownload("csv")}
          >
            {exporting === "csv" ? "Exporting…" : "Download Statement CSV"}
          </button>
          <button
            type="button"
            {...stylex.props(styles.exportBtn, styles.accentBtn)}
            data-testid="download-statement-pdf"
            disabled={exporting !== null}
            onClick={() => void handleDownload("pdf")}
          >
            {exporting === "pdf" ? "Generating PDF…" : "Download Statement PDF"}
          </button>
        </div>
      </div>

      <DisplayCurrencyPicker token={token} value={displayCurrency} onChange={setDisplayCurrency} />

      {pack && (
        <Card style={styles.summaryCard}>
          <CardHeader>
            <CardTitle>Translated statement summary ({pack.displayCurrency})</CardTitle>
            <Pill tone={pack.balanceSheet.balances ? "positive" : "warn"}>
              {pack.balanceSheet.balances ? "Assets = Liabilities + Equity" : "FX review required"}
            </Pill>
          </CardHeader>
          <div {...stylex.props(styles.summaryGrid)} data-testid="translated-statement-summary">
            <div {...stylex.props(styles.cell)}>
              <div {...stylex.props(styles.cellLabel)}>Assets (closing spot)</div>
              <div {...stylex.props(styles.cellVal)}>
                {fmtMoney(pack.balanceSheet.assetsMinor, pack.displayCurrency)}
              </div>
            </div>
            <div {...stylex.props(styles.cell)}>
              <div {...stylex.props(styles.cellLabel)}>Liabilities (closing spot)</div>
              <div {...stylex.props(styles.cellVal)}>
                {fmtMoney(pack.balanceSheet.liabilitiesMinor, pack.displayCurrency)}
              </div>
            </div>
            <div {...stylex.props(styles.cell)}>
              <div {...stylex.props(styles.cellLabel)}>FX translation reserve (CTA)</div>
              <div {...stylex.props(styles.cellVal)}>
                {signed(pack.balanceSheet.ctaTranslationReserveMinor, pack.displayCurrency)}
              </div>
            </div>
            <div {...stylex.props(styles.cell)}>
              <div {...stylex.props(styles.cellLabel)}>Period net income (hist FX)</div>
              <div {...stylex.props(styles.cellVal)}>
                {signed(pack.incomeStatement.netMinor, pack.displayCurrency)}
              </div>
            </div>
          </div>
          <ConvertedBreakdownBar
            displayCurrency={pack.displayCurrency}
            nativeBreakdown={pack.nativeBreakdown}
            fxRatesUsed={pack.fxRatesUsed}
            unconvertibleComponents={pack.unconvertibleComponents}
          />
        </Card>
      )}

      {failures.length > 0 && (
        <Card style={styles.summaryCard}>
          <CardHeader>
            <CardTitle>Domain-event accounting review queue</CardTitle>
            <Pill tone="warn">{failures.length} needs review</Pill>
          </CardHeader>
          <div data-testid="posting-failures-queue">
            {failures.map((f) => (
              <div key={f.id} {...stylex.props(styles.failureRow)} data-testid="posting-failure-row">
                <div>
                  <strong>{f.eventType}</strong> — {f.reason}
                </div>
                <button
                  type="button"
                  {...stylex.props(styles.exportBtn)}
                  onClick={() => dismissFailure.mutate(f.id)}
                >
                  Dismiss
                </button>
              </div>
            ))}
          </div>
        </Card>
      )}

      {acctsQ.isPending ? (
        <Loading label="Loading the books…" />
      ) : acctsQ.isError ? (
        <ErrorState error={acctsQ.error} />
      ) : accounts.length === 0 ? (
        <EmptyState title="No accounts">The general ledger has no accounts yet.</EmptyState>
      ) : (
        <div {...stylex.props(styles.grid)}>
          <Card>
            <CardHeader>
              <CardTitle>Chart of accounts · {accounts.length}</CardTitle>
            </CardHeader>
            {byType.map((g) => (
              <div key={g.type}>
                <div {...stylex.props(styles.groupLabel)}>{g.type}</div>
                {g.rows.map((a) => (
                  <button
                    key={a.id}
                    type="button"
                    data-testid="account-row"
                    {...stylex.props(styles.acct, active?.id === a.id && styles.acctOn)}
                    onClick={() => setSelected(a)}
                  >
                    <span {...stylex.props(styles.acctCode)}>{a.code}</span>
                    <span {...stylex.props(styles.acctName)}>{a.name}</span>
                    <span {...stylex.props(styles.acctBal)}>{signed(a.balanceMinor, a.currency)}</span>
                  </button>
                ))}
              </div>
            ))}
          </Card>
          {active ? (
            <Register account={active} token={token} />
          ) : (
            <Card>
              <div {...stylex.props(styles.hint)}>Select an account to see its register.</div>
            </Card>
          )}
        </div>
      )}
    </div>
  );
}
