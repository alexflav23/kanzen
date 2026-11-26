# Kanzen — Operator Setup & External Inputs

**The single place that tracks operator-provided inputs** — AWS resources,
third-party accounts, API credentials, DNS, and manual configuration. It does not
claim those inputs alone make Kanzen deployable or production-ready; engineering
gaps live in the checkpoint/GitHub roadmap. This is a **living document**: every
feature spec that needs an external input adds its requirement here.

> Nothing here is a secret *value* — this lists **what to obtain and where it goes**. Actual secret values live in **AWS Secrets Manager** / **SSM Parameter Store** / **1Password**, never in git.

## Status legend
- 🔴 **Blocking** — needed to run the app at all (M0–M1); nothing works without it.
- 🟡 **Needed before a feature** — required before the named feature can run; not blocking the initial boot.
- 🟢 **Provided / done.**
- ⚪ **Optional / later.**

## Where each input lives
| Kind | Store | Notes |
|---|---|---|
| App **secrets** (DB creds, API keys, OAuth client secrets) | **AWS Secrets Manager** | `{env}/kanzen/...` (mirrors Hypervolt) |
| App **config** (non-secret: IDs, hosts, flags) | **AWS SSM Parameter Store** | `/{env}/kanzen/*` |
| **CI/CD** values (deploy role, CloudFront IDs) | **GitHub Actions environments/secrets** | target home for this GitHub repository; the legacy `.gitlab-ci.yml` is not a production gate |
| Household **credentials** (bank logins, vault contents) | **1Password** | referenced by name only; Kanzen never stores them |
| **Local dev** | `.env` via **direnv** + `docker-compose` | `.env.example` generated in F00 |

> **The Terraform module (`terraform/kanzen`) declares much of the intended wiring, but it has not been apply-proven:**
> - **`config.tf`** declares SSM parameters under `/kanzen/${env}/…` derived from Terraform resources — Cognito values, DB URL, S3 bucket, and public base URL. The code contains an `HttpJwks` path, but the full provision → boot → authenticate chain remains to be proven in #11/#26.
> - **`secrets.tf`** creates the Secrets-Manager entries: a generated `blob-secret`, the `db-password` (from a sensitive var), and **empty containers** for the operator-supplied integration creds (`ses-config`, `gocardless-token`) to fill out-of-band.
> - The IAM role grants the app read access to these prefixes and the Terraform tree validates locally. The current pipeline/deploy files are **not yet a trustworthy production path**: real-stack E2E is [#8](https://github.com/alexflav23/kanzen/issues/8), versioned rollout/rollback is [#9](https://github.com/alexflav23/kanzen/issues/9), and storage wiring is [#7](https://github.com/alexflav23/kanzen/issues/7). Production launch still requires engineering as well as operator-provided values.

---

## A. Minimum to get the app running (M0–M1)
The must-haves to boot locally and stand up the first deployed environment. (Local dev needs far less — Docker Compose covers Postgres + LocalStack/S3; auth runs in dev-mode. The general ledger is **Postgres double-entry**, ADR-001 — TigerBeetle was dropped, so no separate ledger infra.)

| # | What | Why | Your action | 🔴/🟡 |
|---|---|---|---|---|
| A1 | **AWS account + dedicated deployment identity/profile**, region **eu-west-1** | All infra | Choose and record the Kanzen account ID and least-privilege deployment identity; no usable profile is proven by this repo | 🔴 |
| A2 | **Terraform remote state** — S3 state bucket + deployment identity | IaC | Choose and create the reviewed state bucket/locking convention; current docs/config examples disagree and must be reconciled in #26 | 🔴 |
| A3 | **GitHub Actions** environments, CI variables, suitable runners, and credentials for private Terraform modules | CI/CD, IaC modules | Configure protected environments, AWS OIDC/deploy role, module access, and the pipeline tracked in #8/#9 | 🔴 |
| A4 | **VPC + ALB topology** | Networking | Current Terraform declares a dedicated VPC/ALB while older plans assumed shared Hypervolt infrastructure; decide and reconcile under #26 | 🔴 |
| A5 | **RDS PostgreSQL 16** + **pgvector** enabled | Domain DB + learned categorisation | Declared by Terraform; confirm sizing/extensions and prove migration/runtime compatibility in #26 | 🔴 |
| A6 | **S3 buckets** — environment-specific documents and release packages | App + documents + deploy artifacts | Declared by Terraform; prove credentials, URL wiring, versioning/immutability, and lifecycle in #7/#26 | 🔴 |
| A7 | **Domain `kanzen.family`** + `app.kanzen.family`, **Route53** zone, **ACM** certs (incl. us-east-1 for CloudFront) | Web app, auth, email | Confirm domain ownership + DNS control | 🔴 |
| A8 | **AWS Cognito user pool** (target: TOTP MFA enforced) | Sign-in (F01) | Declared by Terraform; prove pool policy, principal bootstrap, token claims, and live login under #11/#26 | 🔴 |
| A9 | **AWS SES** — verify `kanzen.family` (DKIM/SPF/DMARC), request **production access**, verified from-address (`no-reply@kanzen.family`) | Invites, reminders | Add DNS records; request SES prod access | 🔴 (for invites) |
| A10 | ~~TigerBeetle instance~~ — **dropped (ADR-001)**; the general ledger is Postgres double-entry on RDS (A5) | Ledger (F18) | **None** — no separate ledger infra to provision | 🟢 |
| A11 | **Durable cross-instance event transport** — Apache Pulsar is the current target, but no local Compose service or deployed cluster is wired | Event queue / notifications / realtime (F34/F48) | Decide/provision the transport and replace the in-process relay under #15; no input is needed for the current single-instance sandbox | 🟡 |
| B6+ | **APNs + FCM** keys now needed for **push notifications** (F34), earlier than just mobile | Notifications (F34) + mobile (F31) | Create Firebase (FCM) + Apple APNs auth key | 🟡 F34 |

---

## B. Per-integration inputs (by feature)

### B1. Auth — Cognito + identity providers + Demo Mode (F01, `DEC-002`, `DEC-010`, `DEC-011`)
- **Cognito user pool** (A8) with **TOTP MFA** enforced (`SRP` + `TOTP`). → SSM: `COGNITO_USER_POOL_ID`, `COGNITO_REGION`, `COGNITO_JWKS_URI`, app client IDs (`#11`).
- **Google Workspace sign-in** — a **Google OAuth 2.0 client** (Google Cloud Console, for `kanzen.family`): **client ID + secret** + authorised redirect URIs → configured as a Cognito Hosted UI IdP (`VITE_COGNITO_HOSTED_URL`). *(Your action.)* 🟡 F01 (`#11`)
- **Sign in with Apple** — Apple Developer: **Services ID, Team ID, Key ID + `.p8` private key** configured on the shared Cognito Hosted UI for both Web and Flutter (`DEC-011`). *(Your action.)* 🟡 F01 (`#11`, `#23`)
- **Passkeys / WebAuthn** — explicitly dispositioned as a **post-M4 non-blocking enhancement** (`DEC-010`; native Cognito WebAuthn toggle once `#11`/`#26` are live). ⚪ post-M4
- **Local / evaluation Demo Mode (`DEC-002`)** — resolved: `KANZEN_ENV=local` (or `KANZEN_DEMO_MODE=true`) enables `POST /api/dev/token` strictly isolated to the `'default'` sample household, coexisting cleanly alongside real Cognito/workspace accounts. Keep `KANZEN_DEMO_MODE` unset in production. 🟢

### B2. Email — SES (F01, F11)
- Domain verification + DKIM/SPF/DMARC, production access, from-addresses (A9). 🔴/🟡

### B3. Google Workspace service account — Gmail agent + Calendar (F07, F25)
- A **Google Cloud project** + **service account** with **domain-wide delegation** for `kanzen.family`; enable **Gmail API** + **Calendar API**; authorise scopes (Gmail read on the operational mailboxes, Calendar) in the Workspace Admin console; provide the **SA key** (or Workload Identity). *(Workspace super-admin action.)* 🟡 F07/F25
- **Five operational mailboxes** must exist as real Gmail mailboxes/groups: `deliveries@`, `accounts@`, `house@`, `vendors@`, `concierge@` `@kanzen.family`. *(Your action.)* 🟡 F25
- **Calendars**: a shared household calendar + per-property calendars; provide/identify calendar IDs. 🟡 F07

### B4. LLM — Amazon Bedrock (F13, F25, F27)
- Enable **Bedrock model access** in **eu-west-1** for **Claude** (agent + multimodal OCR) **and** **Amazon Titan Text Embeddings V2** (`DEC-055`) for learned categorisation & semantic search; IAM role for the app. *(Account action — some models need an access request.)* 🟡 F13/F17 (`#14`, `#17`, `#39`)

### B5. Open banking — GoCardless Bank Account Data, AIS (F12, `DEC-003`)
- Sign up for **GoCardless Bank Account Data**; create **Secret ID + Secret Key** (sandbox **and** live); set redirect URI `https://app.kanzen.family/banking/callback`; confirm commercial tier/limits for a private household. *(Your action.)* → Secrets Manager. 🟡 F12 (`#13`)
- Connects: **Amex**, **Revolut**, **Coutts**, other UK banks (read-only).
- **Singapore** open-banking — **dispositioned (`DEC-003`)**: launch uses universal CSV import + manual/statement workflow (`#13`); direct Finverse/SGFinDex connector is an explicit non-goal for M1–M4, reconsidered post-UK GoCardless launch. ⚪ post-M4

### B6. Push notifications — FCM + APNs (F06 reminders, F31 mobile)
- **Firebase project** (FCM service account/key) + **Apple APNs auth key** (`.p8`, Key ID, Team ID). *(Your action.)* ⚪/🟡 F31; the alternative email-delivery path is also a stub until #15.

### B7. 1Password (reference only)
- Vault **names** for Wardian / Singapore (and payment-method display metadata). Kanzen stores names only — never credentials. *(Your action.)* ⚪

### B8. Mobile app store (F31)
- **Apple Developer** account (app signing, APNs, Sign in with Apple); **Google Play** if Android. ⚪ later

---

## C. Master checklist (consolidated)
| ID | Item | For | Where it goes | Status |
|---|---|---|---|---|
| A1 | AWS account + eu-west-1 profile | all | — | 🔴 ☐ |
| A2 | Terraform state bucket + deployment identity | IaC | — | 🔴 ☐ |
| A3 | GitHub Actions environments + CI vars + module credentials | CI/CD | GitHub | 🔴 ☐ |
| A4 | VPC + ALB topology decision | network | Terraform | 🔴 ☐ |
| A5 | RDS PG16 + pgvector | DB | Terraform | 🔴 ☐ |
| A6 | S3 documents + release buckets | storage | Terraform | 🔴 ☐ |
| A7 | Domain + Route53 + ACM | web/auth/email | DNS | 🔴 ☐ |
| A8 | Cognito user pool (MFA) | F01 | Terraform/SSM | 🔴 ☐ |
| A9 | SES domain verify + prod access | F01/F11 | DNS/SES | 🔴 ☐ |
| A10 | ~~TigerBeetle host~~ — dropped (ADR-001); GL on RDS Postgres | F18 | — | 🟢 n/a |
| A11 | Durable cross-instance event transport (Pulsar target) | F34/F48 | Infrastructure + app config | 🟡 ☐ |
| B1a | Google OAuth client (sign-in) | F01 | Secrets Manager | 🟡 ☐ |
| B1b | Apple Sign in (Services ID + key) | F01 | Secrets Manager | 🟡 ☐ |
| B3a | Google service account + DWD + APIs | F07/F25 | Secrets Manager | 🟡 ☐ |
| B3b | 5 operational mailboxes | F25 | Workspace | 🟡 ☐ |
| B3c | Calendars (household + per-property) | F07 | SSM | 🟡 ☐ |
| B4 | Bedrock model access (Claude + embeddings) | F13/F25 | AWS console/IAM | 🟡 ☐ |
| B5a | GoCardless BAD credentials | F12 | Secrets Manager | 🟡 ☐ (`#13`) |
| B5b | Singapore OB provider (`DEC-003`: CSV/manual for M1–M4; Finverse/SGFinDex post-UK AIS) | F12 | — | 🟢 decided (`DEC-003`) |
| B5c | **FX rate provider** (`DEC-134`: **ECB daily reference rates**, keyless) + daily fetch | F37 currencies | App config (`#16`) | 🟢 decided (`DEC-134`) |
| B6 | FCM + APNs keys | F06/F31 | Secrets Manager | ⚪ ☐ |
| B7 | 1Password vault names | finance/property | SSM/config | ⚪ ☐ |
| B8 | Apple Developer / Google Play | F31 | — | ⚪ ☐ |

---

## D. Product & architectural decisions (resolved in `specs/03-decision-register.md`)
Every historical open question across `F00`–`F48` has been formally dispositioned in
[`specs/03-decision-register.md`](specs/03-decision-register.md) ([#38](https://github.com/alexflav23/kanzen/issues/38)):
- **Singapore open-banking** (`F12`, `DEC-003`) — universal CSV import + manual/statement workflow for launch (`#13`); Finverse/SGFinDex evaluated post-UK GoCardless AIS.
- **Apple Sign in & Passkeys** (`F01`, `DEC-010`, `DEC-011`) — Google + Apple OIDC shared on Cognito Hosted UI for Web & Flutter (`#11`, `#23`); Passkeys deferred post-M4.
- **Cognito + local Demo Mode** (`F00`/`F01`, `DEC-002`) — Cognito `HttpJwks` + isolated `KANZEN_DEMO_MODE` (`'default'` sample tenant only).
- **Canonical category tree & global brands** (`F04`/`F22`, `DEC-021`) — 8 canonical verticals seeded per tenant; global `brands` + tenant-scoped `brand_usage`.
- **Document hard-immutability** (`F05`, `DEC-004`) — conditional write-once (`If-None-Match: "*"`) + S3 bucket versioning & Object Lock Governance/Compliance alignment (`#7`, `#6`).
- **Theme language** (`F00`/`F47`, `DEC-006`) — 3-mode StyleX system (`kanzen` default, `light`, `dark`).

---

## E. Launch Readiness Checklist & Owner Disposition ([#26](https://github.com/alexflav23/kanzen/issues/26))

Every `SETUP.md` item in Sections A–C has an explicit owner, rehearsal verification evidence, and launch disposition recorded below. Automated local/staging verification runs via `./scripts/rehearse-release.sh` (which exercises Terraform validation, `/health` + `/ready` + `/metrics`, tenant bootstrap, `/api/me`, S3 write-once document upload/download via signed API URLs, and encrypted backup/validate/dry-run/restore).

| ID | Item | Owner | Rehearsal / Code Proof | Launch Disposition (`2026-11-26`) |
|---|---|---|---|---|
| **A1** | AWS account (`eu-west-1`) & deploy IAM role | **Principal / Ops** | `terraform/kanzen/versions.tf`, `.github/workflows/deploy.yml` (`AWS_DEPLOY_ROLE_ARN` OIDC) | Operator supplies `AWS_DEPLOY_ROLE_ARN` in GitHub `staging`/`prod` Environments at first live AWS apply (zero paid resources created automatically). |
| **A2** | Terraform S3 remote state (`kanzen-tfstate`) | **Principal / Ops** | `terraform/kanzen/versions.tf` (`backend "s3"`, `use_lockfile = true`, workspace-isolated) | Validated via `terraform validate`; operator creates `s3://kanzen-tfstate` once before first `deploy.yml` run. |
| **A3** | GitHub Actions environments & required checks | **Engineering / Ops** | `.github/workflows/ci.yml` (6 required checks), `.github/workflows/deploy.yml`, `.gitlab-ci.yml` retired (`#8`, `#9`) | **Ready** — CI & ordered rollback-safe deploy pipelines committed and verified. |
| **A4** | Dedicated VPC + ALB topology | **Engineering** | `terraform/kanzen/network.tf`, `compute.tf` (`:8080` API, `:9990 /ready`, `:9464 /metrics`) | **Decided & Validated** — Dedicated per-workspace VPC + ALB adopted (`terraform validate` green). |
| **A5** | RDS PostgreSQL 16 + `pgvector` | **Engineering / Ops** | `terraform/kanzen/data.tf`, Flyway migrations, Testcontainers PG16 ITs | **Ready** — Encrypted Multi-AZ (prod) RDS PG16 declared; schema & `pgvector` verified in CI/local Docker. |
| **A6** | S3 `documents` (Object Lock) + `pkgs` buckets | **Engineering** | `terraform/kanzen/data.tf` (`GOVERNANCE` retention + versioning), `S3ObjectStore.scala` (`#7`) | **Ready** — Write-once conditional puts + Object Lock + instance-role `DefaultCredentialsProvider` aligned. |
| **A7** | `kanzen.family` Route 53 + ACM (`eu-west-1` & `us-east-1`) | **Principal / Ops** | `terraform/kanzen/dns.tf`, `cloudfront.tf`, `config.tf` (`api.<domain_name>`) | Operator confirms GoDaddy → Route 53 NS delegation before first `terraform apply`. |
| **A8** | Cognito user pool (TOTP MFA `ON`, Web + Mobile PKCE) | **Engineering / Ops** | `terraform/kanzen/cognito.tf`, `Principals.scala`, `cognito.ts`, `cognito_pkce_auth.dart` (`#11`, `#23`) | **Ready** — TOTP MFA enforced, auto-provisioning & revocation verified in ITs/Vitest/Flutter. |
| **A9** | AWS SES domain verification & prod access | **Principal / Ops** | `terraform/kanzen/compute.tf` (`ses:SendEmail`), `terraform/kanzen/secrets.tf` (`ses-config`), `#15` | Operator verifies `kanzen.family` DKIM/SPF/DMARC in SES `eu-west-1` and fills `kanzen/<env>/ses-config`. |
| **A10** | General ledger storage | **Engineering** | `ADR-001` (`DEC-001`), PostgreSQL `gl_accounts`/`gl_transactions`/`gl_splits` | **Closed (No separate infra)** — Runs on RDS PostgreSQL 16 (`A5`). |
| **A11** | Cross-instance realtime & event transport | **Engineering** | PostgreSQL `event_outbox` + `LISTEN/NOTIFY` cross-instance bridge (`#15`, `DEC-127`) | **Decided** — Uses RDS PostgreSQL `LISTEN/NOTIFY` + durable `event_outbox` (no external Pulsar cluster required at household scale). |
| **B1a** | Google Workspace OAuth 2.0 client (SSO) | **Principal** | `terraform/kanzen/cognito.tf` (`aws_cognito_identity_provider.google`), `DevLogin.tsx` | Optional at boot; supply `google_oauth_client_id`/`secret` tfvars when enabling Google SSO (`#11`). |
| **B1b** | Sign in with Apple (`Services ID` + `.p8`) | **Principal** | `terraform/kanzen/cognito.tf` (`aws_cognito_identity_provider.apple`), `DEC-011` | Optional at boot; supply `apple_*` tfvars when enabling Apple SSO on Web + iOS (`#11`, `#23`). |
| **B3a–c** | Google Workspace SA + DWD + 5 mailboxes + Calendars | **Principal** | `Settings -> Integrations` Workspace card, live Gmail/Calendar/Drive adapters (`#12`, `#27`, `#39`) | Feature-gated — connect per workspace in `Settings -> Integrations` once Workspace Admin delegates scopes. |
| **B4** | Amazon Bedrock (`eu-west-1` Claude + Embeddings) | **Principal / Ops** | Receipt OCR (`#14`), Email classifier (`#39`), Semantic retrieval (`#17`) | Feature-gated — enable Bedrock model access in AWS Console `eu-west-1`; deterministic fallback active locally. |
| **B5a** | GoCardless Bank Account Data (AIS) | **Principal** | `secrets.tf` (`gocardless-token`), live AIS + universal CSV import (`#13`) | Feature-gated — populate `kanzen/<env>/gocardless-token` for live UK feeds; CSV import works immediately with zero external keys. |
| **B5b** | Singapore Open Banking | **Principal / Eng** | `DEC-003` (`specs/03-decision-register.md`), CSV import (`#13`) | **Dispositioned (`DEC-003`)** — Launch on universal CSV/statement workflow; Finverse/SGFinDex reconsidered post-UK AIS. |
| **B5c** | Daily & historical FX rates + quotes | **Engineering** | `DEC-134`, ECB keyless reference feed + market quotes (`#16`) | **Ready (No operator key required for ECB FX)** — Keyless ECB feed + audited manual overrides. |
| **B6** | FCM + APNs push credentials | **Principal** | `PushNotificationManager` (`#23`) + APNs/FCM transport (`#15`) | Optional until mobile store distribution (`B8`); populate Secrets Manager when distributing builds. |
| **B7** | 1Password vault display names | **Principal** | `Settings -> Preferences` (`tenant_preferences.onepassword_vaults`) | **Ready** — Editable live in `Settings -> Preferences` (names only; never secrets). |
| **B8** | Apple Developer & Google Play accounts | **Principal** | `mobile/` Flutter app (`29/29` tests passing, `#23`) | Post-staging distribution step when publishing native binaries to TestFlight / Play Internal Track. |

---

*Last reconciled on `2026-11-26` (`d7b7ad5`). Local development binds Web `:23020`, API `:28080`, Admin `:29990`, PostgreSQL `:25432`, and LocalStack S3 `:24566`, with isolated `KANZEN_DEMO_MODE` alongside optional live Cognito config. Complete the milestones in [`specs/00-implementation-checkpoint.md`](specs/00-implementation-checkpoint.md) before production launch.*
