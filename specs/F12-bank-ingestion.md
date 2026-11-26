# Feature F12 — Bank ingestion & transactions (open banking, AIS)

| | |
|---|---|
| **Feature ID** | F12 |
| **Milestone** | M3 (specced early at the user's request) |
| **Domain** | Finance |
| **Status** | ✅ Spec written — **Partial** (reconciled 2026-11-26; see [`00-implementation-checkpoint.md`](00-implementation-checkpoint.md)) |
| **Depends on** | F02 (authz). Feeds F13 (receipts), F14 (reconciliation), F15–F17, F18 (ledger) |
| **Spec references** | SPEC §9.1–9.2, §11, §19 #1; domain `FinancialConnection`/`FinancialAccount`/`BankTransaction` |

> **Decisions (this feature):** **read-only open banking (AIS)** via **GoCardless Bank Account Data** for the UK (current accounts, **Amex** cards, **Revolut** multi-currency, Coutts, …); **Singapore** is a separate connector (SGFinDex/Finverse — provider still open) behind one internal `BankFeed` abstraction; **CSV fallback** + manual entry. **No payment initiation (PIS) — Kanzen never moves money.** UK consent re-confirmed ~every **90 days**.

> **Implementation checkpoint (2026-11-26): Partial.** Bank accounts, transactions list, idempotent `provider_tx_id` dedup, CSV import API, `StubBankFeed` sync seam, and AIS-only (zero PIS) enforcement are implemented in sandbox. Live GoCardless Bank Account Data AIS integration, consent renewal UX, and the web CSV column-mapper UI are tracked in [#13](https://github.com/alexflav23/kanzen/issues/13) (long-tail tenant sweep in [#1](https://github.com/alexflav23/kanzen/issues/1)).

---

## 1. Purpose & user value
Automatically pull balances and transactions from the household's banks and cards — Amex, Revolut, Coutts, Singapore banks — into one normalised, deduplicated, raw-preserving transaction store. This is the external-facts layer beneath reconciliation (F14), the bill schedule (F15), expenses (F17) and the ledger (F18). Read-only: Kanzen sees the money, never moves it.

## 2. Roles & permissions
Resources `financial_connection`, `financial_account`, `bank_transaction` (Principal-private, F02):
- **Principal** — `admin`: connect/disconnect institutions, re-consent, view balances + raw payloads, all transactions.
- **Manager** — `read` on `bank_transaction` (needed to **run reconciliation**, F14) **but** field-denied on `financial_account.balance` and connection management (cannot link/unlink). No raw-payload access.
- **Staff** — `none`.

## 3. Data model
`V__bank.sql` (Flyway version assigned at M3 build order):

- **`financial_institutions`** — `id uuid pk`, `provider text` (`gocardless_bad`/`sgfindex`/`finverse`/`csv`/`manual`), `provider_institution_id text`, `name text`, `type text` (`bank`/`card`/`ewallet`), `country text`, `bic text null`, `logo_url text null`. (Amex, Revolut, Coutts, DBS…)
- **`financial_connections`** — `id uuid pk`, `owner_id`, `provider`, `provider_ref text` (GC **requisition/agreement** id), `institution_id → financial_institutions`, `status text` (`pending`/`active`/`expired`/`revoked`/`error`), `consent_expires_at timestamptz null`, `last_synced_at timestamptz null`, `error text null`, `created_at`, `deleted_at null`.
- **`financial_accounts`** — `id uuid pk`, `owner_id`, `connection_id → financial_connections`, `provider_account_id text`, `institution_id`, `name text`, `type text` (`current`/`savings`/`credit_card`/`ewallet`), `currency text`, `iban text null`, `masked_number text null`, `balance_minor bigint null`, `balance_at timestamptz null`, `status text`, `created_at`, `deleted_at null`. (Revolut → one row per currency sub-account.)
- **`bank_transactions`** — `id uuid pk`, `owner_id`, `account_id → financial_accounts`, `provider_transaction_id text null`, `dedup_hash text`, `booked_at date`, `value_at date null`, `pending bool`, `amount_minor bigint`, `currency text`, `direction text` (`debit`/`credit`), `description text`, `counterparty_name text null`, `merchant_id uuid null`, `category_id uuid null`, `internal_status text` (`new`/`categorised`/`ignored`/`transfer`), `reconciliation_state text default 'unmatched'` (F14 owns the state machine), `fx_rate_to_base numeric null`, `fx_as_of date null` (rate-at-date captured at ingestion, F37), `raw_payload_id uuid`, `created_at`. Unique `(account_id, provider_transaction_id)` when present; else unique `(account_id, dedup_hash)`.
- **`bank_transaction_raw_payloads`** — `id uuid pk`, `transaction_id`, `provider`, `payload jsonb`, `fetched_at`. **Immutable.**
- **`merchants`** — `id, owner_id, name, normalised_name, logo_url null, default_category_id null`. (Normalisation here; inference rules in F27.)
- **`transaction_categories`** — `id, owner_id, parent_id null, name, kind ('income'|'expense'|'transfer')`. **Income** is first-class via `kind='income'` with seeded sub-categories **salary / dividend / rental / interest / other** — these feed F17 net cashflow and **F38** tax derivation (so salary/dividends come from real categorised credits, not manual entry).
- **`bank_sync_jobs`** — `id, connection_id, kind ('initial'|'incremental'|'manual'|'balance'), status, started_at, finished_at, ingested int, error` (mirrors ghost-busters' `sync_jobs`). Idempotent.

## 4. API (Tapir endpoints)
- **Connect**: `GET /api/banking/institutions?country=GB` (available institutions from GC) · `POST /api/banking/connections` (create GC end-user agreement + requisition → returns the bank-auth redirect URL) · `GET /api/banking/connections/callback` (handle redirect; fetch + store accounts) · `GET /api/banking/connections` / `:id` · `POST /api/banking/connections/:id/reconsent` (new requisition on expiry) · `DELETE /api/banking/connections/:id` (revoke).
- **Sync**: `POST /api/banking/connections/:id/sync` (manual) — scheduled incremental sync runs via EventBridge.
- **Accounts**: `GET /api/banking/accounts` · `GET /:id` (balance Principal-only).
- **Transactions**: `GET /api/banking/transactions` (filter: account, date range, category, status, `q`; paginated) · `GET /:id` (raw payload Principal-only) · `POST` (manual) · `POST /api/banking/transactions/import-csv` (upload + column mapping) · `PATCH /:id` (categorise, mark `transfer`/`ignored`).
- **Reference**: merchants + categories CRUD.

## 5. UI / screens & states
The prototype keeps raw transactions low-key (the ledger is hidden; transactions surface via the **Reconciliation** Inbox stream). F12 adds:
- **Settings → Connections** (Principal): connected institutions (Amex, Revolut, Coutts…) with status, last-sync, **consent-expiry countdown**, and a **Reconnect** CTA when expiring; **Add connection** → pick institution → bank/card auth (GC redirect) → accounts appear. Disconnect.
- **Connections expiry → Inbox** (Reminders stream) + a dashboard nudge: "Revolut access expires in 6 days — reconnect."
- **Accounts/Transactions view** (Principal-only, understated, under Finance): accounts with balances + currency; a transactions list (date, description, merchant, amount, category, reconciliation chip) with filters + CSV import. (Manager sees the transactions list for reconciliation, **no balances**.)
- **CSV import**: upload → map columns (date/amount/description/currency) → preview → import.
- **States**: connecting / awaiting bank auth / active / **consent-expired** (amber, reconnect) / error (bank down, rate-limited); empty (no connections); sync-in-progress.

## 6. Business rules & validation
- **AIS only.** No PIS endpoints exist. (Reinforces "never moves money.")
- **Idempotent ingestion.** Dedup by `provider_transaction_id`, else `dedup_hash` (account+date+amount+description). Re-syncs never duplicate.
- **Pending → booked.** Pending transactions update in place when booked (provider id stable).
- **Multi-currency + FX-at-ingestion.** Each account carries its own currency; Revolut sub-accounts are distinct accounts. GoCardless gives each transaction's **native amount + currency + date**; at ingestion we **capture the daily FX rate to the reporting/base currency for that transaction's date** (`fx_rate_to_base`/`fx_as_of`, F37) and store it permanently — so unified-currency reporting converts at the **rate on the transaction date**, never today's. Native amounts remain the truth (no silent conversion of the stored value).
- **Consent lifecycle.** Track `consent_expires_at`; at expiry → `status=expired`, stop syncing, raise an Inbox reminder + Settings flag; `reconsent` mints a fresh requisition. Respect **GC Bank Account Data rate limits** (limited fetches/account/day) — schedule incremental sync conservatively (e.g. a few times/day), back off on 429.
- **Raw preserved + immutable**; normalised fields derived.
- **Transfers** between the household's own accounts are detectable (matching opposite amounts) and flagged `transfer` so they don't double-count (full logic F14).
- **Field-level**: balances Principal-only (F02).

## 7. Integrations / external systems
- **GoCardless Bank Account Data** (UK/EU AIS): institutions list, end-user agreement, requisition (hosted bank auth), accounts, balances, transactions. OAuth/secret in **Secrets Manager**. Poll-based (no transaction webhooks) → **EventBridge Scheduler** drives incremental sync; `bank_sync_jobs` records each run. Adapter implements the internal **`BankFeed`** interface.
- **Singapore connector** (SGFinDex/Finverse) — same `BankFeed` interface; provider still open (§19 #1); not built in v1's first pass.
- **CSV** + **manual** are degenerate `BankFeed` sources.

## 8. Edge cases
- Re-sync after downtime → backfill window; dedup holds.
- Consent expires mid-sync → partial sync recorded, connection flagged expired.
- GC rate-limit (429) → back off, retry next window; surface "last synced" honestly.
- Revolut multi-currency → N accounts; a single logical "Revolut" institution.
- Amex shows pending авторisations that later vanish → reconcile pending lifecycle (drop unbooked pending after expiry).
- Bank/card not on GC → CSV fallback path.
- Duplicate institution connected twice → allowed but warn; accounts dedup by `provider_account_id`.
- Revoked at the bank → next sync 401 → mark `revoked`, prompt reconnect.
- Manager attempts to view a balance or connect a bank → 403.

## 9. Acceptance scenarios (UAT)
Actors per `specs/_acceptance-conventions.md`. Each scenario is automated (§10).

**AC1 — Connect institutions and ingest accounts**  ‹maps: `BankConnectionIT.connectAndFetchAccounts`, web `connections.spec`›
- **Given** Toby is in **Settings → Connections** with no institutions linked
- **When** he completes the GoCardless bank-auth flow for **Amex**, **Revolut** and Coutts
- **Then** each connection appears as `active` with `last_synced_at` set; Revolut creates one `financial_account` per currency sub-account
- **And** Toby sees balances on each account; **no money is moved** — this is AIS read-only (no PIS endpoint exists).

**AC2 — Idempotent incremental sync preserves raw payloads**  ‹maps: `BankSyncIdempotencyIT`, web `transactions.spec`›
- **Given** an active connection with existing transactions
- **When** an incremental sync runs twice over the same window
- **Then** the transaction count is unchanged (dedup by `provider_transaction_id`/`dedup_hash`); each raw payload is preserved in `bank_transaction_raw_payloads` as **immutable** (no overwrite)
- **And** a `bank_sync_jobs` record is written for each run showing `status=success` and `ingested` count.

**AC3 — Pending transaction books without duplicating**  ‹maps: `PendingToBookedIT`›
- **Given** a transaction ingested as `pending=true`
- **When** the next sync brings the booked version (same `provider_transaction_id`)
- **Then** the existing row is updated in place (`pending=false`, `booked_at` set) with **no duplicate row** created
- **And** the FX rate-at-date (`fx_rate_to_base`/`fx_as_of`, F37) captured at initial ingestion is preserved.

**AC4 — Consent expiry → Inbox reminder + reconnect**  ‹maps: `ConsentExpiryIT`, web `connections.spec` expiry›
- **Given** a connection whose `consent_expires_at` is within the warning window
- **When** the reminder job runs
- **Then** an Inbox reminder appears ("Revolut access expires in N days — reconnect") and the Settings card shows an amber **Reconnect** CTA
- **And** completing reconsent mints a fresh requisition and restores `status=active`.

**AC5 — CSV import and manual entry**  ‹maps: `CsvImportIT`, web `csv-import.spec`›
- **Given** a bank statement CSV with date/amount/description/currency columns
- **When** Toby uploads it, maps columns in the preview, and confirms import
- **Then** transactions are created with `source=csv`, deduped against existing rows, and raw mapping preserved
- **And** a manually-entered transaction is created with `source=manual`; both are available for reconciliation (F14).

**AC6 — Manager sees transactions but not balances; Staff sees nothing**  ‹maps: `BankIngestAuthzIT`›  *(invariant: AIS read-only; field-level filtering; no leak)*
- **Given** Lorna (Manager) and Marcia (Staff)
- **When** Lorna requests `GET /api/banking/accounts` and `GET /api/banking/transactions`
- **Then** she receives the transactions list (status 200) but `balance_minor` and `balance_at` are **absent from every account record** (field-stripped server-side); any attempt to `POST /api/banking/connections` returns **403**
- **And** Marcia's requests to any banking endpoint return **403** with no data leaked.

**AC7 — No PIS endpoint exists anywhere**  ‹maps: `NoPisEndpointAssertionIT`›  *(invariant: Kanzen never moves money)*
- **Given** the full API route table
- **When** the test scans for any payment-initiation/funds-transfer endpoint
- **Then** **no such endpoint exists** — the API surface is AIS-only, confirmed by test assertion
- **And** all bank data remains read-only; "Mark paid" (F16) records reality, it does not initiate payment.

## 10. Test plan
- **Backend** (weaver + testcontainers-PG; GC mocked/sandbox): requisition→callback→accounts flow; idempotent ingestion (dedup by id and by hash); pending→booked update; multi-currency account creation; consent-expiry transition + reconsent; rate-limit backoff; CSV import mapping; field-level balance denial (Manager).
- **Web**: Vitest for the connections UI states + CSV mapper; Playwright e2e of add-connection (mocked GC) and the expiry/reconnect nudge.
- **Resilience**: sync job ret/idempotency under repeated runs; raw-payload immutability.

## 11. Observability & audit
- Audit: connection create/reconsent/revoke, manual transaction, CSV import, categorise/ignore/transfer.
- Metrics: per-connection sync success/lag, transactions ingested, dedup-collision rate, consent days-to-expiry, GC rate-limit hits.
- `bank_sync_jobs` is the operational record; alert on stale connections + expiring consents.

## 12. Open questions / decisions

1. **Singapore open-banking provider** ([`DEC-003`](03-decision-register.md), `2026-11-26 — Explicit Non-Goal`) — Launch Singapore accounts on universal CSV import + manual/agent-statement ingestion ([#13](https://github.com/alexflav23/kanzen/issues/13)); direct Finverse/SGFinDex/Brankas connectors are deferred outside M1–M4 until UK GoCardless AIS is live and SG volume justifies aggregator minimums.
2. **Open-banking sync cadence** ([`DEC-051`](03-decision-register.md), `2026-11-26 — Decided — Scheduled in #13`) — Poll incremental AIS transactions 2×/day (every 12h) plus manual "Sync feed" with HTTP 429 backoff ([#13](https://github.com/alexflav23/kanzen/issues/13)).
3. **Transactions UI prominence** ([`DEC-052`](03-decision-register.md), `2026-11-26 — Decided & Implemented`) — Surface raw transactions in Finance → Transactions (balances Principal-only; transactions visible to Manager for operational reconciliation) alongside the Reconciliation queue.
4. **Account balance refresh policy** ([`DEC-053`](03-decision-register.md), `2026-11-26 — Decided — Scheduled in #13`) — Refresh `balance_minor` on the 2×/day scheduled sync and explicit manual sync ([#13](https://github.com/alexflav23/kanzen/issues/13)), never on passive page loads.
5. **GoCardless Bank Account Data tier & consent** ([`DEC-054`](03-decision-register.md), `2026-11-26 — Decided — Scheduled in #13`) — Use standard GoCardless AIS read-only tier with 90-day UK re-consent reminders ([#13](https://github.com/alexflav23/kanzen/issues/13), [#26](https://github.com/alexflav23/kanzen/issues/26)).
