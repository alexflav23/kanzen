# Kanzen — Live PostgreSQL Schema & Consolidated Data Model

> **Last reconciled:** 2026-11-26 against Flyway migrations `V1_0_0__baseline.sql` through `V4_13_0__tenant_preferences.sql` (`127` migration files, `108` live tables).  
> **Authority:** Flyway SQL migrations in `backend/src/main/resources/db/migration/` define the physical schema. Current tenant-scoping and audit enforcement gaps are tracked in [`00-implementation-checkpoint.md`](00-implementation-checkpoint.md) ([#1](https://github.com/alexflav23/kanzen/issues/1), [#2](https://github.com/alexflav23/kanzen/issues/2), [#3](https://github.com/alexflav23/kanzen/issues/3), [#4](https://github.com/alexflav23/kanzen/issues/4)); binding schema decisions live in [`03-decision-register.md`](03-decision-register.md) (`DEC-001`, `DEC-004`, `DEC-005`, `DEC-157`).

---

## 1. Core schema invariants & multi-tenancy model (`F45`, `DEC-005`, `DEC-157`)

- **Primary keys & timestamps:** `uuid primary key default gen_random_uuid()` (`pgcrypto` + `citext` enabled in `V1_0_0`); timestamps stored as `timestamptz` (UTC); wall-clock property calendar slots use zone-free `date` + `time` (`V2_83_0`).
- **Monetary & commodity precision (`ADR-001`, `DEC-001`):** Monetary values are stored as `bigint` integer minor units (`*_minor`) paired with an ISO-4217 `currency` code — never floating-point. Share/lot quantities use exact `numeric`.
- **Row-level multi-tenancy (`V4_0_0`–`V4_3_0`, `V4_4_0`–`V4_13_0`):**
  - `tenants` (`V4_0_0`) is the root isolation boundary (`id`, `slug unique`, `name`, `plan`, `status`, `settings jsonb`, `principal_user_id`, `created_at`, `deleted_at`). The pre-seeded sample household lives in isolated tenant `'7e000000-0000-0000-0000-000000000001'` (`slug = 'default'`, used by `KANZEN_DEMO_MODE`, `DEC-002`).
  - `V4_0_0`–`V4_0_2` and `V4_2_0` added `tenant_id uuid not null references tenants(id)` + per-table `*_tenant_idx` indexes across all 54 root domain/audit/index tables, and **`V4_3_0` dropped the database `DEFAULT`** on `tenant_id` so any insert omitting `tenant_id` fails loudly at the database constraint layer rather than silently landing in the demo tenant.
  - **Repository enforcement (`DEC-005`):** Isolation is enforced via explicit parameterized `tenant_id` SQL predicates (`Authz.tenantFilter`) and verified by `TenantNoLeakIT` + CI guards ([#1](https://github.com/alexflav23/kanzen/issues/1), [#2](https://github.com/alexflav23/kanzen/issues/2), [#3](https://github.com/alexflav23/kanzen/issues/3)), deliberately avoiding PostgreSQL session-GUC RLS over async fiber pools.
  - **Global vs tenant-owned tables (`DEC-157`):** Only shared reference tables (`brands`, `currencies`, `fx_rates`, `securities`, `security_prices`) and seeded system role/permission starter definitions are global; `categories`, `tags`, `taxonomies`, `brand_usage`, and all household operational, financial, wealth, inbox, and queue tables are tenant-owned (directly via `tenant_id` or transitively via a tenant-owned parent FK).

---

## 2. Live PostgreSQL table inventory (`V1_0_0`–`V4_13_0`)

### 2.1 Tenancy, onboarding, preferences & Workspace substrate (`F44`–`F46`)

| Table | Introduced / Altered | Tenancy & PK | Key columns & purpose |
|---|---|---|---|
| `tenants` | `V4_0_0` | Root (`id uuid pk`) | `slug unique`, `name`, `plan`, `status`, `settings jsonb`, `principal_user_id → users`. Root household/workspace record (`F45`). |
| `tenant_setup` | `V4_1_0` | `tenant_id uuid pk → tenants` | `steps_done jsonb`, `current_step`, `completed_at`, `updated_at`. Drives the `/onboard` wizard and Dashboard setup banner (`F46`). |
| `tenant_preferences` | `V4_13_0` | `tenant_id uuid pk → tenants` | `approval_threshold_gbp_minor` (`150000`), `approval_threshold_sgd_minor` (`250000`), `display_currency` (`'native'`), `variance_flag_pct` (`15`), `bill_reminder_days` (`5`), `onepassword_vaults text[]`, `updated_at`, `updated_by → users`. Live Settings → Preferences persistence. |
| `workspace_integrations` | `V4_4_0` | `id uuid pk`, `tenant_id not null → tenants` | `domain`, `service_account_email`, `secrets_manager_ref` (private key never stored in Postgres), `authorized_scopes text[]`, `validated_at`, `validation_error`, `created_by → users`, `deleted_at`; `unique(tenant_id, domain)` (`F44`). |
| `workspace_calendar_map` | `V4_7_0` | `id uuid pk`, `tenant_id not null → tenants` | `scope` (`'all'` or property scope), `google_calendar_id`, `direction` (`push\|pull\|two_way`), `unique(tenant_id, scope)` (`F07` Path B / `F44`). |

### 2.2 Identity, enterprise RBAC & scoping (`F01`, `F02`, `F02v2`, `F47`)

| Table | Introduced / Altered | Tenancy & PK | Key columns & purpose |
|---|---|---|---|
| `users` | `V1_1_0`, `V3_9_0`, `V4_0_0`–`V4_3_0`, `V4_12_0` | `id uuid pk`, `tenant_id not null` | `email citext unique`, `display_name`, `role` (primary display role), `status` (`invited\|active\|suspended`), `colour text` (`V3_9_0` F47 avatar glow), `photo_document_id → documents` (`V4_12_0`), `owner_id`, `deleted_at`. |
| `login_identities` | `V1_1_0` | `id uuid pk` (via `user_id → users`) | `user_id`, `provider` (`cognito_native\|google\|apple\|passkey`), `cognito_sub`, `email_at_link`, `last_used_at`, `unique(provider, cognito_sub)`. |
| `roles` | `V1_2_0`, `V2_57_0`, `V2_58_0`, `V2_71_0` | `id uuid pk`, `name unique` | `description`, `is_system`, `parent_role → roles(name)` (`V2_71_0` role inheritance). |
| `permission_rules` | `V1_2_0`, `V4_12_0` | `id uuid pk` | `role_name → roles(name)`, `resource`, `field` (nullable field-strip override), `level` (`none\|read\|write\|admin`), **`property_ids uuid[]`** (`V4_12_0` per-grant property scope; `NULL`/empty = all properties). |
| `user_property_scopes` | `V2_23_0` | PK `(user_id, property_id)` | Restricts scoped users (e.g. Siti → Singapore) to specific `properties` (`F02`). |
| `permission_sets` | `V2_71_0`, `V2_72_0` | `id uuid pk` | `name unique`, `description`, `is_system`, `deleted_at`. Reusable HubSpot-style permission bundles (`F02v2`; 5 canonical starter sets seeded in `V2_72_0`). |
| `permission_set_grants` | `V2_71_0` | PK `(set_id, resource, action, field)` | `scope` (`all\|property\|team\|own`), `effect` (`allow\|deny`). Pairs with `user_property_scopes` / `team_property_scopes` / `permission_rules.property_ids` (`DEC-014`). |
| `role_sets` | `V2_71_0` | PK `(role_name, set_id)` | Attaches `permission_sets` to `roles`. |
| `teams` | `V2_71_0` | `id uuid pk` | `name`, `parent_team_id → teams` (nested hierarchy), `description`, `deleted_at`. |
| `team_members` | `V2_71_0` | PK `(team_id, user_id)` | Maps users into nested teams (inheriting ancestor team roles). |
| `team_roles` | `V2_71_0` | PK `(team_id, role_name)` | Assigns roles to a team. |
| `team_property_scopes` | `V2_71_0` | PK `(team_id, property_id)` | Scopes a team's grants to specific `properties`. |
| `user_roles` | `V2_71_0` | PK `(user_id, role_name)` | Multi-role assignment per user (`DEC-013`). |

### 2.3 Audit, transactional event backbone, delivery queues & realtime (`F00`, `F34`, `F48`)

| Table | Introduced / Altered | Tenancy & PK | Key columns & purpose |
|---|---|---|---|
| `audit_log_entries` | `V1_0_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `at timestamptz`, `actor_type` (`user\|agent\|system`), `actor_id`, `action`, `target_type`, `target_id`, `detail jsonb`, `owner_id`. Append-only platform audit trail ([#4](https://github.com/alexflav23/kanzen/issues/4)). |
| `event_outbox` | `V2_15_0`, `V4_5_0` | `id uuid pk`, **`seq bigserial`** | `aggregate_type`, `aggregate_id`, `event_type`, `payload jsonb`, `published_at`, `created_at`, **`seq`** (`V4_5_0` monotonic cursor powering `GET /api/ws?since=<seq>` F48 WebSocket replay). |
| `notification_subscriptions` | `V2_42_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `user_id → users`, `event_type_pattern`, `channels jsonb` (`in_app\|email\|push`), `filter jsonb`, `active` (`F34`). |
| `device_tokens` | `V2_42_0` | `id uuid pk` (via `user_id → users`) | `platform` (`apns\|fcm\|webpush`), `token`, `last_seen_at`, `unique(user_id, token)` (`F31`/`F34`). |
| `notifications` | `V2_42_0`, `V4_0_0`–`V4_3_0`, `V4_11_0` | `id uuid pk`, `tenant_id not null` | `user_id`, `event_id → event_outbox`, `type`, `title`, `body`, `subject_type`, `subject_id`, `channels_sent jsonb`, `read_at`, **`pushed_at`**, **`push_error`** (`V4_11_0` push-notification delivery queue — tracks per-notification delivery state; conceptual alias `notification_deliveries`). |
| `outbound_emails` | `V4_6_0`, `V4_8_0` | `id uuid pk`, `tenant_id → tenants` | `to_email`, `subject`, `body`, `kind` (`verify_email`, etc.), `created_at`, **`delivered_at`**, **`delivery_error`**, **`attempts`** (`V4_8_0` durable SES outbound email delivery queue). |
| `calendar_sync_queue` | `V4_7_0` | `id uuid pk`, `tenant_id not null → tenants` | `event_id` (`calendar_event_refs.id`), `op` (`create\|update\|delete`), `status` (`pending\|synced\|failed`), `google_event_id`, `attempts`, `last_error`, `synced_at`, `unique(event_id, op)` (durable outbound Google Calendar sync outbox; conceptual alias `calendar_sync_outbox`). |
| `gmail_send_queue` | `V4_9_0` | `id uuid pk`, `tenant_id not null → tenants` | `thread_id`, `message_id unique`, `status` (`pending\|sent\|failed`), `provider_message_id`, `attempts`, `last_error`, `sent_at` (durable outbound Gmail reply dispatch queue). |

### 2.4 Properties, nested locations & defects (`F03`)

| Table | Introduced / Altered | Tenancy & PK | Key columns & purpose |
|---|---|---|---|
| `properties` | `V1_3_0`, `V2_77_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `name`, `address`, `jurisdiction`, `type`, `ownership`, `default_currency`, `status` (`active\|archived\|sold`), `building_management`, `task_project_id → task_projects`, `google_calendar_id`, `drive_folder`, `onepassword_vault` (name reference only), `deleted_at`. |
| `locations` | `V1_3_0`, `V2_24_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `property_id → properties`, `parent_id → locations` (unbounded nested tree), `kind` (`room\|area\|cabinet\|shelf\|case\|garage\|storage`), `name`, `floor`, `area`, `notes`, `sort_order`, `deleted_at`. |
| `defects` | `V1_3_0`, `V2_25_0`, `V2_79_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `property_id → properties`, `location_id → locations`, `title`, `description`, `severity`, `status` (`open\|in_progress\|resolved\|wont_fix`), `reported_by`, `assigned_vendor_id → vendors`, `task_id → tasks`, `resolved_at`, `deleted_at`. |

### 2.5 Asset registry, verticals, lifecycle, valuation, provenance & quality (`F04`, `F19`–`F24`, `03-brand-catalogue`)

| Table | Introduced / Altered | Tenancy & PK | Key columns & purpose |
|---|---|---|---|
| `categories` | `V1_4_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `parent_id → categories`, `name`, `slug`, `sort_order`, `deleted_at`. |
| `category_templates` | `V2_5_0`, `V2_75_0` | `id uuid pk` (via `category_id`) | `category_id → categories`, `vertical_key`, `name`, `version`, `schema jsonb` (8 canonical vertical schemas). |
| `assets` | `V1_4_0`, `V2_46_0`, `V2_66_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `title`, `maker`, `description`, `category_id`, `vertical`, `tracking_mode` (`unique\|grouped_quantity\|structured_set`), `quantity`, `parent_asset_id → assets`, `acquisition_date`, `acquisition_cost_minor`, `acquisition_currency`, `ownership_status`, `condition_status`, `location_id → locations`, `custody_status`, `hero_document_id → documents`, `attributes jsonb` (GIN), `uncertainty_note`, `restructured_from jsonb`, `superseded_at`, `superseded_by → assets`, `deleted_at`. |
| `asset_location_history` | `V2_66_0` | `id uuid pk` (via `asset_id → assets`) | Append-only move trail: `asset_id`, `location_id → locations`, `moved_by`, `moved_at`, `note`. |
| `asset_custody_history` | `V2_66_0` | `id uuid pk` (via `asset_id → assets`) | Append-only custody trail: `asset_id`, `custody_status`, `changed_by`, `changed_at`, `note`. |
| `collections` | `V1_4_0`, `V4_0_2`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `name`, `description`, `visibility` (`principal\|shared`), `currency`, `deleted_at`. |
| `collection_members` | `V1_4_0`, `V4_0_0`–`V4_0_1` | PK `(collection_id, asset_id)`, `tenant_id` | Many-to-many asset ↔ collection membership. |
| `asset_groups` | `V2_67_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | Peer structural groupings (`kind`: `order\|set\|rig\|other`), `name`, `notes`, `deleted_at`. |
| `asset_group_members` | `V2_67_0` | PK `(group_id, asset_id)` | Membership rows under `asset_groups`. |
| `brands` | `V2_68_0`, `V2_69_0`, `V2_70_0` | `id uuid pk` (**Global** per `DEC-021`) | `name`, `normalized`, `category`, `status` (`verified\|community`), `usage_count`, `created_by`, `unique(category, normalized)`. |
| `brand_usage` | `V2_68_0`, `V4_0_0`–`V4_3_0` | PK `(brand_id, owner_id)`, `tenant_id not null` | Per-tenant hot cache (`count`, `last_used_at`) for personalised maker ranking. |
| `asset_events` | `V1_8_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `asset_id → assets`, `type`, `occurred_at`, `cost_minor`, `currency`, `party`, `note` (`F19` timeline + lifetime cost). |
| `asset_valuation_snapshots` | `V1_9_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `asset_id → assets`, `kind` (`market\|insured\|appraisal\|acquisition\|realised`), `amount_minor`, `currency`, `valued_at`, `source` (`F20`, Principal-private). |
| `asset_warranties` | `V2_11_0` | `id uuid pk` (via `asset_id → assets`) | `provider`, `starts_on`, `ends_on` (`F21`). |
| `asset_insurance` | `V2_11_0` | `id uuid pk` (via `asset_id → assets`) | `insured`, `policy_ref`, `insurer`, `insured_value_minor`, `renewal_on` (`F21`, Principal-private). |
| `asset_parties` | `V2_74_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `asset_id → assets`, `role` (`maker\|restorer\|appraiser\|prior_owner\|dealer\|insurer\|other`), `name`, `note` (`F21` provenance). |
| `asset_quality_flags` | `V2_44_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `asset_id → assets`, `kind`, `severity`, `detail jsonb`, `status` (`open\|resolved\|dismissed`), `resolved_at` (`F23`). |
| `restructure_operations` | `V2_12_0`, `V2_46_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `kind` (`merge\|split\|regroup\|convert\|reallocate`), `inputs jsonb`, `outputs jsonb`, `cost_basis_before jsonb`, `cost_basis_after jsonb`, `reversible`, `reversed_by`, `performed_by`, `performed_at` (`F24`). |

### 2.6 Documents, extensibility, search & RAG index (`F05`, `F28`, `F32`, `F33`)

| Table | Introduced / Altered | Tenancy & PK | Key columns & purpose |
|---|---|---|---|
| `documents` | `V2_17_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `name`, `category`, `content_type`, `size_bytes`, `s3_key`, `sha256`, `immutable` (`true`), `visibility` (`household\|principal_private`), `source` (`manual\|agent\|import`), `property_id → properties`, `deleted_at` (`F05`). |
| `document_links` | `V2_17_0` | PK `(document_id, target_type, target_id)` | Polymorphic attachment to `asset`, `property`, `person`, `list_item`, `receipt`, `defect`, etc. |
| `tags` | `V1_4_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `name`, `slug`. |
| `asset_tags` | `V1_4_0` | PK `(asset_id, tag_id)` | Legacy asset tag join (superseded generally by `entity_tags`). |
| `entity_tags` | `V2_6_0` | PK `(tag_id, entity_type, entity_id)` | Polymorphic tag links across extensible entities (`F33`). |
| `taxonomies` | `V2_6_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `name`, `applies_to`, `is_system` (`F33`). |
| `taxonomy_nodes` | `V2_6_0` | `id uuid pk` (via `taxonomy_id → taxonomies`) | `parent_id → taxonomy_nodes` (infinite tree), `name`, `sort_order`. |
| `entity_taxonomy_links` | `V2_6_0` | PK `(taxonomy_node_id, entity_type, entity_id)` | Polymorphic taxonomy classification links (`F33`). |
| `custom_field_definitions` | `V2_43_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `entity_type`, `key`, `label`, `type` (`text\|number\|money\|date\|bool\|enum\|url`), `enum_values jsonb`, `sensitive bool`, `sort_order` (`F33`). |
| `search_index` | `V2_14_0`, `V4_0_0`–`V4_3_0` | PK `(entity_type, entity_id)`, `tenant_id not null` | `title`, `subtitle`, `fts tsvector` (GIN) powering permission-filtered `⌘K` search (`F28`). |
| `entity_documents` | `V2_85_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `entity_type` (`asset\|person\|property\|document`), `entity_id`, `property_id`, `visibility`, `title`, `body`, generated `fts tsvector` (GIN), `indexed_at`; `unique(entity_type, entity_id)`. Powers `F32` NL-2 RAG retrieval (`EntityDocRepo`, `IndexConsumer`). |

### 2.7 Household operations: tasks, calendar, lists, products, vendors, people & maintenance (`F06`–`F11`, `F35`)

| Table | Introduced / Altered | Tenancy & PK | Key columns & purpose |
|---|---|---|---|
| `task_projects` | `V2_18_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `name`, `property_id → properties` (`F06`). |
| `tasks` | `V2_18_0`, `V2_87_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `project_id → task_projects`, `title`, `assignee_id`, `status` (`todo\|in_progress\|done\|cancelled`), `priority` (`urgent\|high\|normal\|low`), `due_on`, `recurrence`, `completed_at` (`F06`). |
| `task_links` | `V2_89_0` | PK `(task_id, target_type, target_id)` | Associates tasks with `asset` and/or `property` records (`F06`). |
| `calendar_event_refs` | `V2_19_0`, `V2_47_0`, `V2_83_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `google_event_id unique`, `title`, `start_on date`, `start_time time`, `end_time time` (`V2_83_0` property-local wall-clock), `category`, `source`, `source_id`, `property_id → properties`, `deleted_at` (`F07`). |
| `shopping_lists` | `V1_7_0`, `V2_87_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `property_id → properties`, `name`, `type` (`grocery\|supplies`), `vendor`, `cycle`, `next_order`, `priority`, `assignee_id`, `status`, `deleted_at` (`F08`). |
| `list_items` | `V1_7_0`, `V2_65_0` | `id uuid pk` (via `list_id → shopping_lists`) | `name`, `category`, `qty`, `url`, `note`, `status` (`needs_approval\|added\|declined`), `recurring`, `est_price_minor`, `currency`, `substitute_for → list_items` (`V2_65_0`), `added_by`, `approved_by` (`F08`). |
| `products` | `V2_2_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `property_id → properties`, `name`, `preferred_spec`, `unit`, `stock_status` (`in_stock\|low\|out`), `attributes jsonb`, `deleted_at` (`F35`). |
| `product_vendors` | `V2_2_0`, `V2_82_0` | `id uuid pk` (via `product_id → products`) | `vendor_name`, `buy_url`, `preferred bool` (`F35`). |
| `vendors` | `V2_0_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `name`, `type` (`business\|individual`), `trade`, `nda_until`, `insurance_until`, `rating`, `attributes jsonb`, `deleted_at` (`F09`). |
| `vendor_property_link` | `V2_0_0` | PK `(vendor_id, property_id)` | Property-scoped vendor approval (`F09`). |
| `employment_records` | `V2_1_0`, `V2_84_0`, `V2_89_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `name`, `role`, `jurisdiction`, `property_id → properties`, `contract_type`, `start_date`, `end_date`, `work_permit_no`, `permit_expiry`, `review_due`, `emergency_contacts jsonb`, `payroll_ref` (external reference only), `photo_document_id`, `notes`, `deleted_at` (`F10`). |
| `maintenance_plans` | `V2_9_0`, `V2_40_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `title`, `property_id → properties`, `asset_id → assets`, `vendor`, `frequency`, `next_due`, `lead_days`, `expected_cost_minor`, `currency`, `active` (`F11`). |
| `maintenance_logs` | `V2_9_0` | `id uuid pk` (via `plan_id → maintenance_plans`) | `performed_on`, `cost_minor`, `currency`, `notes` (`F11`). |

### 2.8 Finance, FX, double-entry general ledger & Private Wealth (`F12`–`F18`, `F37`–`F43`)

| Table | Introduced / Altered | Tenancy & PK | Key columns & purpose |
|---|---|---|---|
| `currencies` | `V2_16_0` | `code text pk` (**Global** per `DEC-157`) | `symbol`, `decimals`, `active` (`F37`). |
| `fx_rates` | `V2_16_0` | `id uuid pk` (**Global** per `DEC-157`) | `base`, `quote`, `rate`, `as_of date`, `source`, `unique(base, quote, as_of)` (`F37`). |
| `financial_accounts` | `V2_3_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `name`, `currency`, `kind` (`F12`). |
| `bank_transactions` | `V2_3_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `account_id → financial_accounts`, `provider_tx_id`, `booked_on`, `amount_minor`, `currency`, `direction` (`debit\|credit`), `description`, `merchant`, `reconciliation_state`, `fx_rate_to_base`, `fx_as_of`, `unique(account_id, provider_tx_id)` (`F12`/`F37`). |
| `receipts` | `V2_7_0`, `V2_33_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `kind` (`receipt\|invoice`), `merchant`, `total_minor`, `currency`, `status`, `document_id → documents`, `property_id → properties` (`F13`). |
| `receipt_line_items` | `V2_7_0`, `V2_33_0` | `id uuid pk` (via `receipt_id → receipts`) | `line_no`, `description`, `quantity`, `total_minor`, `currency`, `suggested_category`, `confirmed_category`, `brand_norm`, `product_id → products`, `status` (`F13`). |
| `reconciliation_matches` | `V2_8_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `state` (`matched\|split\|transfer\|refund\|ignored`) (`F14`). |
| `match_members` | `V2_8_0` | PK `(match_id, member_type, member_id)` | Associates `transaction` and `receipt` IDs with `amount_minor` (`F14`). |
| `bills` | `V1_6_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `payee`, `property_id → properties`, `category`, `amount_minor`, `currency`, `frequency`, `next_due`, `lead_days`, `auto`, `last_seen_minor`, `prev_seen_minor`, `variance_flag`, `active`, `deleted_at` (`F15`). |
| `payment_methods` | `V2_4_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `type`, `display_name`, `last4`, `currency`, `vault_ref` (1Password label only), `status` (`F16`). |
| `bill_payments` | `V2_4_0` | `id uuid pk` (via `bill_id` / `payment_method_id`) | `due_date`, `amount_minor`, `currency`, `mode` (`auto\|manual\|review`), `state` (`scheduled\|settled\|paid\|review\|ignored`) (`F16`). |
| `expenses` | `V1_5_0`, `V2_35_0`, `V4_0_2`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `property_id → properties`, `category_id → categories`, `payee`, `description`, `amount_minor`, `currency`, `incurred_on`, `status` (`draft\|pending_approval\|approved\|rejected`), `requested_by`, `deductible`, `vat_reclaimable`, `tax_category`, `deleted_at` (`F17`/`F38`). |
| `approvals` | `V1_5_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `subject_type` (`expense\|list_item\|maintenance`), `subject_id`, `threshold_minor`, `threshold_currency`, `status`, `decided_by`, `decided_at` (`F17`). |
| `budgets` | `V2_80_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `property_id → properties`, `category_id → categories`, `period` (`monthly\|quarterly\|annually`), `amount_minor`, `currency`, `deleted_at` (`F17`). |
| `wealth_entities` | `V2_50_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `name`, `kind` (`individual\|trust\|company\|spv\|partnership\|household`), `jurisdiction`, `base_currency`, `parent_entity_id → wealth_entities` (`F42` multi-book spine). |
| `gl_accounts` | `V2_34_0`, `V2_50_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `code unique`, `name`, `type` (`asset\|liability\|equity\|income\|expense`), `subkind` (`mortgage\|loan\|credit_line\|margin` for `F41`), `currency`, `entity_id → wealth_entities` (`F18`/`F39` `ADR-001` chart of accounts). |
| `gl_transactions` | `V2_34_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `kind`, `description`, `occurred_on`, `reverses_transaction_id → gl_transactions` (`F18`/`F39` immutable journal header). |
| `gl_splits` | `V2_34_0` | `id uuid pk` (via `transaction_id → gl_transactions`) | `account_id → gl_accounts`, `amount_minor bigint` (signed; `SUM(amount_minor) = 0` per transaction), `memo`. **Authoritative double-entry ledger (`ADR-001`, `DEC-001`).** |
| `ledger_accounts` / `ledger_posting_groups` / `ledger_postings` | `V2_13_0` | `id uuid pk` | Early pairwise F18 posting tables predating `V2_34_0` (`gl_*`); retained for `LedgerRepo` test compatibility until unified in [#32](https://github.com/alexflav23/kanzen/issues/32) (`DEC-001`). |
| `securities` | `V2_50_0` | `id uuid pk` (**Global** per `DEC-157`) | `symbol unique`, `name`, `currency`, `asset_class` (`equity\|fund\|bond\|crypto\|private\|commodity`) (`F40`). |
| `security_prices` | `V2_50_0` | `id uuid pk` (**Global** per `DEC-157`) | `security_id → securities`, `price_minor`, `as_of date`, `source`, `unique(security_id, as_of)` (`F40`). |
| `investment_lots` | `V2_50_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `entity_id → wealth_entities`, `security_id → securities`, `quantity numeric`, `cost_basis_minor`, `acquired_on`, `status` (`open\|closed`), `closed_on`, `proceeds_minor`, `realized_gain_minor` (`F40`). |
| `net_worth_snapshots` | `V2_50_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `entity_id → wealth_entities` (`null` = consolidated), `as_of`, `assets_minor`, `liabilities_minor`, `net_minor`, `currency` (`F41`). |

### 2.9 Collaborative Inbox, email agent, collaboration & backup (`F25`–`F27`, `F25/F26v2`, `F30`, `F48`)

| Table | Introduced / Altered | Tenancy & PK | Key columns & purpose |
|---|---|---|---|
| `incoming_emails` | `V2_20_0` | `id uuid pk` | Legacy F25 inbound email records (`mailbox`, `from_addr`, `subject`, `category`, `confidence`, `status`); superseded on collaborative surfaces by `email_threads` / `email_messages` ([#1](https://github.com/alexflav23/kanzen/issues/1), [#39](https://github.com/alexflav23/kanzen/issues/39)). |
| `mail_inboxes` | `V3_0_0`, `V3_5_0`, `V3_6_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `address`, `label`, `kind` (`shared\|role\|personal\|catch_all`), `property_id → properties`, `visibility` (`staff\|manager\|principal` in `V3_6_0`), `deleted_at`. Canonical source for both Inbox and Directory (`W9.4`). |
| `email_threads` | `V3_0_0`, `V3_5_0`, `V4_0_0`–`V4_3_0`, `V4_10_0` | `id uuid pk`, `tenant_id not null` | `inbox_id → mail_inboxes`, `provider_thread_id` (`V4_10_0` idempotent Gmail pull key), `subject`, `snippet`, `from_name`, `last_message_at`, `unread`, `has_attachments`, `spam` (`V3_5_0`), `status` (`open\|snoozed\|done\|archived`), `snoozed_until`, `assignee_id → employment_records`. |
| `email_messages` | `V3_0_0`, `V3_3_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `thread_id → email_threads`, `direction` (`inbound\|outbound`), `from_addr`, `to_addrs`, `subject`, `sent_at`, `body_text`, `body_html` (`V3_3_0` sanitized HTML), `sent_by`. |
| `email_attachments` | `V3_1_0` | `id uuid pk` (via `message_id → email_messages`) | `document_id → documents`, `filename`, `content_type`, `size_bytes`, `scanned`, `safe`. |
| `email_drafts` | `V3_3_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `thread_id unique → email_threads` (shared collaborative draft), `author_id`, `body_html`, `updated_at`. |
| `agent_actions` | `V2_20_0`, `V3_0_0`–`V3_4_0`, `V4_2_0` | `id uuid pk`, `tenant_id not null` (`V4_2_0`) | `email_id → incoming_emails`, `thread_id → email_threads`, `action_type` (`create_event\|create_receipt\|reconcile_bill\|create_task\|add_to_list\|…`), `status` (`proposed\|confirmed\|rejected\|executed`), `title`, `summary`, `confidence`, `payload jsonb`. |
| `trust_settings` | `V2_10_0`, `V2_48_0` | `id uuid pk` | `category unique`, `routing` (`review\|auto`), `locked bool` (financial/asset categories seeded `locked = true` in `V2_48_0`). |
| `entity_comments` | `V3_0_0`, `V3_7_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `entity_type` (`email_thread\|task\|asset\|property\|chat`), `entity_id`, `author_id`, `body`, `mentions uuid[]`, `created_at`, `updated_at` (`V3_7_0`). Powers `<CollabPanel>` and F48 `/chat`. |
| `entity_links` | `V3_0_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | Polymorphic graph `(source_type, source_id) ↔ (target_type, target_id)` + `role`; powers thread provenance, `<LinkedEmails>`, and F48 DM/group chat membership. |
| `export_jobs` | `V2_49_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `mode`, `status`, `object_counts jsonb`, `manifest jsonb`, `size_bytes`, `started_at`, `finished_at` (`F30`; full table/blob coverage scheduled in [#3](https://github.com/alexflav23/kanzen/issues/3)/[#6](https://github.com/alexflav23/kanzen/issues/6)). |
| `restore_jobs` | `V2_49_0`, `V4_0_0`–`V4_3_0` | `id uuid pk`, `tenant_id not null` | `mode` (`dry_run\|full`), `status`, `applied jsonb`, `error`, `created_at` (`F30`). |

---

## 3. Target-spec tables not yet materialised in Flyway

Feature specs `F01`–`F43` and `W9.4b-iii` also sketch target tables for depth slices that remain scheduled in open GitHub issues (`#6`–`#39`). They do **not** exist in PostgreSQL today and must be introduced via future `V4_14_0+` migrations when their owning issue lands:

- **Auth & sessions (`F01` → [#11](https://github.com/alexflav23/kanzen/issues/11)):** `sessions`, `user_preferences` (currently handled via `tenant_preferences` + client `localStorage`).
- **Documents & thumbnails (`F05`, `W9.4b-iii` → [#28](https://github.com/alexflav23/kanzen/issues/28)):** `document_versions` / `documents.thumbs jsonb`.
- **Operations & HR (`F06`–`F11`, `F35`–`F36` → [#18](https://github.com/alexflav23/kanzen/issues/18), [#20](https://github.com/alexflav23/kanzen/issues/20), [#22](https://github.com/alexflav23/kanzen/issues/22), [#31](https://github.com/alexflav23/kanzen/issues/31), [#34](https://github.com/alexflav23/kanzen/issues/34)):** `task_labels`, `task_comments` (superseded by `entity_comments`), `calendars` (handled via `workspace_calendar_map`), `leave`, `reminders`, `product_stock_events`, `product_purchases`, `product_consumption`.
- **Banking, OCR, reconciliation & expenses (`F12`–`F17`, `F27` → [#13](https://github.com/alexflav23/kanzen/issues/13), [#14](https://github.com/alexflav23/kanzen/issues/14), [#19](https://github.com/alexflav23/kanzen/issues/19)):** `financial_institutions`, `financial_connections`, `bank_transaction_raw_payloads`, `merchants`, `transaction_categories`, `bank_sync_jobs`, `receipt_parse_runs`, `line_item_memory` (`pgvector`), `transaction_splits`, `associated_costs`, `rules`, `sender_rules`.
- **Onboarding, backup, tax & wealth depth (`F24`, `F30`, `F38`, `F40`–`F43` → [#6](https://github.com/alexflav23/kanzen/issues/6), [#21](https://github.com/alexflav23/kanzen/issues/21), [#30](https://github.com/alexflav23/kanzen/issues/30), [#33](https://github.com/alexflav23/kanzen/issues/33), [#37](https://github.com/alexflav23/kanzen/issues/37)):** `asset_import_batches`/`rows`, `export_manifests` (currently inline on `export_jobs.manifest`), `archive_snapshots`, `tax_profiles`/`tax_bands`/`tax_reports`, `lot_closures` (single-lot closure currently inline on `investment_lots`), `distributions`, `corporate_actions`, `liabilities` (currently represented via `gl_accounts.subkind`), `entity_ownership`, `accounting_periods`, `consolidation_groups`, `entity_scopes`, `report_definitions`/`saved_reports`/`report_runs`.
