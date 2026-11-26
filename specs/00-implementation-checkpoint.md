# Kanzen — implementation checkpoint

> **Audited:** 2026-08-12  
> **Code snapshot:** `build` at `1b591d0`  
> **Project backlog:** [GitHub issues](https://github.com/alexflav23/kanzen/issues) and [milestones](https://github.com/alexflav23/kanzen/milestones)

This document records what the repository demonstrably implements. Feature specs
continue to define intended behavior; the master plan records design and build
history. If a historical `Done (sandbox)` statement conflicts with this checkpoint,
this checkpoint is the current factual status.

## Status vocabulary

| Status | Meaning |
|---|---|
| **Production-ready** | Acceptance criteria work with live dependencies; tenant isolation, audit, recovery, observability, CI, and operations are proven. |
| **Implemented (sandbox)** | A meaningful UI → API → database workflow works with local infrastructure and is tested, but production dependencies or hardening remain. |
| **Partial** | Useful vertical slices exist, but important acceptance scenarios, safety guarantees, or domain depth are missing. |
| **Adapter seam only** | Interfaces, queues, deterministic adapters, and sometimes UI controls exist; the external service is not actually integrated. |
| **Spec only** | Intended behavior is documented but no reliable implementation was found. |

`Spec complete` describes specification maturity only. `Done (sandbox)` is retained
in older history but must be read as **implemented (sandbox)**, never as production
completion.

## Executive checkpoint

Kanzen is a **feature-rich local sandbox alpha**, not an empty-shell prototype and
not a production beta. Most named web routes are backed by real services and
PostgreSQL repositories. The deepest slices are the asset registry, Property Bible,
household operations, finance records, wealth records, and collaboration surfaces.

The remaining shells are usually semantic: a screen and API may work, while OCR,
banking, Gmail, calendar, market data, durable messaging, or a complete domain
workflow remains simulated or shallow.

Approximate planning ranges, included only to communicate shape:

| Dimension | Audit estimate |
|---|---:|
| Product/navigation breadth | 80–85% |
| Local single-household workflow depth | 60–70% |
| Production integrations | 10–20% |
| Production/operational readiness | 25–35% |
| Completion against the stated definition of done | 50–60% |

## Capability matrix

| Area | Status | Evidence and limits |
|---|---|---|
| Runtime and API foundation | **Implemented (sandbox)** | Config, Flyway, Doobie/Postgres, Tapir/OpenAPI, JWT verification, RBAC, impersonation, and S3-compatible storage are wired. Production credential and operational gaps remain. |
| Asset registry | **Implemented (sandbox)** | Create/detail/facets, photos, location/custody, lifecycle, valuation, provenance, restructuring, groups, and collections have substantial API/web depth. |
| Property Bible | **Implemented (sandbox)** | Tree, rooms, defects, administration, assets, documents, maintenance, and bills are wired. |
| Tasks, lists, and calendar | **Implemented (sandbox)** | Native records and UI flows work. Google synchronization is an adapter seam. |
| People and vendors | **Partial** | Core records and documents work; leave, offboarding, and HR-private document guarantees remain [#20](https://github.com/alexflav23/kanzen/issues/20). |
| Documents | **Implemented (sandbox)** | Metadata, uploads/previews, linking, and S3/LocalStack paths exist. Production immutability and complete backup remain open. |
| Finance operations | **Partial** | Bills, recorded payments, expenses, approvals, budgets, transaction records, receipts, and basic reconciliation work. Live feeds, OCR, richer reconciliation, and learned categorization remain. |
| Ledger and wealth | **Partial** | Double entry, entities, lots/FIFO, net worth, and statements work. Corporate actions, performance, temporal FX, ownership/consolidation depth, and period close remain [#21](https://github.com/alexflav23/kanzen/issues/21). |
| Inbox and collaboration | **Implemented (sandbox)** | Inbox, chat, comments, notifications, WebSocket delivery, presence, and local queues work. Google and cross-instance/delivery transports remain adapter seams. |
| Search and natural language | **Partial** | Deterministic intents and PostgreSQL full-text search work. OCR body extraction, semantic retrieval, citations, and guarded model actions remain [#17](https://github.com/alexflav23/kanzen/issues/17). |
| Backup and restore | **Critical partial** | Validation/dry-run/replay mechanics exist, but the archive covers only five tables and omits blobs; tenant scoping is unsafe. See [#3](https://github.com/alexflav23/kanzen/issues/3) and [#6](https://github.com/alexflav23/kanzen/issues/6). |
| Flutter companion | **Partial** | Six data screens plus login use an API client; hosted auth, native capture/OCR, offline queueing, push, and deep links remain [#23](https://github.com/alexflav23/kanzen/issues/23). |
| Infrastructure and deployment | **Partial** | Terraform, NixOS, packaging, and pipeline files exist and validate syntactically. Release order, rollout, storage credentials/URLs, E2E orchestration, and observability are not production-safe. |

## Critical correctness gaps

### 1. Tenant isolation is incomplete

The schema and principal model are tenant-aware, and the main domains have
no-leak tests. The audit nevertheless found unscoped or default-tenant behavior in
long-tail paths including products, receipts, payments, budgets, collections/groups,
extensibility, data quality, search/indexing, and backup. Existing isolation tests do
not cover the entire tenant-owned schema.

- Enforcement sweep: [#1](https://github.com/alexflav23/kanzen/issues/1)
- Complete isolation matrix/tests: [#2](https://github.com/alexflav23/kanzen/issues/2)
- Immediate backup/restore tenant safety: [#3](https://github.com/alexflav23/kanzen/issues/3)

### 2. Meaningful writes are not consistently audited

The checkpoint audit counted roughly 45 API modules with mutations; only five
explicitly called the audit repository and nine emitted domain events. This does not
satisfy the master plan's write invariant. Centralized enforcement and transactional
outbox semantics are tracked in [#4](https://github.com/alexflav23/kanzen/issues/4).

### 3. “Full backup” is materially incomplete

`BackupRepo.tables` currently contains only `users`, `properties`, `locations`,
`assets`, and `bank_transactions`. Finance, collaboration, authorization, wealth,
lists/tasks/calendar, documents, and blobs are absent. A complete encrypted round
trip is tracked in [#6](https://github.com/alexflav23/kanzen/issues/6).

### 4. The production substrate has known mismatches

- Nix expects instance-role S3 access while the client constructs static credentials.
- Blob URLs use the site base URL even though the API serves the capability route.
- The browser-test job does not start its real database/backend dependencies.
- Deployment order and artifact selection are not versioned or rollback-safe.
- The configured metrics port is not backed by a metrics server; production CORS is permissive.

Tracked in [#7](https://github.com/alexflav23/kanzen/issues/7),
[#8](https://github.com/alexflav23/kanzen/issues/8),
[#9](https://github.com/alexflav23/kanzen/issues/9), and
[#10](https://github.com/alexflav23/kanzen/issues/10).

## Adapter seams and semantic shells

The following are intentional interfaces or deterministic local implementations,
not live integrations:

- Workspace authentication, Gmail ingest/send, and Google Calendar sync:
  [#12](https://github.com/alexflav23/kanzen/issues/12)
- Read-only bank feed plus incomplete CSV import UI:
  [#13](https://github.com/alexflav23/kanzen/issues/13)
- Receipt OCR/extraction and human review:
  [#14](https://github.com/alexflav23/kanzen/issues/14)
- SES/email, mobile push, and cross-instance realtime transport:
  [#15](https://github.com/alexflav23/kanzen/issues/15)
- Live FX and market quotes:
  [#16](https://github.com/alexflav23/kanzen/issues/16)
- Semantic/citation-aware search and model-backed natural language:
  [#17](https://github.com/alexflav23/kanzen/issues/17)

Cognito JWT verification and the AWS SDK S3 object store are real implementation
exceptions, although principal provisioning/hosted mobile auth [#11](https://github.com/alexflav23/kanzen/issues/11)
and production S3 configuration [#7](https://github.com/alexflav23/kanzen/issues/7)
remain incomplete.

## Product-depth backlog

- Persisted-history replenishment rather than caller-supplied dates: [#18](https://github.com/alexflav23/kanzen/issues/18)
- Splits, refunds, transfers, and categorization learning: [#19](https://github.com/alexflav23/kanzen/issues/19)
- Leave, offboarding, and HR-private documents: [#20](https://github.com/alexflav23/kanzen/issues/20)
- Wealth accounting/performance/consolidation depth: [#21](https://github.com/alexflav23/kanzen/issues/21)
- Product taxonomy, detail, scope, and history: [#22](https://github.com/alexflav23/kanzen/issues/22)
- Mobile capture, offline, push, and deep links: [#23](https://github.com/alexflav23/kanzen/issues/23)

## Retained quality, launch, and long-tail backlog

The second reconciliation pass converted the smaller observations and historical
deferrals into explicit roadmap items as well:

- Frontend/test warnings, fixture isolation, and warning policy: [#24](https://github.com/alexflav23/kanzen/issues/24)
- Visual-regression goldens, bundle monitoring, and performance budgets: [#25](https://github.com/alexflav23/kanzen/issues/25)
- Real staging apply and production-readiness rehearsal: [#26](https://github.com/alexflav23/kanzen/issues/26)
- Google Drive read/export: [#27](https://github.com/alexflav23/kanzen/issues/27)
- Asset/collection/document relationships, generated image variants, and authorized URL-unfurl surfaces: [#28](https://github.com/alexflav23/kanzen/issues/28)
- Template/custom-field/taxonomy/data-quality depth: [#29](https://github.com/alexflav23/kanzen/issues/29)
- Bulk onboarding/import and remaining restructure operations: [#30](https://github.com/alexflav23/kanzen/issues/30)
- Bill editing, recurring schedules, and calendar reminders: [#31](https://github.com/alexflav23/kanzen/issues/31)
- Domain-event ledger posting and multi-currency trading helpers: [#32](https://github.com/alexflav23/kanzen/issues/32)
- Dividend/NI/corporation and related tax depth: [#33](https://github.com/alexflav23/kanzen/issues/33)
- RFC recurrence, calendar editing, and timezone behavior: [#34](https://github.com/alexflav23/kanzen/issues/34)
- Person photos and vendor/related-record histories: [#35](https://github.com/alexflav23/kanzen/issues/35)
- Notification preferences, quiet hours, and purchase-request consumers: [#36](https://github.com/alexflav23/kanzen/issues/36)
- Display currency, temporal multi-currency reporting, and formal exports: [#37](https://github.com/alexflav23/kanzen/issues/37)
- Disposition of every unresolved feature-spec decision: [#38](https://github.com/alexflav23/kanzen/issues/38)
- Live email-agent classification, safe raw content, and attachment ingestion: [#39](https://github.com/alexflav23/kanzen/issues/39)

## F00–F48 roadmap coverage ledger

This ledger is the no-orphan index for the current audit. A feature omitted from a
gap issue has no known deferred work from this pass; it still participates in the
formal acceptance-criteria traceability exercise in [#5](https://github.com/alexflav23/kanzen/issues/5).

| Feature | Open roadmap owners |
|---|---|
| F00 Foundation | [#7](https://github.com/alexflav23/kanzen/issues/7), [#8](https://github.com/alexflav23/kanzen/issues/8), [#9](https://github.com/alexflav23/kanzen/issues/9), [#10](https://github.com/alexflav23/kanzen/issues/10), [#24](https://github.com/alexflav23/kanzen/issues/24), [#25](https://github.com/alexflav23/kanzen/issues/25), [#26](https://github.com/alexflav23/kanzen/issues/26) |
| F01 Identity/auth | [#11](https://github.com/alexflav23/kanzen/issues/11), [#26](https://github.com/alexflav23/kanzen/issues/26) |
| F02 Authorization | [#1](https://github.com/alexflav23/kanzen/issues/1), [#2](https://github.com/alexflav23/kanzen/issues/2), [#4](https://github.com/alexflav23/kanzen/issues/4), [#38](https://github.com/alexflav23/kanzen/issues/38) |
| F03 Properties | [#23](https://github.com/alexflav23/kanzen/issues/23) (mobile) |
| F04 Assets/collections | [#1](https://github.com/alexflav23/kanzen/issues/1), [#28](https://github.com/alexflav23/kanzen/issues/28), [#37](https://github.com/alexflav23/kanzen/issues/37) |
| F05 Documents | [#6](https://github.com/alexflav23/kanzen/issues/6), [#7](https://github.com/alexflav23/kanzen/issues/7), [#14](https://github.com/alexflav23/kanzen/issues/14), [#28](https://github.com/alexflav23/kanzen/issues/28) |
| F06 Tasks | [#34](https://github.com/alexflav23/kanzen/issues/34), [#35](https://github.com/alexflav23/kanzen/issues/35) |
| F07 Calendar | [#12](https://github.com/alexflav23/kanzen/issues/12), [#31](https://github.com/alexflav23/kanzen/issues/31), [#34](https://github.com/alexflav23/kanzen/issues/34) |
| F08 Lists | [#18](https://github.com/alexflav23/kanzen/issues/18), [#36](https://github.com/alexflav23/kanzen/issues/36) |
| F09 Vendors | [#35](https://github.com/alexflav23/kanzen/issues/35) |
| F10 People/HR | [#20](https://github.com/alexflav23/kanzen/issues/20), [#35](https://github.com/alexflav23/kanzen/issues/35) |
| F11 Maintenance | [#31](https://github.com/alexflav23/kanzen/issues/31) |
| F12 Banking | [#1](https://github.com/alexflav23/kanzen/issues/1), [#13](https://github.com/alexflav23/kanzen/issues/13) |
| F13 Receipts/OCR | [#1](https://github.com/alexflav23/kanzen/issues/1), [#14](https://github.com/alexflav23/kanzen/issues/14), [#19](https://github.com/alexflav23/kanzen/issues/19) |
| F14 Reconciliation | [#19](https://github.com/alexflav23/kanzen/issues/19) |
| F15 Bills | [#1](https://github.com/alexflav23/kanzen/issues/1), [#31](https://github.com/alexflav23/kanzen/issues/31) |
| F16 Payments | [#1](https://github.com/alexflav23/kanzen/issues/1), [#4](https://github.com/alexflav23/kanzen/issues/4) |
| F17 Budgets/expenses | [#1](https://github.com/alexflav23/kanzen/issues/1), [#4](https://github.com/alexflav23/kanzen/issues/4) |
| F18 General ledger | [#4](https://github.com/alexflav23/kanzen/issues/4), [#32](https://github.com/alexflav23/kanzen/issues/32) |
| F19–F21 Lifecycle/valuation/provenance | [#4](https://github.com/alexflav23/kanzen/issues/4), [#28](https://github.com/alexflav23/kanzen/issues/28) |
| F22 Templates | [#29](https://github.com/alexflav23/kanzen/issues/29) |
| F23 Data quality | [#1](https://github.com/alexflav23/kanzen/issues/1), [#29](https://github.com/alexflav23/kanzen/issues/29) |
| F24 Legacy onboarding/restructure | [#30](https://github.com/alexflav23/kanzen/issues/30) |
| F25 Email agent | [#12](https://github.com/alexflav23/kanzen/issues/12), [#14](https://github.com/alexflav23/kanzen/issues/14), [#17](https://github.com/alexflav23/kanzen/issues/17), [#39](https://github.com/alexflav23/kanzen/issues/39) |
| F26 Inbox/triage | [#12](https://github.com/alexflav23/kanzen/issues/12), [#15](https://github.com/alexflav23/kanzen/issues/15), [#39](https://github.com/alexflav23/kanzen/issues/39) |
| F27 Trust/learning | [#19](https://github.com/alexflav23/kanzen/issues/19) |
| F28 Search | [#17](https://github.com/alexflav23/kanzen/issues/17) |
| F29 Dashboard/insights | [#29](https://github.com/alexflav23/kanzen/issues/29), [#37](https://github.com/alexflav23/kanzen/issues/37) |
| F30 Backup | [#3](https://github.com/alexflav23/kanzen/issues/3), [#6](https://github.com/alexflav23/kanzen/issues/6), [#7](https://github.com/alexflav23/kanzen/issues/7) |
| F31 Flutter | [#11](https://github.com/alexflav23/kanzen/issues/11), [#14](https://github.com/alexflav23/kanzen/issues/14), [#15](https://github.com/alexflav23/kanzen/issues/15), [#23](https://github.com/alexflav23/kanzen/issues/23) |
| F32 Advanced/NL/bulk/export | [#17](https://github.com/alexflav23/kanzen/issues/17), [#27](https://github.com/alexflav23/kanzen/issues/27), [#30](https://github.com/alexflav23/kanzen/issues/30) |
| F33 Extensibility | [#1](https://github.com/alexflav23/kanzen/issues/1), [#29](https://github.com/alexflav23/kanzen/issues/29) |
| F34 Events/notifications | [#4](https://github.com/alexflav23/kanzen/issues/4), [#15](https://github.com/alexflav23/kanzen/issues/15), [#36](https://github.com/alexflav23/kanzen/issues/36) |
| F35 Products | [#1](https://github.com/alexflav23/kanzen/issues/1), [#18](https://github.com/alexflav23/kanzen/issues/18), [#22](https://github.com/alexflav23/kanzen/issues/22), [#36](https://github.com/alexflav23/kanzen/issues/36) |
| F36 Replenishment | [#18](https://github.com/alexflav23/kanzen/issues/18) |
| F37 Currencies/FX | [#16](https://github.com/alexflav23/kanzen/issues/16), [#37](https://github.com/alexflav23/kanzen/issues/37) |
| F38 Tax | [#33](https://github.com/alexflav23/kanzen/issues/33) |
| F39 Accounting core | [#21](https://github.com/alexflav23/kanzen/issues/21), [#32](https://github.com/alexflav23/kanzen/issues/32), [#37](https://github.com/alexflav23/kanzen/issues/37) |
| F40 Investments | [#16](https://github.com/alexflav23/kanzen/issues/16), [#21](https://github.com/alexflav23/kanzen/issues/21), [#33](https://github.com/alexflav23/kanzen/issues/33), [#37](https://github.com/alexflav23/kanzen/issues/37) |
| F41 Net worth/liabilities | [#16](https://github.com/alexflav23/kanzen/issues/16), [#21](https://github.com/alexflav23/kanzen/issues/21), [#37](https://github.com/alexflav23/kanzen/issues/37) |
| F42 Entities | [#1](https://github.com/alexflav23/kanzen/issues/1), [#21](https://github.com/alexflav23/kanzen/issues/21), [#37](https://github.com/alexflav23/kanzen/issues/37), [#38](https://github.com/alexflav23/kanzen/issues/38) |
| F43 Statements | [#21](https://github.com/alexflav23/kanzen/issues/21), [#33](https://github.com/alexflav23/kanzen/issues/33), [#37](https://github.com/alexflav23/kanzen/issues/37) |
| F44 Workspace auth | [#12](https://github.com/alexflav23/kanzen/issues/12), [#27](https://github.com/alexflav23/kanzen/issues/27) |
| F45 Multi-tenancy | [#1](https://github.com/alexflav23/kanzen/issues/1), [#2](https://github.com/alexflav23/kanzen/issues/2), [#3](https://github.com/alexflav23/kanzen/issues/3) |
| F46 Onboarding/setup | [#1](https://github.com/alexflav23/kanzen/issues/1), [#2](https://github.com/alexflav23/kanzen/issues/2), [#3](https://github.com/alexflav23/kanzen/issues/3), [#11](https://github.com/alexflav23/kanzen/issues/11), [#12](https://github.com/alexflav23/kanzen/issues/12), [#15](https://github.com/alexflav23/kanzen/issues/15), [#26](https://github.com/alexflav23/kanzen/issues/26) |
| F47 Identity colour | [#5](https://github.com/alexflav23/kanzen/issues/5) (traceability only; no known feature gap) |
| F48 Realtime | [#15](https://github.com/alexflav23/kanzen/issues/15) |
| Cross-cutting docs/decisions/quality | [#5](https://github.com/alexflav23/kanzen/issues/5), [#8](https://github.com/alexflav23/kanzen/issues/8), [#9](https://github.com/alexflav23/kanzen/issues/9), [#10](https://github.com/alexflav23/kanzen/issues/10), [#24](https://github.com/alexflav23/kanzen/issues/24), [#25](https://github.com/alexflav23/kanzen/issues/25), [#26](https://github.com/alexflav23/kanzen/issues/26), [#38](https://github.com/alexflav23/kanzen/issues/38) |

Supplementary slice `W9.4b-iii` (thumbnail variants and authorized Kanzen-URL
unfurling) is owned explicitly by #28. It was the one standalone spec found in the
narrative audit that was not named clearly enough in the roadmap.

## Repository document reconciliation

The 2026-08-12 narrative pass brought the principal in-repo reports into the same
authority model:

- `README.md`, `BUILD.md`, and this checkpoint now lead with the sandbox-alpha
  verdict.
- `specs/README.md` defines which files are current-state evidence, target
  requirements, historical build notes, or live-schema sources.
- `CLAUDE.md`, `Kanzen-Platform-Spec.md`, and `specs/01-data-model.md` no longer
  present the historical plan/model as the current implementation authority.
- `DEPLOY.md`, `terraform/kanzen/README.md`, and `SETUP.md` state that Terraform and
  packaging are declared/local-validated but not staging-apply proven.
- `mobile/README.md` describes the real partial client instead of Flutter boilerplate.
- The most materially misleading feature notes (F00, F02v2, F25/F26v2, F31, F34
  instrumentation, and W9.4b-iii) now carry explicit current-state qualifiers.

This is a checkpoint, not a claim that every acceptance sentence in every feature
spec has been re-proven. The full line-by-line traceability and future drift guard
remain open in [#5](https://github.com/alexflav23/kanzen/issues/5).

## Verification evidence

| Check | 2026-08-12 result |
|---|---|
| Web production build | passed |
| Web unit suite | 176 passed in 52 files; some React `act(...)` warnings and one missing-key warning |
| Flutter analysis | clean |
| Flutter tests | 17 passed |
| Scala formatting | passed |
| Backend compile | passed: 161 main and 137 test source files compiled |
| Backend tests | 136 ScalaTest + 158 Weaver passed; 101 Testcontainers-backed tests could not start without Docker |
| Terraform | recursive format check and validation passed |
| Playwright | 133 tests declared; not run because the required live stack was unavailable |

An unavailable local Docker daemon is an environmental verification gap, not a
passing result and not an assertion failure. CI must run the container-backed suite
and Playwright against the real application stack before milestone M2 can close.

## Milestone sequence

1. [M1 — Trustworthy Multi-Tenant Alpha](https://github.com/alexflav23/kanzen/milestone/1): #1–#5 and #38.
2. [M2 — Production-Ready Core](https://github.com/alexflav23/kanzen/milestone/2): #6–#11 and #24–#26.
3. [M3 — Live Integrations Beta](https://github.com/alexflav23/kanzen/milestone/3): #12–#17, #27, and #39.
4. [M4 — Workflow & Mobile Depth](https://github.com/alexflav23/kanzen/milestone/4): #18–#23 and #28–#37.

Milestones intentionally have no due dates until ownership and delivery capacity are
known. Priority labels express ordering inside each milestone.

## Maintenance rule

Update this file in the same pull request whenever work:

1. closes or materially re-scopes a linked checkpoint issue;
2. promotes an area between the status levels above;
3. changes a production adapter, safety invariant, or operational guarantee; or
4. reruns the dated verification snapshot and intends to publish new counts.

Feature specs should carry a short **Implementation checkpoint** note when their
acceptance criteria are not represented by their historical build status. Do not
rewrite intended requirements to match an incomplete implementation. Ongoing
checkpoint/documentation hygiene is tracked in [#5](https://github.com/alexflav23/kanzen/issues/5).
