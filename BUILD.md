# Kanzen — build and implementation status

> Current as of **2026-08-12**, audited at commit `1b591d0` on branch `build`.
> The authoritative status assessment is
> [`specs/00-implementation-checkpoint.md`](specs/00-implementation-checkpoint.md).

## Current verdict

Kanzen is a **broad local sandbox alpha**. It is no longer a disconnected set of
mock screens: the web and mobile clients call a substantial Tapir/Doobie/Postgres
backend, and the deepest household, asset, property, finance, wealth, and
collaboration workflows are usable against local seeded data.

It is **not production-ready**. Tenant isolation is incomplete in long-tail
repositories, audit/event coverage is inconsistent, backup is partial, production
deployment has known correctness gaps, and most external services still use
deterministic adapters.

Do not use `Done (sandbox)` to mean production completion. The project now uses
the status vocabulary in the checkpoint: **implemented (sandbox)**, **partial**,
**adapter seam only**, **spec only**, and **production-ready**.

## What is implemented

- Backend boot/config, Flyway migrations, Doobie/PostgreSQL, Tapir/OpenAPI,
  Cognito-style JWT validation, default-deny RBAC, impersonation, and S3-compatible
  object storage.
- Deep asset registry, Property Bible, documents, people/vendors, tasks, lists,
  calendar, inbox/chat/comments, and notification workflows.
- Bills, recorded payments, expenses/approvals, budgets, bank transaction records,
  receipt records, reconciliation suggestions, tax estimates, double-entry ledger,
  entities, investment lots/FIFO, net worth, and statements.
- 29 routed web pages backed by service modules. Unknown paths—not named product
  routes—use the `Coming soon` fallback.
- A Flutter companion with API-backed screens and a real session/client layer.

The detailed capability matrix and the distinction between working slices and
semantic shells are in the [implementation checkpoint](specs/00-implementation-checkpoint.md).

## Critical gaps

- Complete tenant isolation and prove it across every tenant-owned domain:
  [#1](https://github.com/alexflav23/kanzen/issues/1),
  [#2](https://github.com/alexflav23/kanzen/issues/2), and
  [#3](https://github.com/alexflav23/kanzen/issues/3).
- Enforce audit records and transactional events for every meaningful write:
  [#4](https://github.com/alexflav23/kanzen/issues/4).
- Replace the five-table backup with a complete encrypted relational-and-blob
  round trip: [#6](https://github.com/alexflav23/kanzen/issues/6).
- Repair production S3, CI/E2E, deployment, and observability:
  [#7](https://github.com/alexflav23/kanzen/issues/7)–[#10](https://github.com/alexflav23/kanzen/issues/10).
- Replace live-service stubs and complete authentication provisioning:
  [#11](https://github.com/alexflav23/kanzen/issues/11)–[#17](https://github.com/alexflav23/kanzen/issues/17).

The long-tail feature, quality, staging, Drive, reporting, and spec-decision work
found in the reconciliation pass is tracked in
[#24](https://github.com/alexflav23/kanzen/issues/24)–[#39](https://github.com/alexflav23/kanzen/issues/39).

## Verification snapshot

The 2026-08-12 audit produced the following local evidence:

| Surface | Result |
|---|---|
| Web production build | passed |
| Web unit tests | 176 passed in 52 files |
| Flutter analysis | clean |
| Flutter tests | 17 passed |
| Scala formatting | passed |
| Backend compile | passed |
| Backend tests | 294 passed; 101 Testcontainers tests could not start because Docker was unavailable |
| Terraform format + validate | passed |
| Playwright | 133 tests declared; not run because the live backend/database stack was unavailable |

These counts are a dated observation, not a permanent project claim. The
Docker-backed and browser suites must run in CI before a production-readiness
claim; that work is tracked in [#8](https://github.com/alexflav23/kanzen/issues/8).

## Run it

```bash
# Local dependencies
docker compose up -d

# Backend (:28080, OpenAPI at /docs)
cd backend
sbt test
sbt run

# Web (:23020 in the local convention)
cd web
npm install
npm test -- --run
npm run build

# Browser tests require the migrated/seeded DB, backend, and web app to be running
npx playwright install chromium
npm run e2e

# Mobile
cd mobile
flutter analyze
flutter test

# Infrastructure syntax/shape
cd terraform/kanzen
terraform fmt -check -recursive
terraform init -backend=false
terraform validate
```

## Project tracking

Work is tracked in [GitHub issues](https://github.com/alexflav23/kanzen/issues)
and four [milestones](https://github.com/alexflav23/kanzen/milestones):

1. Trustworthy Multi-Tenant Alpha
2. Production-Ready Core
3. Live Integrations Beta
4. Workflow & Mobile Depth

When a change materially alters a capability or closes one of the recorded gaps,
update the checkpoint and the relevant feature spec in the same pull request.
