package com.kanzen.db

import cats.effect.IO
import doobie.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

/** Issue #2 AC5 — Automated CI schema guard enforcing tenant classification on every PostgreSQL table.
  *
  * Any new Flyway migration that creates a table without classifying it in [[TenantSchemaGuardIT]] (and adding
  * `tenant_id NOT NULL` + `TenantNoLeakIT` coverage when tenant-owned) fails `sbt test` immediately.
  */
object TenantSchemaGuardIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  /** All strictly tenant-owned tables: MUST carry `tenant_id uuid NOT NULL`. */
  val TenantOwnedNotNullTables: Set[String] = Set(
    "accounting_period_locks",
    "agent_actions",
    "approvals",
    "asset_completeness_cache",
    "asset_custody_history",
    "asset_events",
    "asset_group_members",
    "asset_groups",
    "asset_insurance",
    "asset_location_history",
    "asset_parties",
    "asset_quality_flags",
    "asset_tags",
    "asset_valuation_snapshots",
    "asset_warranties",
    "assets",
    "audit_log_entries",
    "bank_connections",
    "bank_transactions",
    "bill_payments",
    "bills",
    "brand_usage",
    "budgets",
    "bulk_import_batches",
    "bulk_import_rows",
    "calendar_event_refs",
    "calendar_sync_queue",
    "categories",
    "category_rules",
    "collection_members",
    "collections",
    "corporate_actions",
    "custom_field_definitions",
    "defects",
    "deferred_notifications",
    "device_tokens",
    "document_links",
    "documents",
    "drive_exports",
    "drive_provenance",
    "email_attachments",
    "email_classification_runs",
    "email_drafts",
    "email_messages",
    "email_threads",
    "employment_records",
    "entity_comments",
    "entity_documents",
    "entity_links",
    "entity_ownership_edges",
    "entity_tags",
    "entity_taxonomy_links",
    "event_outbox",
    "expenses",
    "export_jobs",
    "financial_accounts",
    "gl_accounts",
    "gl_splits",
    "gl_transactions",
    "gmail_send_queue",
    "incoming_emails",
    "investment_distributions",
    "investment_lots",
    "leave_requests",
    "ledger_accounts",
    "ledger_posting_failures",
    "ledger_posting_groups",
    "ledger_postings",
    "liability_repayments",
    "list_items",
    "locations",
    "login_identities",
    "mail_inboxes",
    "maintenance_logs",
    "maintenance_plans",
    "match_members",
    "merchant_category_hints",
    "net_worth_snapshots",
    "nl_action_proposals",
    "notification_subscriptions",
    "notifications",
    "offboarding_items",
    "offboarding_workflows",
    "payment_methods",
    "product_purchase_events",
    "product_stock_movements",
    "product_vendors",
    "products",
    "properties",
    "quality_scan_runs",
    "receipt_line_items",
    "receipt_parse_runs",
    "receipts",
    "reconciliation_matches",
    "replenishment_suggestions",
    "restore_jobs",
    "restructure_operations",
    "role_sets",
    "search_index",
    "shopping_lists",
    "tags",
    "task_links",
    "task_projects",
    "tasks",
    "taxonomies",
    "taxonomy_nodes",
    "team_members",
    "team_property_scopes",
    "team_roles",
    "teams",
    "tenant_fx_overrides",
    "tenant_notification_policies",
    "tenant_preferences",
    "tenant_security_price_overrides",
    "tenant_setup",
    "transaction_links",
    "transaction_splits",
    "trust_settings",
    "user_notification_preferences",
    "user_property_scopes",
    "user_roles",
    "users",
    "vendor_property_link",
    "vendors",
    "wealth_entities",
    "wealth_liabilities",
    "workspace_calendar_map",
    "workspace_integrations",
    "workspace_invites"
  )

  /** All 6 hybrid system-default (`tenant_id IS NULL`) + tenant-override (`tenant_id IS NOT NULL`) tables. */
  val HybridSystemOrTenantTables: Set[String] = Set(
    "category_templates",
    "outbound_emails",
    "permission_rules",
    "permission_sets",
    "roles",
    "securities"
  )

  /** All 8 root/global reference/child tables that intentionally have no `tenant_id` column. */
  val GlobalOrRootTables: Set[String] = Set(
    "brand_aliases",
    "brand_models",
    "brands",
    "currencies",
    "fx_rates",
    "permission_set_grants",
    "security_prices",
    "tenants"
  )

  val KnownTables: Set[String] =
    TenantOwnedNotNullTables ++ HybridSystemOrTenantTables ++ GlobalOrRootTables

  test("every PostgreSQL table is explicitly classified and enforces its tenant_id nullability contract") { xa =>
    val tablesQ =
      sql"""select table_name
            from information_schema.tables
            where table_schema = 'public'
              and table_type = 'BASE TABLE'
              and table_name <> 'flyway_schema_history'"""
        .query[String]
        .to[Set]

    val tenantColsQ =
      sql"""select table_name, data_type, is_nullable
            from information_schema.columns
            where table_schema = 'public'
              and column_name = 'tenant_id'"""
        .query[(String, String, String)]
        .to[List]

    (for {
      actualTables <- tablesQ
      tenantCols <- tenantColsQ
    } yield (actualTables, tenantCols.map { case (t, dt, nul) => t -> (dt, nul) }.toMap)).transact(xa).map {
      case (actualTables, colByTable) =>
        val unclassified = (actualTables -- KnownTables).toList.sorted
        val stale = (KnownTables -- actualTables).toList.sorted

        val missingNotNull = TenantOwnedNotNullTables.toList.sorted.filterNot { t =>
          colByTable.get(t).contains(("uuid", "NO"))
        }
        val invalidHybrid = HybridSystemOrTenantTables.toList.sorted.filterNot { t =>
          colByTable.get(t).contains(("uuid", "YES"))
        }
        val unexpectedGlobalCol = GlobalOrRootTables.toList.sorted.filter(colByTable.contains)

        expect.eql(Nil, unclassified) and
          expect.eql(Nil, stale) and
          expect((TenantOwnedNotNullTables & HybridSystemOrTenantTables).isEmpty) and
          expect((TenantOwnedNotNullTables & GlobalOrRootTables).isEmpty) and
          expect((HybridSystemOrTenantTables & GlobalOrRootTables).isEmpty) and
          expect.eql(Nil, missingNotNull) and
          expect.eql(Nil, invalidHybrid) and
          expect.eql(Nil, unexpectedGlobalCol)
    }
  }
}
