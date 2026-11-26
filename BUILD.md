# Kanzen — Build & Implementation Status

> **Last reconciled:** `2026-11-26` at commit `d7b7ad5` on `build`.  
> **Authoritative status & traceability:** [`specs/00-implementation-checkpoint.md`](specs/00-implementation-checkpoint.md) ([#5](https://github.com/alexflav23/kanzen/issues/5)).  
> **Binding decisions:** [`specs/03-decision-register.md`](specs/03-decision-register.md) (`DEC-001`–`DEC-160`, [#38](https://github.com/alexflav23/kanzen/issues/38)).

## Current verdict

Kanzen is a **broad local sandbox alpha**. The React web app, Flutter companion, and
Scala/Tapir/Doobie backend operate against a real PostgreSQL 16 schema (`127` Flyway
migrations, `108` tables — [`specs/01-data-model.md`](specs/01-data-model.md)) and
LocalStack S3 object storage.

It is **not yet production-ready**. Long-tail repository tenant predicates ([#1](https://github.com/alexflav23/kanzen/issues/1), [#2](https://github.com/alexflav23/kanzen/issues/2)),
tenant-safe full backup ([#3](https://github.com/alexflav23/kanzen/issues/3), [#6](https://github.com/alexflav23/kanzen/issues/6)),
centralized transactional audit/event enforcement ([#4](https://github.com/alexflav23/kanzen/issues/4)),
production S3/CI/deploy/observability hardening ([#7](https://github.com/alexflav23/kanzen/issues/7)–[#10](https://github.com/alexflav23/kanzen/issues/10), [#26](https://github.com/alexflav23/kanzen/issues/26)),
and live external adapters ([#11](https://github.com/alexflav23/kanzen/issues/11)–[#17](https://github.com/alexflav23/kanzen/issues/17), [#27](https://github.com/alexflav23/kanzen/issues/27), [#39](https://github.com/alexflav23/kanzen/issues/39))
remain open on the GitHub roadmap.

Always use the checkpoint status vocabulary: **production-ready**, **implemented (sandbox)**,
**partial**, **critical partial**, **adapter seam only**, and **spec only**. Historical
`Done (sandbox)` labels in [`specs/00-master-implementation-plan.md`](specs/00-master-implementation-plan.md)
mean **implemented (sandbox)** at the time of that wave, never production completion.

## What is implemented

- **Foundation, auth & themes:** Flyway, Doobie/PostgreSQL, Tapir/OpenAPI, S3-compatible
  blob storage, 3-mode StyleX theme system (`kanzen` signature obsidian & champagne-gold
  default, `light` archival paper, `dark` midnight slate — `DEC-006`), AWS Cognito SRP +
  TOTP MFA + Hosted UI SSO (`HttpJwks`) coexisting with isolated local **Demo Mode**
  (`KANZEN_DEMO_MODE`, restricted to the `'default'` sample household — `DEC-002`),
  HubSpot-style RBAC builder + per-grant `property_ids`, impersonation, and DB-backed
  `tenant_preferences`.
- **Operations & registry:** Asset registry (8 vertical templates, global brand
  catalogue, photos, move/custody history, lifecycle timeline, valuations, provenance,
  restructure split/merge/undo, groups, collections), Property Bible, Documents, People,
  Vendors, Todoist-grade Tasks & Lists, Month/Week/Day Calendar + signed iCal feeds,
  Collaborative Inbox + `<CollabPanel>` + `/chat` + `seq`-resumable WebSockets.
- **Finance & Private Wealth:** Bills, pay queue, payment methods, expense approvals,
  budgets, bank transaction records + CSV import API, receipts, reconciliation
  suggestions, UK income-tax estimates, PostgreSQL double-entry general ledger (`ADR-001`,
  `DEC-001`), multi-entity books, FIFO investment lots, net worth, and statements.
- **Mobile:** Flutter companion (`mobile/`) with handwritten Dart API/session layer,
  role-trimmed navigation, and six live API-backed screens ([#23](https://github.com/alexflav23/kanzen/issues/23)).

## Local port map (`+20000` convention)

| Service | Host port | Container / Prod port | Notes |
|---|---:|---:|---|
| Web SPA (Vite) | `:23020` | `80` / CloudFront | Runtime-configured via `VITE_*` |
| Primary API + OpenAPI + WS | `:28080` | `:8080` | `/api`, `/docs`, `/api/ws` |
| Admin health server | `:29990` | `:9990` | `/health` (ALB health check); `:29464`/`:9464` metrics pending [#10](https://github.com/alexflav23/kanzen/issues/10) |
| PostgreSQL 16 | `:25432` | `:5432` | Auto-migrated & seeded by Flyway on backend boot |
| LocalStack S3 | `:24566` | `:4566` | Persistent local `kanzen-documents` bucket |

## Run & verify locally

```bash
# 1. Start local infrastructure (Postgres :25432, LocalStack :24566, API :28080/:29990, Web :23020)
docker compose up -d

# Or start only DB + LocalStack when running sbt / Vite directly on the host:
docker compose up -d postgres localstack

# 2. Backend (:28080 API + /docs, :29990 /health)
cd backend
sbt scalafmtCheckAll test
sbt run

# 3. Web (:23020, themes: kanzen / light / dark via ⌘D)
cd web
npm install
npm test -- --run
npm run build

# Browser E2E requires migrated/seeded DB, backend (:28080), and web (:23020) running
npx playwright install chromium
npm run e2e

# 4. Flutter mobile companion
cd mobile
flutter analyze
flutter test

# 5. Infrastructure syntax & spec/schema no-orphan traceability guard
cd terraform/kanzen && terraform fmt -check -recursive && terraform init -backend=false && terraform validate
python3 scripts/check_spec_traceability.py
```

## Project tracking

All open work is sequenced across four [GitHub milestones](https://github.com/alexflav23/kanzen/milestones)
([#1](https://github.com/alexflav23/kanzen/issues/1)–[#39](https://github.com/alexflav23/kanzen/issues/39)):

1. **M1 — Trustworthy Multi-Tenant Alpha** (`#1`–`#5`, `#38`)
2. **M2 — Production-Ready Core** (`#6`–`#11`, `#24`–`#26`)
3. **M3 — Live Integrations Beta** (`#12`–`#17`, `#27`, `#39`)
4. **M4 — Workflow & Mobile Depth** (`#18`–`#23`, `#28`–`#37`)
