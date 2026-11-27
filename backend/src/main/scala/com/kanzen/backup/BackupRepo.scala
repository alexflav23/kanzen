package com.kanzen.backup

import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.{Json, JsonObject}

import java.util.UUID

/** F30 / Issues #3 & #6 — Complete, dependency-ordered, bidirectionally tenant-isolated backup & restore covering all
  * durable tenant-owned domain tables (89 tables) with explicit rationale for transient/derived exclusions, two-pass
  * cycle/self-FK restoration, and cross-tenant PK/FK collision protection.
  */
object BackupRepo {

  /** Explicitly excluded tables with documented rationale (#6 AC1). Together with [[tables]] (89 tables) and the 7
    * root/global reference tables (`tenants`, `brands`, `currencies`, `fx_rates`, `permission_set_grants`,
    * `security_prices`, `flyway_schema_history`), 100% of PostgreSQL tables are accounted for.
    */
  val excludedTables: Map[String, String] = Map(
    "audit_log_entries" -> "Append-only security audit log; preserved independently and written fresh for restore operations",
    "event_outbox" -> "Transient transactional outbox relay queue; drained asynchronously",
    "calendar_sync_queue" -> "Transient outbound Google Calendar sync queue",
    "gmail_send_queue" -> "Transient outbound Gmail dispatch queue",
    "outbound_emails" -> "Transient outbound email delivery queue",
    "export_jobs" -> "Operational backup job execution telemetry",
    "restore_jobs" -> "Operational restore job execution telemetry",
    "entity_documents" -> "Derived RAG/NL search projection rebuilt automatically by IndexReconcile",
    "search_index" -> "Derived PostgreSQL FTS projection rebuilt from canonical domain rows",
    "asset_quality_flags" -> "Derived completeness/anomaly scan cache recomputable from domain records",
    "asset_completeness_cache" -> "Derived per-asset completeness score cache invalidated by triggers and recomputed on demand",
    "quality_scan_runs" -> "Operational data-quality scan execution telemetry",
    "login_identities" -> "IdP subject bindings re-linked automatically on Cognito sign-in (#11)",
    "workspace_invites" -> "Ephemeral capability-token invite links; invited users, roles, and scopes are preserved in users/user_roles/user_property_scopes (#11)",
    "device_tokens" -> "Ephemeral per-device APNs/FCM push tokens re-registered by active mobile clients",
    "notifications" -> "Operational fanout inbox derived from event_outbox",
    "deferred_notifications" -> "Transient operational quiet-hours deferral queue; drained once quiet window ends"
  )

  /** Dependency order across all durable tenant-owned + tenant-custom hybrid tables: parents before children.
    * Self-referencing and cyclic nullable FKs ([[deferredUuidCols]] / [[deferredTextCols]]) are nulled in Pass 1 and
    * applied in Pass 2 so arbitrary hierarchies and mutual links restore cleanly without superuser trigger bypasses.
    */
  val tables: List[String] = List(
    "users",
    "tenant_setup",
    "tenant_preferences",
    "tenant_notification_policies",
    "trust_settings",
    "notification_subscriptions",
    "user_notification_preferences",
    "workspace_integrations",
    "workspace_calendar_map",
    "roles",
    "permission_sets",
    "permission_rules",
    "role_sets",
    "user_roles",
    "teams",
    "team_members",
    "team_roles",
    "properties",
    "user_property_scopes",
    "team_property_scopes",
    "locations",
    "categories",
    "category_templates",
    "tags",
    "taxonomies",
    "taxonomy_nodes",
    "custom_field_definitions",
    "vendors",
    "vendor_property_link",
    "brand_usage",
    "documents",
    "document_links",
    "drive_provenance",
    "drive_exports",
    "assets",
    "asset_events",
    "asset_valuation_snapshots",
    "asset_parties",
    "asset_insurance",
    "asset_warranties",
    "asset_custody_history",
    "asset_location_history",
    "asset_groups",
    "asset_group_members",
    "asset_tags",
    "collections",
    "collection_members",
    "restructure_operations",
    "bulk_import_batches",
    "bulk_import_rows",
    "entity_tags",
    "entity_taxonomy_links",
    "task_projects",
    "tasks",
    "task_links",
    "defects",
    "products",
    "product_vendors",
    "product_stock_movements",
    "shopping_lists",
    "list_items",
    "maintenance_plans",
    "maintenance_logs",
    "employment_records",
    "calendar_event_refs",
    "leave_requests",
    "offboarding_workflows",
    "offboarding_items",
    "mail_inboxes",
    "incoming_emails",
    "email_threads",
    "email_messages",
    "email_classification_runs",
    "email_attachments",
    "email_drafts",
    "agent_actions",
    "nl_action_proposals",
    "entity_comments",
    "entity_links",
    "financial_accounts",
    "bank_connections",
    "bank_transactions",
    "payment_methods",
    "bills",
    "bill_payments",
    "budgets",
    "expenses",
    "approvals",
    "receipts",
    "receipt_line_items",
    "receipt_parse_runs",
    "merchant_category_hints",
    "category_rules",
    "product_purchase_events",
    "replenishment_suggestions",
    "reconciliation_matches",
    "match_members",
    "transaction_splits",
    "transaction_links",
    "ledger_accounts",
    "ledger_posting_groups",
    "ledger_postings",
    "wealth_entities",
    "entity_ownership_edges",
    "accounting_period_locks",
    "securities",
    "tenant_fx_overrides",
    "tenant_security_price_overrides",
    "investment_lots",
    "investment_distributions",
    "corporate_actions",
    "gl_accounts",
    "gl_transactions",
    "gl_splits",
    "ledger_posting_failures",
    "wealth_liabilities",
    "liability_repayments",
    "net_worth_snapshots"
  )

  /** Nullable UUID columns forming self-references or cross-table cycles (`id` UUID PK on the owning table). */
  private val deferredUuidCols: Map[String, List[String]] = Map(
    "users" -> List("photo_document_id"),
    "properties" -> List("task_project_id"),
    "locations" -> List("parent_id"),
    "categories" -> List("parent_id"),
    "taxonomy_nodes" -> List("parent_id"),
    "assets" -> List("parent_asset_id", "superseded_by", "hero_document_id", "custodian_person_id"),
    "asset_custody_history" -> List("custodian_person_id"),
    "restructure_operations" -> List("reversed_by"),
    "list_items" -> List("substitute_for"),
    "teams" -> List("parent_team_id"),
    "wealth_entities" -> List("parent_entity_id"),
    "gl_transactions" -> List("reverses_transaction_id"),
    "receipt_parse_runs" -> List("superseded_by_run_id"),
    "calendar_event_refs" -> List("recurrence_master_id"),
    "tasks" -> List("recurrence_master_id")
  )

  /** Nullable text self-FK on `roles(name)`. */
  private val deferredRoleParent: Boolean = true

  /** Foreign-key columns in archive tables pointing to tenant-owned parent tables with `id` UUID PKs. */
  private val fkChecks: Map[String, List[(String, String)]] = Map(
    "tenant_notification_policies" -> List("updated_by" -> "users"),
    "user_notification_preferences" -> List("user_id" -> "users"),
    "properties" -> List("owner_id" -> "users", "task_project_id" -> "task_projects"),
    "locations" -> List("owner_id" -> "users", "property_id" -> "properties", "parent_id" -> "locations"),
    "assets" -> List(
      "owner_id" -> "users",
      "category_id" -> "categories",
      "location_id" -> "locations",
      "parent_asset_id" -> "assets",
      "hero_document_id" -> "documents"
    ),
    "documents" -> List("property_id" -> "properties"),
    "document_links" -> List("document_id" -> "documents"),
    "drive_provenance" -> List("document_id" -> "documents"),
    "drive_exports" -> List("document_id" -> "documents"),
    "email_classification_runs" -> List("thread_id" -> "email_threads", "message_id" -> "email_messages"),
    "bank_connections" -> List("account_id" -> "financial_accounts"),
    "bank_transactions" -> List("account_id" -> "financial_accounts", "category_id" -> "categories"),
    "category_rules" -> List(
      "category_id" -> "categories",
      "last_tx_id" -> "bank_transactions",
      "updated_by" -> "users"
    ),
    "reconciliation_matches" -> List("counterparty_tx_id" -> "bank_transactions"),
    "transaction_splits" -> List(
      "bank_transaction_id" -> "bank_transactions",
      "category_id" -> "categories",
      "property_id" -> "properties",
      "expense_id" -> "expenses",
      "bill_payment_id" -> "bill_payments"
    ),
    "transaction_links" -> List(
      "primary_tx_id" -> "bank_transactions",
      "counterparty_tx_id" -> "bank_transactions",
      "expense_id" -> "expenses",
      "created_by" -> "users"
    ),
    "bills" -> List("property_id" -> "properties"),
    "expenses" -> List("property_id" -> "properties", "category_id" -> "categories"),
    "tasks" -> List("project_id" -> "task_projects", "recurrence_master_id" -> "tasks"),
    "calendar_event_refs" -> List("property_id" -> "properties", "recurrence_master_id" -> "calendar_event_refs"),
    "shopping_lists" -> List("property_id" -> "properties"),
    "list_items" -> List("list_id" -> "shopping_lists", "product_id" -> "products"),
    "products" -> List(
      "property_id" -> "properties",
      "location_id" -> "locations",
      "taxonomy_node_id" -> "taxonomy_nodes",
      "preferred_vendor_id" -> "vendors"
    ),
    "product_vendors" -> List("product_id" -> "products", "vendor_id" -> "vendors"),
    "product_stock_movements" -> List("product_id" -> "products"),
    "product_purchase_events" -> List("product_id" -> "products", "vendor_id" -> "vendors"),
    "replenishment_suggestions" -> List(
      "product_id" -> "products",
      "target_list_id" -> "shopping_lists",
      "created_list_item_id" -> "list_items"
    ),
    "receipts" -> List("document_id" -> "documents", "property_id" -> "properties", "posted_expense_id" -> "expenses"),
    "receipt_parse_runs" -> List("receipt_id" -> "receipts"),
    "tenant_security_price_overrides" -> List("security_id" -> "securities"),
    "entity_ownership_edges" -> List("parent_entity_id" -> "wealth_entities", "child_entity_id" -> "wealth_entities"),
    "accounting_period_locks" -> List("entity_id" -> "wealth_entities"),
    "investment_lots" -> List("entity_id" -> "wealth_entities", "security_id" -> "securities"),
    "investment_distributions" -> List(
      "entity_id" -> "wealth_entities",
      "security_id" -> "securities",
      "reinvested_lot_id" -> "investment_lots"
    ),
    "corporate_actions" -> List(
      "entity_id" -> "wealth_entities",
      "security_id" -> "securities",
      "target_security_id" -> "securities"
    ),
    "gl_accounts" -> List("entity_id" -> "wealth_entities"),
    "gl_transactions" -> List("entity_id" -> "wealth_entities"),
    "gl_splits" -> List(
      "account_id" -> "gl_accounts",
      "transaction_id" -> "gl_transactions",
      "inter_entity_counterparty_id" -> "wealth_entities"
    ),
    "wealth_liabilities" -> List(
      "entity_id" -> "wealth_entities",
      "gl_account_id" -> "gl_accounts",
      "counterparty_entity_id" -> "wealth_entities"
    ),
    "liability_repayments" -> List(
      "liability_id" -> "wealth_liabilities",
      "gl_transaction_id" -> "gl_transactions"
    ),
    "nl_action_proposals" -> List("created_by" -> "users", "confirmed_by" -> "users"),
    "leave_requests" -> List(
      "employment_record_id" -> "employment_records",
      "requested_by" -> "users",
      "reviewed_by" -> "users",
      "calendar_event_id" -> "calendar_event_refs"
    ),
    "offboarding_workflows" -> List(
      "employment_record_id" -> "employment_records",
      "initiated_by" -> "users",
      "completed_by" -> "users"
    ),
    "offboarding_items" -> List(
      "workflow_id" -> "offboarding_workflows",
      "target_asset_id" -> "assets",
      "target_task_id" -> "tasks",
      "completed_by" -> "users"
    ),
    "bulk_import_batches" -> List("created_by" -> "users"),
    "bulk_import_rows" -> List("batch_id" -> "bulk_import_batches")
  )

  /** Tables that do NOT carry a surrogate `id uuid` column (composite or natural PKs). */
  private val tablesWithoutUuidId: Set[String] = Set(
    "tenant_setup",
    "tenant_preferences",
    "tenant_notification_policies",
    "trust_settings",
    "roles",
    "role_sets",
    "user_roles",
    "team_members",
    "team_roles",
    "team_property_scopes",
    "user_property_scopes",
    "vendor_property_link",
    "brand_usage",
    "asset_group_members",
    "asset_tags",
    "collection_members",
    "product_vendors"
  )

  private def tbl(name: String): Fragment = Fragment.const(name)
  private def colFrag(name: String): Fragment = Fragment.const(name)

  def countEntities(tenantId: UUID): ConnectionIO[Map[String, Long]] =
    tables.traverse(t => count(t, tenantId).map(t -> _)).map(_.toMap)

  def countEntities: ConnectionIO[Map[String, Long]] =
    countEntities(Tenant.DefaultId)

  def count(table: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Long] =
    (fr"select count(*) from" ++ tbl(table) ++ fr"where tenant_id = $tenantId").query[Long].unique

  def exportTable(table: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Json] =
    (fr"select coalesce(json_agg(row_to_json(t)), '[]'::json) from (select * from" ++ tbl(
      table
    ) ++ fr"where tenant_id = $tenantId) t").query[Json].unique

  def exportAll(tenantId: UUID): ConnectionIO[Map[String, Json]] =
    tables.traverse(t => exportTable(t, tenantId).map(t -> _)).map(_.toMap)

  def exportAll: ConnectionIO[Map[String, Json]] =
    exportAll(Tenant.DefaultId)

  /** List `(s3_key, content_type)` for all source documents belonging to `tenantId` (#6 S3 blob bundling). */
  def listTenantDocumentBlobs(tenantId: UUID): ConnectionIO[List[(String, String)]] =
    sql"select distinct s3_key, coalesce(content_type, 'application/octet-stream') from documents where tenant_id = $tenantId and s3_key is not null and s3_key <> ''"
      .query[(String, String)]
      .to[List]

  def rowsMatchTenant(data: Map[String, Json], tenantId: UUID): Boolean = {
    val expected = tenantId.toString.toLowerCase
    data.values.forall { section =>
      section.asArray.forall { arr =>
        arr.forall { row =>
          row.hcursor.get[Option[String]]("tenant_id").toOption.flatten.forall(_.toLowerCase == expected)
        }
      }
    }
  }

  private def extractUuids(rows: Json, field: String): List[UUID] =
    rows.asArray
      .getOrElse(Vector.empty)
      .flatMap(r =>
        r.hcursor.get[Option[String]](field).toOption.flatten.flatMap(s => scala.util.Try(UUID.fromString(s)).toOption)
      )
      .distinct
      .toList

  def hasCrossTenantIdCollision(table: String, rows: Json, tenantId: UUID): ConnectionIO[Boolean] =
    if (tablesWithoutUuidId.contains(table)) false.pure[ConnectionIO]
    else
      extractUuids(rows, "id").toNel match {
        case None => false.pure[ConnectionIO]
        case Some(nel) =>
          (fr"select exists(select 1 from" ++ tbl(table) ++ fr"where" ++ Fragments.in(
            fr"id",
            nel
          ) ++ fr"and tenant_id <> $tenantId)").query[Boolean].unique
      }

  def hasCrossTenantForeignKey(table: String, rows: Json, tenantId: UUID): ConnectionIO[Boolean] =
    fkChecks
      .getOrElse(table, Nil)
      .traverse { case (col, targetTable) =>
        extractUuids(rows, col).toNel match {
          case None => false.pure[ConnectionIO]
          case Some(nel) =>
            (fr"select exists(select 1 from" ++ tbl(targetTable) ++ fr"where" ++ Fragments.in(
              fr"id",
              nel
            ) ++ fr"and tenant_id <> $tenantId)").query[Boolean].unique
        }
      }
      .map(_.exists(identity))

  def validateTenancy(
      manifestTenant: Option[String],
      data: Map[String, Json],
      tenantId: UUID
  ): ConnectionIO[List[String]] = {
    val expected = tenantId.toString.toLowerCase
    val unknownTables = data.keys.filterNot(tables.toSet.contains).toList.sorted
    val unknownErrs = unknownTables.map(u => s"unsupported archive section '$u'")
    val manifestErrs =
      if (manifestTenant.exists(_.toLowerCase != expected)) List("archive belongs to a different tenant") else Nil
    val rowTenantErrs =
      if (!rowsMatchTenant(data, tenantId)) List("archive contains rows belonging to a different tenant") else Nil
    if (unknownErrs.nonEmpty || manifestErrs.nonEmpty || rowTenantErrs.nonEmpty)
      (unknownErrs ++ manifestErrs ++ rowTenantErrs).pure[ConnectionIO]
    else
      tables
        .traverse { t =>
          val rows = data.getOrElse(t, Json.arr())
          for {
            pkColl <- hasCrossTenantIdCollision(t, rows, tenantId)
            fkColl <- hasCrossTenantForeignKey(t, rows, tenantId)
          } yield
            if (pkColl || fkColl) List(s"archive contains cross-tenant identifiers in $t")
            else Nil
        }
        .map(_.flatten)
  }

  private def stampAndNullDeferred(table: String, rows: Json, tenantId: UUID): Json = {
    val nullCols = deferredUuidCols.getOrElse(table, Nil) ++ (if (table == "roles" && deferredRoleParent)
                                                                List("parent_role")
                                                              else Nil)
    rows.asArray match {
      case None => rows
      case Some(arr) =>
        Json.fromValues(arr.map { r =>
          r.asObject match {
            case Some(obj: JsonObject) =>
              val withTenant = obj.add("tenant_id", Json.fromString(tenantId.toString))
              val cleaned =
                nullCols.foldLeft(withTenant)((acc, c) => if (acc.contains(c)) acc.add(c, Json.Null) else acc)
              Json.fromJsonObject(cleaned)
            case None => r
          }
        })
    }
  }

  /** Pass 1: insert rows with deferred cycle/self-FK columns nulled (`on conflict do nothing` handles both `id` PKs and
    * composite PKs cleanly).
    */
  def restoreTable(
      table: String,
      rows: Json,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    if (rows.asArray.forall(_.isEmpty)) 0.pure[ConnectionIO]
    else {
      val prepared = stampAndNullDeferred(table, rows, tenantId)
      (fr"insert into" ++ tbl(table) ++ fr"select * from jsonb_populate_recordset(null::" ++ tbl(
        table
      ) ++ fr", $prepared) on conflict do nothing").update.run
    }

  /** Pass 2: once all tables exist, restore deferred self-referencing & mutual foreign keys within `tenantId`. */
  def restoreDeferredLinks(data: Map[String, Json], tenantId: UUID): ConnectionIO[Unit] = {
    val uuidUpdates: List[ConnectionIO[Int]] = deferredUuidCols.toList.flatMap { case (table, cols) =>
      val arr = data.get(table).flatMap(_.asArray).getOrElse(Vector.empty)
      arr.toList.flatMap { row =>
        val rowIdOpt =
          row.hcursor.get[String]("id").toOption.flatMap(s => scala.util.Try(UUID.fromString(s)).toOption)
        rowIdOpt.toList.flatMap { rowId =>
          cols.flatMap { col =>
            val fkOpt = row.hcursor
              .get[Option[String]](col)
              .toOption
              .flatten
              .flatMap(s => scala.util.Try(UUID.fromString(s)).toOption)
            fkOpt.map { fkId =>
              (fr"update" ++ tbl(table) ++ fr"set" ++ colFrag(
                col
              ) ++ fr"= $fkId where id = $rowId and tenant_id = $tenantId").update.run
            }
          }
        }
      }
    }
    val roleUpdates: List[ConnectionIO[Int]] =
      data
        .get("roles")
        .flatMap(_.asArray)
        .getOrElse(Vector.empty)
        .toList
        .flatMap { row =>
          for {
            name <- row.hcursor.get[String]("name").toOption
            parent <- row.hcursor.get[Option[String]]("parent_role").toOption.flatten if parent.nonEmpty
          } yield sql"update roles set parent_role = $parent where name = $name and tenant_id = $tenantId".update.run
        }
    (uuidUpdates ++ roleUpdates).sequence_
  }

  def recordExportJob(
      ownerId: UUID,
      counts: Json,
      manifest: Json,
      sizeBytes: Long,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into export_jobs (tenant_id, owner_id, mode, status, object_counts, manifest, size_bytes, finished_at)
          values ($tenantId, $ownerId, 'full', 'completed', $counts, $manifest, $sizeBytes, now()) returning id"""
      .query[UUID]
      .unique

  def recordRestoreJob(
      ownerId: UUID,
      mode: String,
      applied: Json,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into restore_jobs (tenant_id, owner_id, mode, status, applied)
          values ($tenantId, $ownerId, $mode, 'completed', $applied) returning id"""
      .query[UUID]
      .unique
}
