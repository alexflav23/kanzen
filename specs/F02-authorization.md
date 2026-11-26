# Feature F02 — Authorization: policy engine, custom roles & property scope

| | |
|---|---|
| **Feature ID** | F02 |
| **Milestone** | M1 |
| **Domain** | Identity |
| **Status** | ✅ Spec written — **Implemented (sandbox)** (reconciled 2026-11-26; see [`00-implementation-checkpoint.md`](00-implementation-checkpoint.md)) |
| **Depends on** | F01 |
| **Spec references** | SPEC §4, §13; `input/views/stubs.jsx` (`PermissionsMatrix`) |

> **Decisions (this feature):** **full resource/field-level RBAC** (a general policy engine, not just a module matrix) and **Principal-definable custom roles** (the four spec roles ship as seeded, editable defaults). Levels remain **none/read/write/admin**. Property scope is an **independent dimension**.

> **Implementation checkpoint (2026-11-26): Implemented (sandbox).** Central `Authorizer`, `permission_rules` (with per-grant `property_ids` in `V4_12_0`, [`DEC-014`](03-decision-register.md)), `F02v2` composable sets/roles/teams, field-level valuation stripping ([`DEC-016`](03-decision-register.md)), lockout guard, and audited impersonation are live. Exhaustive long-tail repository tenant/scope enforcement and centralized audit emission remain in [#1](https://github.com/alexflav23/kanzen/issues/1), [#2](https://github.com/alexflav23/kanzen/issues/2), and [#4](https://github.com/alexflav23/kanzen/issues/4).

---

## 1. Purpose & user value
A precise, auditable authorization layer that lets the Principal grant exactly the right access — down to individual sensitive fields (the Manager can run operational Finance but never see valuations, the ledger, or bank balances) — and define new roles as the household evolves. Enforced identically for humans and the email agent, server-side, default-deny. This is the guarantee behind "the registry is Principal-private."

## 2. Roles & permissions
- **Principal** (or any role with `admin` on the `settings.permissions` resource): create/edit/delete roles, edit permission rules, assign roles + property scope to users.
- **Everyone**: may read **their own** effective permissions (`GET /api/me/permissions`) so the UI can hide/disable what they can't do.
- **Self-lockout guard**: an admin cannot remove the last `admin`-on-`settings.permissions` grant from the system, nor strip their own admin in a way that leaves no administrator.

## 3. Data model
`V1_2_0__authz.sql` (and alters F01's `users`):

- **`roles`** — `id uuid pk`, `name text unique`, `description text`, `is_system bool` (the four seeded roles), `created_by uuid`, `created_at`, `updated_at`, `deleted_at null`.
- **`permission_rules`** — `id uuid pk`, `role_id uuid → roles`, `resource text`, `field text null` (null = resource-level; non-null = field-level override), `level text check ('none','read','write','admin')`, `updated_at`. Unique `(role_id, resource, field)`.
- **`users`** alter: add `role_id uuid → roles` (backfill from F01's `users.role` text by name, then keep `role` as a denormalised label or drop). Add `property_scope text check ('all','scoped') default 'all'`.
- **`property_scopes`** (from F00 scaffold) — `(id, user_id → users, property_id → properties)`. Rows present only when `property_scope = 'scoped'`.
- **Resource catalog** (code-level, exposed via API for the UI; optionally a `resources` reference table): the protected resource types, each with `module` (nav group), optional `parent`, and a list of **sensitive fields**. Examples:
  - `asset` (module Inventory) — sensitive fields: `market_value`, `insured_value`, `valuation_snapshots`.
  - `bank_account` — sensitive field: `balance`; `bank_transaction`; `ledger` (module Finance, sensitive whole-resource); `payment_method` (field: `last4`).
  - plus `collection`, `receipt`, `bill`, `bill_payment`, `budget`, `approval`, `expense`, `document`, `property`, `room`, `vendor`, `person`, `employment_record`, `list`, `task`, `calendar`, `maintenance`, `inbox`, `insights`, `backup`, `settings`, `settings.permissions`, `audit`, `user`.

### Seeded default roles (as rule sets)
- **Principal** — `admin` on `*` (all resources + sensitive fields).
- **Manager** — `write` on operational resources (`property`, `room`, `asset`, `receipt`, `document`, `bill`, `bill_payment`, `vendor`, `person` [minus private docs], `list`, `maintenance`, `inbox`, `reconciliation`); **field-deny** (`none`) on `asset.market_value`, `asset.insured_value`, `asset.valuation_snapshots`, `bank_account.balance`; `none` on `ledger`, `budget` read-only, `insights`, `backup`, `settings.permissions`.
- **Staff** — `write` on own `task` + `list` (propose), raise `inbox` issues; `read` on assigned-property `property`/`room` basics; `none` on registry/finance.
- **Property-scoped Manager** — clone of Manager with `property_scope = scoped`; per-grant registry access via rule edits.

## 4. API (Tapir endpoints)
- `GET /api/permissions/resources` — the resource catalog (resources, modules, fields) for the matrix UI.
- `GET /api/permissions/roles` · `POST /api/permissions/roles` (custom) · `PATCH /api/permissions/roles/:id` · `DELETE /api/permissions/roles/:id` (blocked if assigned — must reassign first; system roles cannot be deleted).
- `GET /api/permissions/rules?role=:id` · `PUT /api/permissions/rules` (bulk-save a role's matrix + field overrides; the prototype's Save).
- `POST /api/users/:id/role` · `POST /api/users/:id/scope` (assign role / set `all`|`scoped` + property list) — or via F01's `PATCH /api/users/:id`.
- `GET /api/me/permissions` — the caller's **effective** permission set (resource→level + field denials + scope), for UI gating.

## 5. UI / screens & states
Extends the prototype's `PermissionsMatrix` (Settings → Permissions):
- **Matrix**: modules grouped (as today) → rows are resources; columns are **roles** (incl. an **"+ Add role"** column). Each cell shows the resource-level level (click to cycle none→read→write→admin). A cell with field-overrides shows a small indicator; expanding the row reveals **field rules** (e.g. `asset.market_value`) editable independently.
- **States**: clean / unsaved-changes (count + Save/Reset, as prototype) / saving / error. Legend explains the four levels + the property-scope note (already in the prototype).
- **Role management**: create/rename/describe/delete custom roles; system roles are read-only-name. Deleting a role in use prompts to reassign its users.
- **User assignment** (Settings → People, with F01): set a user's role + property scope (`all` or pick properties).

## 6. Business rules & validation
- **Default deny.** No matching rule → `none`.
- **Most-specific wins.** Field rule overrides resource rule; resource rule overrides parent/module rule.
- **Property scope is independent.** Effective access to an *instance* requires (a) the rule allows the action on the resource/field **and** (b) the instance's `property_id` ∈ the user's scope (or scope = `all`, or the resource is non-property-bound). Registry/finance instances additionally honour `owner_id` (Principal-private) unless a rule grants the role.
- **Field-level read filtering — to the attribute.** Responses pass through a permission-aware serializer that strips any field/attribute the principal cannot `read`; writes to denied fields are rejected. This extends **all the way down**: top-level columns, **JSONB `attributes` keys**, and **F33 custom fields** (which carry a `sensitive` flag). So a rule can grant `write` on `asset` + `asset_event` (do maintenance, log a service) while **denying `read` on `asset.acquisition_cost`/`market_value`/`insured_value`** — **a person services an item without ever seeing its price.** A dedicated **"Maintenance" role** (or a scoped vendor/guest) is exactly this: operational write, price/valuation attributes denied.
- **`write` implies `read`; `admin` implies `write` + delete.**
- **Agent principal.** The email agent runs as a `system` principal bound to an **Agent role** (seeded) and goes through the *same* `Authorizer`; financial auto-execute remains blocked at the agent layer (F27) regardless.
- **Self-lockout guard** (see §2).
- **Audit** every role create/edit/delete, rule change, and assignment.

## 7. Integrations / external systems
- **Cognito `PreTokenGeneration`** (from F01) injects `role_id` (and optionally a small scope hint) into the JWT so the backend can resolve permissions without an extra round-trip; the DB remains the source of truth (rules can change mid-token, so enforcement re-reads rules, cached briefly).
- No external systems beyond Cognito.

## 8. Edge cases
- **Rule change mid-session** → enforcement re-reads current rules (short TTL cache); the affected user's next request reflects it; no stale-permission writes.
- **Custom role deleted while assigned** → blocked; must reassign users first.
- **Field denied but needed by an aggregate** (Insights sums valuations) → aggregates run under the *requesting* principal; a Manager's Insights excludes denied dimensions or 403s the valuation widgets (don't leak via totals).
- **Scoped user querying a global (no-property) record** → allowed only if a rule grants it; property filter skipped for non-property-bound resources.
- **Conflicting rules at same specificity** → deterministic precedence (deny > admin > write > read) to fail safe.
- **Last administrator** → cannot be demoted/suspended (guard + clear error).
- **New resource/field added by a later feature** → defaults to `none` for all non-Principal roles until a rule is added (safe-by-default); migration adds the catalog entry.

## 9. Acceptance scenarios (UAT)
Actors per `specs/_acceptance-conventions.md`. Each scenario is automated (§10).

**AC1 — Field-level strip: Manager never sees valuations**  ‹maps: `FieldStripAuthzIT`, web `permissions.spec` valuation-hidden›
- **Given** an asset with `market_value`, `insured_value`, and `valuation_snapshots` set
- **When** Lorna (Manager) calls `GET /api/assets/:id`
- **Then** the response **omits** `market_value`, `insured_value`, and `valuation_snapshots` — those fields are stripped server-side before the response is sent
- **And** Toby (Principal) calling the same endpoint receives all fields including valuations.

**AC2 — Maintenance role: write asset events without seeing cost**  ‹maps: `MaintenanceRoleFieldStripIT`›
- **Given** Toby creates a custom "Maintenance" role with `write` on `asset` and `asset_event` but `none` on `asset.acquisition_cost`, `asset.market_value`, and `asset.insured_value`
- **When** the Maintenance-role user logs a service event via `POST /api/asset-events`
- **Then** the write succeeds and a `sensitive` JSONB custom field is likewise absent from the GET response
- **And** the effective permission set enforces this without a re-login.

**AC3 — Manager denied ledger, bank balances, and permissions settings (negative)**  ‹maps: `ManagerDenyIT`›  *(invariant: ledger hidden in UI; no leak via totals)*
- **Given** Lorna (Manager) is authenticated
- **When** she calls `GET /api/ledger/*`, any bank-balance endpoint, or `GET /api/permissions/roles`
- **Then** all requests return **403**
- **And** no ledger postings or balance figures are included in any aggregate or Insights response visible to her (no leak via totals).

**AC4 — Staff default-deny on Inventory and Finance (negative)**  ‹maps: `StaffDenyIT`, web `permissions.spec` nav-hidden›
- **Given** Marcia (Wardian Staff)
- **When** she calls `GET /api/inventory` or any Finance endpoint
- **Then** she receives **403** on both
- **And** `GET /api/me/permissions` returns a permission set the web app uses to hide the Inventory and Finance nav sections entirely — she never sees those routes.

**AC5 — Staff can raise tasks and list items within their scope**  ‹maps: `StaffWriteAllowedIT`›
- **Given** Marcia (Wardian Staff)
- **When** she creates a list item and a task both scoped to Wardian
- **Then** both are created successfully
- **And** her attempt to perform the same write for Singapore is **denied (403)** — property scope is enforced independently.

**AC6 — Custom role with property scope — Singapore Lead**  ‹maps: `CustomRoleScopeIT`›
- **Given** Toby creates a custom role "Singapore Lead", grants it Manager-like rules, and assigns it to Siti with `property_scope = scoped` (Singapore only)
- **When** Siti calls `GET /api/properties` and `GET /api/assets`
- **Then** she sees **only** Singapore-scoped records
- **And** her request for Wardian data returns **403/404** — existence of Wardian is not leaked.

**AC7 — Rule change takes effect without re-login**  ‹maps: `RuleHotReloadIT`›
- **Given** Lorna's current role grants `read` on `budget`
- **When** Toby revokes that grant via `PUT /api/permissions/rules`
- **Then** Lorna's very **next request** to `GET /api/budgets` is **denied (403)** — no re-login required; the rule cache invalidates within the configured TTL
- **And** the rule change is audited with before/after state.

**AC8 — Self-lockout guard: cannot remove the last admin**  ‹maps: `LastAdminGuardIT`›
- **Given** Toby is the only user with `admin` on `settings.permissions`
- **When** he attempts to demote himself or delete the last `admin` grant on `settings.permissions`
- **Then** the request is **rejected** with a clear error — the guard prevents a no-administrator state
- **And** no `permission_rules` row is mutated.

**AC9 — Agent principal follows the same Authorizer path**  ‹maps: `AgentAuthzIT`›
- **Given** The Agent acts as a `system` principal with an Agent role (seeded)
- **When** it attempts a financial auto-execute action (e.g. directly writing a ledger posting)
- **Then** the `Authorizer` denies it — the Agent role does not have `write` on `ledger`
- **And** the Agent's proposals go through the same server-side permission check as any human principal; no bypass path exists.

## 10. Test plan
- **Backend** (weaver + testcontainers-PG): the `Authorizer` truth table (resource/field/level/scope/owner combinations); field-strip serializer (asset for Manager vs Principal); scope filtering (Singapore-scoped user can't read Wardian); default-deny for an unknown resource; precedence/conflict resolution; self-lockout guard; agent-principal path.
- **Web**: Vitest for permission-driven nav/widget gating from `GET /api/me/permissions`; Playwright e2e signing in as Manager vs Principal and asserting the valuation widgets are absent for Manager.
- **Security**: explicit "no leak via aggregates" test; write-to-denied-field rejection.

## 11. Observability & audit
- Audit: role CRUD, rule changes (before/after), role/scope assignments, and **authorization denials** (sampled) for anomaly detection.
- Metrics: denial rate by resource, rule-cache hit rate, per-role active users.
- The `audit_log_entries` (F00) records the actor + change detail; the audit view (Settings) is itself behind `audit:read`.

## 12. Open questions / decisions

1. **Single role vs multi-role union** ([`DEC-013`](03-decision-register.md), `2026-11-26 — Decided & Implemented`) — Users retain primary display `users.role` while supporting multi-role union via `user_roles` and nested `team_roles` (`V2_71_0`) with explicit-deny precedence in `Authz.forUser`.
2. **Property scope shape** ([`DEC-014`](03-decision-register.md), `2026-11-26 — Decided & Implemented`) — Both user/team property scopes (`user_property_scopes`, `team_property_scopes`) and per-grant `permission_rules.property_ids` (`V4_12_0`) / `permission_set_grants.scope` (`V2_71_0`) are supported; full repo verification is tracked in [#1](https://github.com/alexflav23/kanzen/issues/1) and [#2](https://github.com/alexflav23/kanzen/issues/2).
3. **Permission rule-cache TTL** ([`DEC-015`](03-decision-register.md), `2026-11-26 — Decided & Implemented`) — Permissions resolve per request from PostgreSQL (`Authz.forUser`) with zero stale-privilege window, refreshing WebSocket sessions on `user.role_changed`.
4. **Aggregate leakage policy for Manager** ([`DEC-016`](03-decision-register.md), `2026-11-26 — Decided & Implemented`) — Dedicated Principal-private endpoints (`/api/wealth/*`, `/api/valuations/*`, `/api/ledger/*`, `/api/tax/*`) return hard `403`, while shared surfaces (`/api/dashboard`, `/api/insights`, `/api/assets`) strip valuation-derived fields/sub-totals server-side ([#1](https://github.com/alexflav23/kanzen/issues/1), [#2](https://github.com/alexflav23/kanzen/issues/2)).
