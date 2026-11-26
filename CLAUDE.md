# CLAUDE.md — Kanzen build conventions & house style

Guidance for Claude Code (and humans) building **Kanzen**, the household operations & asset-registry platform. Conventions mirror existing Hypervolt repos (`ghost-busters`, `athena`, `hyperstore`); Cognito is the one deliberate divergence (they use Keycloak).

## Canonical docs (read these first)
- **`specs/00-implementation-checkpoint.md`** — authoritative audited implementation status, evidence, gaps, and issue ledger.
- **GitHub issues/milestones** — authoritative executable roadmap and completion record.
- **`Kanzen-Platform-Spec.md`** — product *what/why* and target behavior; it is not evidence that a feature is implemented.
- **`specs/F__-*.md`** — target contracts (data model, API, UI states, edge cases, acceptance, tests). `Spec complete` describes the writing, not the code.
- **`specs/00-master-implementation-plan.md`** — historical build journal and sequencing plan. Its `Done (sandbox)` labels never mean production-ready.
- **`specs/01-data-model.md`** — target/consolidation model; Flyway migrations and repositories define the live schema.
- **`SETUP.md`** — every operator-provided input (AWS, tokens, DNS, accounts). Keep current.
- **`input/`** — the React/StyleX prototype is the **visual design target**, not implementation-status evidence.

## Stack (locked)
- **Backend**: Scala **2.13** · **cats-effect 3** (`IOApp.Simple`, `Resource`) · **http4s** ember · **Tapir** (+ Swagger/OpenAPI) · **Circe** · **Doobie** (HikariTransactor) · **Flyway** · **PostgreSQL 16 + pgvector** (double-entry general ledger — `specs/02-accounting-ledger-architecture.md`, ADR-001) · typesafe-config (`Stringy`/`Hardcoded`/`Global` + `ValidatedNel`) · log4cats+logback. OpenTelemetry/Prometheus is a target, not a working server (#10).
- **Auth**: **AWS Cognito** (JWKS validation middleware) — *not* Keycloak.
- **Web**: React 19 · **Vite** · **StyleX** (`defineVars` tokens + `createTheme` themes + `ThemeContext`) · TanStack Query · **hand-written services + Zod** (no generated client) · dinero.js (money) · Vitest + Playwright.
- **Mobile**: Flutter (capture-first companion).
- **Infra target**: AWS **eu-west-1** · **Terraform** (EC2 autoscaling + **NixOS**, ALB, RDS, S3, Cognito, CloudFront) · GitHub Actions is the intended CI authority · packaged as `Universal/packageXzTarball` → S3 `pkgs` → NixOS pull · Secrets Manager (secrets) + SSM (config). The checked-in GitLab pipeline is legacy and the deploy path is not yet production-safe.
- **Dev**: Nix + npins + direnv · `docker-compose` (Postgres 16, LocalStack).

## Repo layout (monorepo)
```
/backend   sbt (start single module; split domain/api/consumer when the agent lands)
/web       Vite + React + StyleX
/mobile    Flutter
/specs     feature specs + master plan + data model
/terraform per-service modules (state in s3, workspaces=env)
README.md  BUILD.md  Kanzen-Platform-Spec.md  CLAUDE.md  SETUP.md
docker-compose.yml  shell.nix  .gitlab-ci.yml (legacy)  .envrc
```

## Backend conventions
- **Current boot**: load+validate config → Flyway → S3-compatible object store → Doobie transactor → primary `:8080` (`/api`, `/docs`, WebSocket) + admin `:9990 /health` → in-process workers/relay. A metrics port is configured but no metrics server is currently started; see roadmap #10. Local defaults use `28080`/`29990` and retain `29464` as an unimplemented configuration placeholder.
- **Endpoints**: define with Tapir, group by domain, serve OpenAPI at `/docs`. **Auth** = Tapir security partial validating the Cognito JWT (cached JWKS) → `Principal`.
- **AuthZ once, centrally**: a shared `Authorizer` (resource/field level none/read/write/admin + property scope, F02); **agent actions take the same path**; **default deny**; **field-level response filtering** (e.g. strip valuations for Manager).
- **DB target**: PKs `uuid default gen_random_uuid()`; timestamps `timestamptz`; **money = integer minor units + ISO currency** (never float); tenant-owned data carries an explicit `tenant_id`; soft deletion where the domain requires it. Legacy `owner_id` semantics and remaining unscoped repositories are tracked in #1/#2.
- **Migrations**: Flyway `V<maj>_<min>_<patch>__desc.sql` in `resources/db/migration`, in the order in `specs/01-data-model.md`. `baselineOnMigrate=true`.
- **Audit invariant**: every meaningful write must produce a transactional audit record and appropriate domain event; corrections are events, never mutations. The current code does not yet enforce this consistently; see #4.
- **Config/secrets**: typed wrappers + `ValidatedNel`; secrets from Secrets Manager, config from SSM; nothing secret in git.
- **Testing**: **weaver-cats + testcontainers-postgresql** (athena pattern); extra rigor for **reconciliation** and **backup/restore**.
- **Integrations** (Gmail, Calendar, GoCardless, Bedrock, Cognito, SES, S3) = isolated adapters behind internal interfaces; **tasks are native, not an integration**.

## Frontend conventions (mirror hyperstore)
- Vite + StyleX: Babel transform (dev) before the React plugin; `@stylexjs/rollup-plugin` (build). Path aliases (`@components`, `@styles`, …).
- **Design tokens** (`src/styles/tokens/*.stylex.ts` via `defineVars`) + **themes** (`src/styles/themes/{light,dark}.stylex.ts` via `createTheme`) + `ThemeContext` (⌘D, localStorage) — port the prototype's variables.
- Build the §16/App-E **component library** first (Card, Pill, SegmentedControl, Tabs, FilterRail, MetaGrid, KvCard, Table, Timeline+EventDot, AgentRibbon, Bar, Modal, Toast, CommandPalette, EmptyState).
- **Data layer**: `src/services/*` + **Zod at boundaries** + TanStack Query; **dinero.js** for money. No OpenAPI-generated client.
- Tests: Vitest (unit) + Playwright (e2e) + axe (a11y).

## Design language (SPEC §16, App. E; prototype in `input/`)
Warm-paper light + dark (⌘D), single indigo accent, 完 mark, tabular money, grouped left nav + ⌘K top bar, agent ribbon wherever the agent acted, restrained motion, calm/butler tone. Apple-grade restraint.

## House rules (invariants — never violate)
- **Kanzen never moves money** (AIS read-only; "Mark paid" records reality; no PIS).
- **Financial & asset creation never auto-commit** — always proposed (agent trust, F27).
- **The general ledger is hidden in the UI** — statements/registers only; raw postings never shown. The books are Postgres double-entry (ADR-001).
- **Source documents are sacred** — immutable originals in S3; OCR is derived/versioned; the agent files to S3, never Drive.
- **Everything is permission- and scope-filtered server-side** — including search, aggregates and NL queries (no leak via totals).
- **Registry/finance is Principal-private** with the documented Manager operational carve-out.

## How to build
- **Milestone by milestone, spec-driven.** Each feature spec is the target contract. Update GitHub issues and the implementation checkpoint when evidence or scope changes; keep `SETUP.md` current as integrations land.
- Define the schema + OpenAPI contract early (the domain model + `specs/01-data-model.md` are the spine).
- Seed the two real properties (Wardian Apt 5206; Singapore) and the real users (Toby, Lorna, Marcia, Siti).
- Implement the hard edge cases on purpose: split receipts/transactions, partial payments, refunds, grouped/structured assets, legacy assets, associated costs, restructures, the list approve→roll-forward cycle, and the catastrophic backup→restore round-trip.

## Common commands (fill in exact targets during F00)
```
docker compose up                           # local stack: web :23020 · api :28080 · pg :25432 · S3 (internal)
docker compose up -d postgres localstack    # just the deps, for host-side sbt run / npm run dev
cd backend && sbt run                       # backend (:28080 api, :29990 health; metrics not yet served)
# Non-standard host ports = the Hypervolt +20000 convention (don't clash with other local Docker stacks).
# Container-internal + prod ports stay conventional (8080/9990); prod pins them via the NixOS EnvironmentFile.
cd backend && sbt scalafmtAll test          # format + test (weaver + testcontainers)
cd web && npm run dev | build | test        # Vite + StyleX web
cd mobile && flutter run                     # Flutter companion
cd terraform/kanzen && terraform workspace select staging && terraform plan
```
