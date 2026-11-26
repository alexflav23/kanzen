# CLAUDE.md — Kanzen build conventions & house style

Guidance for Claude Code (and humans) building **Kanzen**, the private family-office, household-operations & asset-registry platform. Conventions mirror Hypervolt repos (`ghost-busters`, `athena`, `hyperstore`); AWS Cognito is the deliberate divergence from Keycloak.

## Canonical docs (read these first, in authority order)
- **`specs/00-implementation-checkpoint.md`** — authoritative audited implementation status, `F00`–`F48` (`+ W9.4b-iii`) acceptance-scenario traceability matrix, and open gap ledger ([#5](https://github.com/alexflav23/kanzen/issues/5)).
- **GitHub issues (`#1`–`#39`) / milestones (`M1`–`M4`)** — authoritative executable roadmap and completion record.
- **`specs/03-decision-register.md`** — binding architectural and product decisions (`DEC-001`–`DEC-160`, closing [#38](https://github.com/alexflav23/kanzen/issues/38)) alongside **`specs/02-accounting-ledger-architecture.md`** (`ADR-001`).
- **`specs/01-data-model.md`** — live PostgreSQL schema inventory (`V1_0_0`–`V4_13_0`, `108` tables) + scheduled target tables; Flyway migrations in `backend/src/main/resources/db/migration/` define physical DDL.
- **`Kanzen-Platform-Spec.md`** & **`specs/F__-*.md` / `specs/W*.md`** — target product contracts (`Spec complete` describes specification text only, never code status).
- **`specs/00-master-implementation-plan.md`** — historical build journal and wave log (`Done (sandbox)` is historical slice evidence, superseded by the checkpoint).
- **`SETUP.md`** & **`DEPLOY.md`** — operator-provided inputs and staging deployment sequence.
- **`input/`** — visual design reference prototype, not implementation-status evidence.

## Stack (locked)
- **Backend**: Scala **2.13** · **cats-effect 3** (`IOApp.Simple`, `Resource`) · **http4s** ember · **Tapir** (+ Swagger/OpenAPI) · **Circe** · **Doobie** (HikariTransactor) · **Flyway** · **PostgreSQL 16 + pgvector** (double-entry general ledger — `ADR-001`, `DEC-001`) · typesafe-config + `ValidatedNel` · log4cats+logback. Prometheus/OpenTelemetry server remains [#10](https://github.com/alexflav23/kanzen/issues/10).
- **Auth (`DEC-002`)**: **AWS Cognito** (SRP + enforced TOTP MFA + Google/Apple OIDC via Hosted UI, verified via `HttpJwks`, [#11](https://github.com/alexflav23/kanzen/issues/11)) + isolated local **Demo Mode** (`KANZEN_DEMO_MODE=true` or `KANZEN_ENV=local`, `POST /api/dev/token` restricted to the `'default'` sample household).
- **Web**: React 19 · **Vite** · **StyleX** (`defineVars` tokens + 3 `createTheme` modes `kanzen`/`light`/`dark` + `ThemeContext`) · TanStack Query · **hand-written services + Zod** (no generated client) · dinero.js (money) · Vitest + Playwright.
- **Mobile**: Flutter capture-first companion (`mobile/`, handwritten Dart client — `DEC-115`, [#23](https://github.com/alexflav23/kanzen/issues/23)).
- **Infra target**: AWS **eu-west-1** · **Terraform** (EC2 autoscaling + **NixOS**, ALB, RDS PG16, S3, Cognito, CloudFront) · **GitHub Actions** CI authority ([#8](https://github.com/alexflav23/kanzen/issues/8), [#9](https://github.com/alexflav23/kanzen/issues/9); `.gitlab-ci.yml` is legacy) · `Universal/packageXzTarball` → S3 `pkgs` · Secrets Manager + SSM.
- **Dev**: Nix + npins + direnv · `docker compose` (Postgres `:25432`, LocalStack `:24566`, API `:28080`/`:29990`, Web `:23020`).

## Repo layout (monorepo — `DEC-007`)
```
/backend   sbt Scala 2.13 API, domain, repositories, workers & Flyway migrations
/web       Vite + React 19 + StyleX SPA
/mobile    Flutter companion
/specs     checkpoint, decision register, data model, ADR-001, F00–F48 & W* specs
/scripts   verification scripts (incl. check_spec_traceability.py)
/terraform AWS eu-west-1 infrastructure modules
README.md  BUILD.md  DEPLOY.md  SETUP.md  Kanzen-Platform-Spec.md  CLAUDE.md
```

## Backend conventions
- **Current boot**: load+validate config → Flyway → S3 object store → Doobie transactor → primary `:28080` (prod `:8080`: `/api`, `/docs`, `/api/ws`) + admin `:29990` (prod `:9990`: `/health`) → in-process workers/relay (`Relay`, `IndexReconcile`, `CalendarSyncWorker`, `MailDeliveryWorker`, `GmailSendWorker`, `PushDeliveryWorker`). Metrics port `:29464` (prod `:9464`) is configured as a placeholder until [#10](https://github.com/alexflav23/kanzen/issues/10).
- **Endpoints**: define with Tapir, group by domain, serve OpenAPI at `/docs`. **Auth** validates Cognito RS256 JWTs (`HttpJwks`) and/or isolated Demo tokens (`KANZEN_DEMO_MODE`) → `Principal`.
- **AuthZ & Multi-tenancy (`DEC-005`, `DEC-013`–`DEC-016`)**: shared `Authorizer` (`Authz.forUser`, F02v2 action catalogue + permission sets + role inheritance + nested teams + `property_ids` scope, default-deny, field-level valuation/balance stripping) + explicit parameterized `tenant_id` (`Authz.tenantFilter`) on every repository query/write ([#1](https://github.com/alexflav23/kanzen/issues/1), [#2](https://github.com/alexflav23/kanzen/issues/2), [#3](https://github.com/alexflav23/kanzen/issues/3)) — never Postgres session-GUC RLS.
- **DB invariants**: PKs `uuid default gen_random_uuid()`; timestamps `timestamptz`; **money = integer minor units + ISO currency** (never float); `tenant_id not null` (no silent DB default, `V4_3_0`); transactional audit + outbox event via `DomainWriter` ([#4](https://github.com/alexflav23/kanzen/issues/4)).

## Frontend & theme conventions (`DEC-006`)
- Vite + StyleX (`src/styles/tokens.stylex.ts` via `defineVars`) + **3 themes** (`kanzen` signature obsidian & brushed champagne-gold default, `light` archival warm paper, `dark` midnight slate via `src/styles/themes/{kanzen,dark}.stylex.ts` + root tokens) managed solely through `ThemeContext` (`⌘D` / `ThemePicker`, persisted under `kanzen-theme`).
- **Data layer**: `src/services/*` + **Zod at boundaries** + TanStack Query; **dinero.js** for money. No OpenAPI-generated client.
- Tests: Vitest (unit) + Playwright (e2e) + axe (a11y across themes).

## House rules (invariants — never violate)
- **Kanzen never moves money** (AIS read-only; "Mark paid" records reality; investments record lots, never trade; no PIS).
- **Financial & asset creation never auto-commit** — always proposed for human confirmation (`F27`).
- **The general ledger is hidden in the UI** — statements/registers only; raw postings/IDs never shown (`ADR-001`, `DEC-001`).
- **Source documents are sacred** — write-once immutable originals in S3 (`DEC-004`, [#7](https://github.com/alexflav23/kanzen/issues/7)); agent files to S3, never Drive (`DEC-118`).
- **Everything is permission-, scope-, and tenant-filtered server-side** — including search, realtime sockets, aggregates, and NL queries (no leak via totals).
- **Registry, tax, and Private Wealth are Principal-private** (with the documented Manager operational carve-out on household ops/finance).

## Common commands
```sh
docker compose up                           # full stack: web :23020 · api :28080 · admin :29990 · pg :25432 · localstack :24566
docker compose up -d postgres localstack    # deps only for host-side sbt run / npm run dev
cd backend && sbt run                       # backend (:28080 api/docs/ws, :29990 /health)
cd backend && sbt scalafmtAll test          # format + backend unit/integration tests
cd web && npm run dev | build | test        # Vite + StyleX web (:23020)
cd mobile && flutter analyze && flutter test # Flutter companion checks
python3 scripts/check_spec_traceability.py  # verify zero orphaned specs, decisions, issues, or tables
```
