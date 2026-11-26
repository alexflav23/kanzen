# Kanzen

Kanzen is a private family-office, asset-registry, and household-operations platform.
The repository is a **broad local sandbox alpha** (reconciled `2026-11-26` at `d7b7ad5`):
substantial web, mobile, Tapir API, and PostgreSQL-backed workflows run end to end
locally, but production hardening and live external integrations remain tracked on the
roadmap.

## Canonical entry points

- [`BUILD.md`](BUILD.md) — current-state verdict, local port map, and build/test commands.
- [`specs/00-implementation-checkpoint.md`](specs/00-implementation-checkpoint.md) —
  authoritative capability matrix, critical gaps, and full `F00`–`F48` (`+ W9.4b-iii`)
  acceptance-scenario traceability ([#5](https://github.com/alexflav23/kanzen/issues/5)).
- [`specs/03-decision-register.md`](specs/03-decision-register.md) — binding product &
  architectural decisions (`DEC-001`–`DEC-160`, closing [#38](https://github.com/alexflav23/kanzen/issues/38)).
- [`specs/01-data-model.md`](specs/01-data-model.md) — live PostgreSQL schema inventory
  (`V1_0_0`–`V4_13_0`, `108` tables) vs scheduled target tables.
- [GitHub issues (`#1`–`#39`)](https://github.com/alexflav23/kanzen/issues) and
  [milestones (`M1`–`M4`)](https://github.com/alexflav23/kanzen/milestones) — executable
  engineering backlog.
- [`specs/README.md`](specs/README.md) — document authority order across specs, build
  history, and design references.
- [`SETUP.md`](SETUP.md) & [`DEPLOY.md`](DEPLOY.md) — operator inputs and staging
  deployment sequence.

## Key local conventions

- **Ports (`+20000` local convention):** Web `:23020` · API `:28080` (`/api`, `/docs`, `/api/ws`) · Admin health `:29990` (`/health`) · PostgreSQL 16 `:25432` · LocalStack S3 `:24566`.
- **Themes (`DEC-006`):** 3-mode StyleX system — `kanzen` (signature obsidian & brushed champagne-gold, default), `light` (archival warm paper), and `dark` (midnight slate), cycled via `⌘D`.
- **Authentication (`DEC-002`):** AWS Cognito (SRP + enforced TOTP MFA + Google/Apple OIDC via Hosted UI; full provisioning in [#11](https://github.com/alexflav23/kanzen/issues/11)) alongside an isolated local **Demo Mode** (`KANZEN_DEMO_MODE`, restricted to the pre-seeded `'default'` sample household).

Do not infer production readiness from a feature spec, a historical `Done (sandbox)`
journal note, a Terraform declaration, or an adapter trait. Verify spec/schema
traceability anytime with `python3 scripts/check_spec_traceability.py`.
