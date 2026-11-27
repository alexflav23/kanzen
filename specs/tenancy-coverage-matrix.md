# Multi-Tenancy Isolation Architecture & Coverage Matrix

> Milestone 1–4 — Issues #1–#39  
> Status: Enforced across `V4_14_0`–`V4_24_0` (`143` live tables: `129` strictly tenant-owned + `6` hybrid + `8` global/root), Doobie repositories, `TenantSchemaGuardIT`, `BackupCompleteIT`, `TenantNoLeakIT`, and `BackupApiIT`.

---

## 1. Architectural Decision: Explicit Repository Predicates + Schema CI Gate vs PostgreSQL Session RLS

### Context
Kanzen is a multi-tenant household & family-office platform running on Scala 2.13, Cats Effect 3, Http4s/Tapir, Doobie, HikariCP, and PostgreSQL 16. Every tenant represents a strictly confidential household or private wealth office where cross-tenant metadata leakage (even confirming row existence via `403` instead of `404`, or leaking aggregate counts) is unacceptable.

### Decision
Kanzen enforces tenant isolation through **four defense-in-depth layers** rather than PostgreSQL `SET app.tenant_id` session-variable Row-Level Security (RLS):

1. **Schema-Level `tenant_id NOT NULL` + Tenant-Scoped Unique Constraints (`V4_14_0`–`V4_24_0`)**:
   - All **129** strictly tenant-owned tables carry `tenant_id uuid not null references tenants(id)` (or `tenant_id uuid primary key references tenants(id)`) with dedicated btree/composite indexes, verified on every test run by `TenantSchemaGuardIT`.
   - Natural keys (`gl_accounts(tenant_id, code)`, `ledger_accounts(tenant_id, code)`, `trust_settings(tenant_id, category)`, `custom_field_definitions(tenant_id, entity_type, key)`, `calendar_event_refs(tenant_id, google_event_id)`, `entity_documents(tenant_id, entity_type, entity_id)`, `search_index(tenant_id, entity_type, entity_id)`, `brand_usage(tenant_id, brand_id, owner_id)`, `role_sets(tenant_id, role_name, set_id)`, `user_roles(tenant_id, user_id, role_name)`) are scoped per-tenant so one tenant's codes/keys never collide with or overwrite another's.
   - All **6** hybrid system/tenant catalogue tables (`permission_sets`, `roles`, `permission_rules`, `category_templates`, `securities`, `outbound_emails`) explicitly distinguish shared immutable system defaults (`tenant_id is null`) from tenant-owned rows (`tenant_id = $tenantId`), enforced by check constraints and partial unique indexes.
2. **Explicit `tenantId: UUID` Parameterization Across Every Doobie Query, Aggregate, FTS/RAG Index, Outbox & Background Worker**:
   - Every repository read, direct-ID lookup, `exists` check, update, delete, aggregate rollup, full-text search (`search_index`), NL/RAG document index (`entity_documents`), transactional outbox event (`event_outbox`), push fanout (`NotificationFanout`), and WebSocket delivery filter (`RealtimeFilter`) binds `tenant_id = $tenantId` directly as a prepared-statement parameter.
   - Cross-tenant direct-ID reads, updates, and deletes return `404 Not Found` (never `403` or partial metadata) when an entity ID does not exist within `p.tenantId`.
3. **Why Connection-Session RLS (`SET app.tenant_id`) Was Rejected**:
   - With HikariCP connection pooling and Cats Effect fibers, relying on connection-scoped `SET [LOCAL] app.tenant_id` introduces ambient state hazards: any query accidentally executed outside a wrapper transactor, or a background worker (`IndexReconcile`, `Relay`, `CalendarSyncConsumer`, `GmailSendWorker`, `QuoteRefresher`) sharing the pool, either fails or risks reading stale session variables if `RESET` is bypassed.
   - Explicit `tenant_id = $tenantId` predicates in Doobie `sql"..."` fragments are **stateless, compile-time visible, fiber-safe, and composable** across multi-step `ConnectionIO` transactions (`MutationBoundary` + `DomainWriter` + `BackupRepo`).
4. **Automated Schema-Introspection CI Gate (`TenantSchemaGuardIT`) + Bidirectional Behavioural Suite (`TenantNoLeakIT`, `BackupApiIT`)**:
   - `TenantSchemaGuardIT` introspects `information_schema.tables` and `information_schema.columns` against the live Flyway-migrated PostgreSQL database on every `sbt test` run. Any future migration that introduces an unclassified table—or leaves `tenant_id` nullable on a tenant-owned table—**fails CI automatically**.

---

## 2. Complete PostgreSQL Table Classification Matrix (`143` Tables)

### 2.1 Strictly Tenant-Owned Tables (`tenant_id NOT NULL` — `129` Tables, enforced by `TenantSchemaGuardIT`)

In addition to the 96 foundational M1 tables below, M2–M4 migrations (`V4_15_0`–`V4_24_0`) added 33 strictly tenant-owned tables (`accounting_period_locks`, `asset_completeness_cache`, `bank_connections`, `bulk_import_batches`, `bulk_import_rows`, `category_rules`, `corporate_actions`, `deferred_notifications`, `drive_exports`, `drive_provenance`, `email_classification_runs`, `entity_ownership_edges`, `investment_distributions`, `leave_requests`, `ledger_posting_failures`, `liability_repayments`, `merchant_category_hints`, `nl_action_proposals`, `offboarding_items`, `offboarding_workflows`, `product_purchase_events`, `product_stock_movements`, `quality_scan_runs`, `receipt_parse_runs`, `replenishment_suggestions`, `tenant_fx_overrides`, `tenant_notification_policies`, `tenant_security_price_overrides`, `transaction_links`, `transaction_splits`, `user_notification_preferences`, `wealth_liabilities`, `workspace_invites`), plus global brand-catalogue child tables `brand_models` and `brand_aliases` (§2.3).

| Table | Domain | Repository / Service Enforcer | Integration Coverage |
| :--- | :--- | :--- | :--- |
| `agent_actions` | Agent / Inbox | `AgentRepo`, `CollabInboxRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `approvals` | Expenses | `ExpenseRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `asset_custody_history` | Assets | `AssetRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `asset_events` | Assets | `AssetEventRepo`, `AssetDocRenderer` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `asset_group_members` | Asset Groups | `GroupRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `asset_groups` | Asset Groups | `GroupRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `asset_insurance` | Provenance / Insurance | `InsuranceRepo`, `NlQueryRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `asset_location_history` | Assets | `AssetRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `asset_parties` | Provenance | `AssetPartyRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `asset_quality_flags` | Data Quality | `DataQualityRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `asset_tags` | Assets / Tags | `AssetRepo`, `TagRepo` | `TenantSchemaGuardIT` |
| `asset_valuation_snapshots` | Valuations | `ValuationRepo`, `DataQualityRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `asset_warranties` | Provenance | `InsuranceRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `assets` | Assets / Backup | `AssetRepo`, `RestructureRepo`, `BackupRepo` | `TenantNoLeakIT`, `BackupApiIT`, `TenantSchemaGuardIT` |
| `audit_log_entries` | Audit | `AuditRepo`, `MutationBoundary` | `TenantNoLeakIT`, `AuditBoundaryIT`, `TenantSchemaGuardIT` |
| `bank_transactions` | Banking / Reconciliation | `BankRepo`, `ReconciliationRepo`, `BackupRepo` | `TenantNoLeakIT`, `BackupApiIT`, `TenantSchemaGuardIT` |
| `bill_payments` | Finance / Pay Queue | `PaymentRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `bills` | Finance / Bills | `BillRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `brand_usage` | Brands | `BrandRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `budgets` | Finance / Budgets | `BudgetRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `calendar_event_refs` | Calendar | `CalendarRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `calendar_sync_queue` | Calendar Sync | `CalendarSyncQueueRepo`, `CalendarSyncConsumer` | `CalendarSyncIT`, `TenantSchemaGuardIT` |
| `categories` | Assets | `AssetRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `collection_members` | Collections | `CollectionRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `collections` | Collections | `CollectionRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `custom_field_definitions` | Extensibility | `CustomFieldRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `defects` | Properties / Defects | `DefectRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `device_tokens` | Notifications / Push | `DeviceRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `document_links` | Documents | `DocumentRepo`, `DataQualityRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `documents` | Documents | `DocumentRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `email_attachments` | Collaborative Inbox | `CollabInboxRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `email_drafts` | Collaborative Inbox | `CollabInboxRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `email_messages` | Collaborative Inbox | `CollabInboxRepo`, `InboxIngestRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `email_threads` | Collaborative Inbox | `CollabInboxRepo`, `InboxIngestRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `employment_records` | People / HR | `PeopleRepo`, `PersonDocRenderer` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `entity_comments` | Collab / Chat | `CollabInboxRepo`, `ChatRepo` | `TenantNoLeakIT`, `ChatApiIT`, `TenantSchemaGuardIT` |
| `entity_documents` | NL / RAG Index | `EntityDocRepo`, `IndexConsumer`, `IndexReconcile` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `entity_links` | Collab / Chat | `CollabInboxRepo`, `ChatRepo` | `TenantNoLeakIT`, `ChatApiIT`, `TenantSchemaGuardIT` |
| `entity_tags` | Extensibility | `TagRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `entity_taxonomy_links` | Extensibility | `TaxonomyRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `event_outbox` | Events / Realtime | `EventRepo`, `NotificationFanout`, `RealtimeFilter` | `TenantNoLeakIT`, `AuditBoundaryIT`, `TenantSchemaGuardIT` |
| `expenses` | Finance / Expenses | `ExpenseRepo`, `BudgetRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `export_jobs` | Backup | `BackupRepo` | `BackupApiIT`, `TenantSchemaGuardIT` |
| `financial_accounts` | Banking | `BankRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `gl_accounts` | Ledger / Wealth | `GlRepo`, `WealthRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `gl_splits` | Ledger / Wealth | `GlRepo`, `WealthRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `gl_transactions` | Ledger / Wealth | `GlRepo`, `WealthRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `gmail_send_queue` | Gmail Dispatch | `GmailSendQueueRepo`, `GmailSendWorker` | `GmailSendIT`, `TenantSchemaGuardIT` |
| `incoming_emails` | Agent | `AgentRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `investment_lots` | Investments | `InvestmentRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `ledger_accounts` | Core Ledger | `LedgerRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `ledger_posting_groups` | Core Ledger | `LedgerRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `ledger_postings` | Core Ledger | `LedgerRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `list_items` | Shopping Lists | `ListRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `locations` | Properties / Locations | `PropertyRepo`, `BackupRepo` | `TenantNoLeakIT`, `BackupApiIT`, `TenantSchemaGuardIT` |
| `login_identities` | Identity / Auth | `UserRepo`, `Principals` | `PrincipalsIT`, `TenantSchemaGuardIT` |
| `mail_inboxes` | Collaborative Inbox | `CollabInboxRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `maintenance_logs` | Maintenance | `MaintenanceRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `maintenance_plans` | Maintenance | `MaintenanceRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `match_members` | Reconciliation | `ReconciliationRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `net_worth_snapshots` | Wealth | `WealthRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `notification_subscriptions` | Notifications | `SubscriptionRepo`, `NotificationFanout` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `notifications` | Notifications | `NotificationRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `payment_methods` | Finance / Pay Queue | `PaymentRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `product_vendors` | Products | `ProductRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `products` | Products | `ProductRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `properties` | Properties / Backup | `PropertyRepo`, `BackupRepo` | `TenantNoLeakIT`, `BackupApiIT`, `TenantSchemaGuardIT` |
| `receipt_line_items` | Receipts | `ReceiptRepo` (`receipt` & `finance`) | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `receipts` | Receipts | `ReceiptRepo` (`receipt` & `finance`) | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `reconciliation_matches` | Reconciliation | `ReconciliationRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `restore_jobs` | Backup | `BackupRepo` | `BackupApiIT`, `TenantSchemaGuardIT` |
| `restructure_operations` | Asset Restructure | `RestructureRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `role_sets` | RBAC v2 | `RbacAdminRepo`, `PermissionRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `search_index` | Full-Text Search | `SearchRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `shopping_lists` | Shopping Lists | `ListRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `tags` | Extensibility | `TagRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `task_links` | Tasks | `TaskRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `task_projects` | Tasks | `TaskRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `tasks` | Tasks | `TaskRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `taxonomies` | Extensibility | `TaxonomyRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `taxonomy_nodes` | Extensibility | `TaxonomyRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `team_members` | RBAC Teams | `RbacAdminRepo`, `PermissionRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `team_property_scopes` | RBAC Teams | `RbacAdminRepo`, `Authz` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `team_roles` | RBAC Teams | `RbacAdminRepo`, `PermissionRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `teams` | RBAC Teams | `RbacAdminRepo`, `PermissionRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `tenant_preferences` | Tenant Settings | `TenantPreferencesRepo`, `SystemStatus` | `BackupApiIT`, `TenantSchemaGuardIT` |
| `tenant_setup` | Onboarding | `TenantRepo`, `Tenants` | `TenantsApiIT`, `TenantSchemaGuardIT` |
| `trust_settings` | Agent Trust | `TrustRepo`, `Agent` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `user_property_scopes` | Authz Scoping | `PropertyRepo`, `Authz` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `user_roles` | RBAC Multi-Role | `RbacAdminRepo`, `PermissionRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `users` | Identity / Backup | `UserRepo`, `RbacAdminRepo`, `BackupRepo` | `TenantNoLeakIT`, `BackupApiIT`, `TenantSchemaGuardIT` |
| `vendor_property_link` | Vendors | `VendorRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `vendors` | Vendors | `VendorRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `wealth_entities` | Private Wealth | `WealthRepo` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `workspace_calendar_map` | Google Calendar | `WorkspaceCalendarMapRepo`, `Workspace` | `WorkspaceApiIT`, `TenantSchemaGuardIT` |
| `workspace_integrations` | Google Workspace | `WorkspaceRepo`, `WorkspaceAuth` | `WorkspaceApiIT`, `TenantSchemaGuardIT` |

### 2.2 Hybrid System-Catalogue + Tenant-Override Tables (`tenant_id` Nullable by Design — 6 Tables)

| Table | Isolation Rule | Enforcer | Integration Coverage |
| :--- | :--- | :--- | :--- |
| `category_templates` | System vertical defaults have `tenant_id is null`; custom tenant templates store `tenant_id = p.tenantId` and take precedence (`order by (tenant_id is not null) desc, version desc`). | `TemplateRepo`, `Templates` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `outbound_emails` | Tenant magic-link & notification emails store `tenant_id = Some(tid)`; system-wide fallback allows `None`. Counted per-tenant in `SystemStatus`. | `StubMailer`, `SystemStatus` | `TenantsApiIT`, `TenantSchemaGuardIT` |
| `permission_rules` | Seeded baseline rules have `tenant_id is null`; tenant rule edits write `tenant_id = p.tenantId` overrides that shadow global defaults only within that tenant. | `PermissionRepo`, `Roles` | `TenantNoLeakIT`, `RolesApiIT`, `TenantSchemaGuardIT` |
| `permission_sets` | Check constraint enforces `(is_system and tenant_id is null) or (not is_system and tenant_id is not null)`. System sets cannot be modified or deleted. | `RbacAdminRepo`, `RbacAdmin` | `TenantNoLeakIT`, `RbacAdminIT`, `TenantSchemaGuardIT` |
| `roles` | Seeded starter roles (`principal`, `manager`, `staff`, household roles) have `tenant_id is null` and are deletion-protected; custom roles store `tenant_id = p.tenantId`. | `PermissionRepo`, `Roles`, `RbacAdmin` | `TenantNoLeakIT`, `RolesApiIT`, `TenantSchemaGuardIT` |
| `securities` | Seeded market tickers have `tenant_id is null`; custom private/fund securities store `tenant_id = p.tenantId` and are hidden from other tenants. | `InvestmentRepo`, `Investments` | `TenantNoLeakIT`, `TenantSchemaGuardIT` |

### 2.3 Root Tenant & Shared Global Reference Tables (No `tenant_id` Column — `8` Tables)

| Table | Rationale | Enforcer | Integration Coverage |
| :--- | :--- | :--- | :--- |
| `tenants` | Root tenant registry (`id` IS the tenant key). | `TenantRepo`, `Tenants` | `TenantsApiIT`, `TenantSchemaGuardIT` |
| `brands` | Shared normalized brand dictionary; per-tenant usage counts live in `brand_usage(tenant_id, ...)`. | `BrandRepo`, `Brands` | `BrandsApiIT`, `TenantNoLeakIT`, `TenantSchemaGuardIT` |
| `brand_models` | Global normalized model catalogue under `brands(id)` (`V4_18_0`). | `BrandRepo`, `Brands` | `ProductsReplenishmentBrandsM4IT`, `TenantSchemaGuardIT` |
| `brand_aliases` | Global normalized spelling/merge alias table under `brands(id)` (`V4_18_0`). | `BrandRepo`, `Brands` | `ProductsReplenishmentBrandsM4IT`, `TenantSchemaGuardIT` |
| `currencies` | Global ISO-4217 currency metadata (`GBP`, `SGD`, `USD`, `EUR`, …). | `FxRepo`, `Fx` | `FxApiIT`, `TenantSchemaGuardIT` |
| `fx_rates` | Shared daily market FX rate snapshots. | `FxRepo`, `FxRefresher` | `FxApiIT`, `FxRefreshIT`, `TenantSchemaGuardIT` |
| `permission_set_grants` | Child rows of `permission_sets(id)`; every read/mutation joins `permission_sets` and checks `(is_system or tenant_id = $tenantId)` with system-set write protection. | `RbacAdminRepo`, `PermissionRepo` | `TenantNoLeakIT`, `RbacAdminIT`, `TenantSchemaGuardIT` |
| `security_prices` | Dated price series keyed by `security_id`; visibility and write access are gated via `InvestmentRepo.securityExists(securityId, p.tenantId)`. | `InvestmentRepo`, `Investments` | `TenantNoLeakIT`, `InvestmentsApiIT`, `TenantSchemaGuardIT` |
