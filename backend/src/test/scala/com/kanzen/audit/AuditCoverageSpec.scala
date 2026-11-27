package com.kanzen.audit

import com.kanzen.api._
import io.circe.Json
import io.circe.syntax._
import sttp.model.Method
import sttp.tapir.AnyEndpoint
import weaver.SimpleIOSuite

/** Issue #4 — Compile- and test-time guard over:
  *   1. Complete Tapir mutating-endpoint audit coverage across every API module in [[Api]]. 2. Recursive secret masking
  *      in [[SensitiveRedactor]] across camelCase, snake_case, kebab-case, nested objects, and arrays.
  */
object AuditCoverageSpec extends SimpleIOSuite {

  private val allApiEndpoints: List[AnyEndpoint] =
    List(Health.endpoint) ++
      Me.endpoints ++
      Tenants.endpoints ++
      WorkspaceUsers.endpoints ++
      SystemStatus.endpoints ++
      Chat.endpoints ++
      Blobs.endpoints ++
      Properties.endpoints ++
      Locations.endpoints ++
      Defects.endpoints ++
      Assets.endpoints ++
      Valuations.endpoints ++
      AssetEvents.endpoints ++
      Provenance.endpoints ++
      Templates.endpoints ++
      Documents.endpoints ++
      Drive.endpoints ++
      People.endpoints ++
      Vendors.endpoints ++
      Bank.endpoints ++
      Receipts.endpoints ++
      Reconciliation.endpoints ++
      Ledger.endpoints ++
      Expenses.endpoints ++
      Tax.endpoints ++
      Finance.endpoints ++
      Dashboard.endpoints ++
      Tasks.endpoints ++
      Lists.endpoints ++
      Maintenance.endpoints ++
      Products.endpoints ++
      Notifications.endpoints ++
      Extensibility.endpoints ++
      DataQuality.endpoints ++
      Fx.endpoints ++
      Restructure.endpoints ++
      Onboarding.endpoints ++
      Calendar.endpoints ++
      Agent.endpoints ++
      Inbox.endpoints ++
      Collab.endpoints ++
      Unfurl.endpoints ++
      Search.endpoints ++
      NlQuery.endpoints ++
      Backup.endpoints ++
      Wealth.endpoints ++
      Investments.endpoints ++
      Insights.endpoints ++
      Impersonate.endpoints ++
      Roles.endpoints ++
      RbacAdmin.endpoints ++
      Audit.endpoints ++
      Collections.endpoints ++
      Groups.endpoints ++
      Brands.endpoints ++
      Workspace.endpoints ++
      List(Dev.endpoint, Dev.outboxEndpoint, Dev.oauthAuthorizeEndpoint, Dev.oauthTokenEndpoint)

  private val mutatingMethods: Set[Method] = Set(Method.POST, Method.PUT, Method.PATCH, Method.DELETE)

  private def signature(e: AnyEndpoint): String = {
    val m = e.method.map(_.method).getOrElse("ANY")
    val p = e.showPathTemplate(showQueryParam = None)
    s"$m $p"
  }

  /** POST endpoints that perform pure calculations, read-only queries, or local dev JWT minting without mutating domain
    * state.
    */
  val ReadOnlyPostEndpoints: Set[String] = Set(
    "POST /api/bank/accounts/{id}/csv/preview",
    "POST /api/fx/convert",
    "POST /api/fx/rollup",
    "POST /api/products/forecast",
    "POST /api/nl/query",
    "POST /api/backup/validate",
    "POST /api/dev/token",
    "POST /api/dev/oauth2/token"
  )

  /** Every state-changing endpoint across the entire `/api` surface, each wired through `MutationBoundary`,
    * `DomainWriter`, or transactional `AuditRepo.write`. Any newly added write endpoint not listed here fails CI!
    */
  val AuditedMutatingEndpoints: Set[String] = Set(
    // Me & Tenants & WorkspaceUsers & SystemStatus & Workspace
    "PATCH /api/me/colour",
    "PATCH /api/me/photo",
    "DELETE /api/me/photo",
    "POST /api/me/identities/link",
    "DELETE /api/me/identities/{id}",
    "POST /api/tenants",
    "POST /api/tenant/verify",
    "POST /api/tenant/setup/advance",
    "POST /api/workspace/users/invite",
    "POST /api/workspace/users/{id}/resend-invite",
    "DELETE /api/workspace/users/{id}/invite",
    "POST /api/invites/accept",
    "PATCH /api/tenant/preferences",
    "POST /api/workspace/connect",
    "POST /api/workspace/calendar",
    "POST /api/workspace/queues/retry",
    "POST /api/workspace/mailboxes/provision",
    "POST /api/workspace/calendar/sync",
    // Properties, Locations, Defects
    "POST /api/properties",
    "PATCH /api/properties/{id}",
    "POST /api/properties/{id}/archive",
    "POST /api/locations",
    "PATCH /api/locations/{id}",
    "POST /api/locations/{id}/move",
    "DELETE /api/locations/{id}",
    "POST /api/defects",
    "PATCH /api/defects/{id}",
    "POST /api/defects/{id}/status",
    "POST /api/defects/{id}/vendor",
    "POST /api/defects/{id}/task",
    // Assets, Valuations, AssetEvents, Provenance, Templates, Restructure, Collections, Groups, DataQuality
    "POST /api/assets",
    "PATCH /api/assets/{id}",
    "POST /api/assets/{id}/location",
    "POST /api/assets/{id}/custody",
    "POST /api/assets/{id}/hero-photo",
    "POST /api/assets/{id}/valuations",
    "POST /api/assets/{id}/events",
    "POST /api/assets/{id}/warranties",
    "PUT /api/assets/{id}/insurance",
    "POST /api/assets/{id}/parties",
    "DELETE /api/assets/{id}/parties/{partyId}",
    "POST /api/templates",
    "POST /api/templates/{vertical}/migrate-key",
    "POST /api/templates/{vertical}/migrate-option",
    "POST /api/assets/legacy",
    "POST /api/assets/merge",
    "POST /api/assets/split",
    "POST /api/assets/regroup",
    "POST /api/assets/convert",
    "POST /api/assets/reallocate",
    "POST /api/restructure/{opId}/reverse",
    "POST /api/onboarding/imports",
    "PATCH /api/onboarding/imports/{id}/mapping",
    "PATCH /api/onboarding/imports/{id}/rows/{rowId}",
    "POST /api/onboarding/imports/{id}/commit",
    "POST /api/onboarding/imports/{id}/undo",
    "POST /api/collections",
    "PATCH /api/collections/{id}",
    "POST /api/collections/{id}/members",
    "DELETE /api/collections/{id}/members/{assetId}",
    "POST /api/asset-groups",
    "POST /api/assets/{id}/groups",
    "DELETE /api/assets/{id}/groups/{groupId}",
    "POST /api/data-quality/scan",
    "POST /api/quality/scan",
    "PATCH /api/quality/flags/{id}",
    "POST /api/data-quality/{flagId}/resolve",
    "POST /api/data-quality/{flagId}/dismiss",
    // Documents & Drive
    "POST /api/documents",
    "POST /api/documents/{id}/regenerate-thumbs",
    "POST /api/documents/{id}/links",
    "DELETE /api/documents/{id}/links/{targetType}/{targetId}",
    "DELETE /api/documents/{id}/from/{targetType}/{targetId}",
    "DELETE /api/documents/{id}",
    "POST /api/drive/import",
    "POST /api/drive/export",
    // People & Vendors & Brands
    "POST /api/people",
    "POST /api/people/{id}/photo",
    "DELETE /api/people/{id}/photo",
    "POST /api/people/{id}/leave",
    "POST /api/people/{id}/leave/{leaveId}/review",
    "POST /api/people/{id}/offboarding",
    "POST /api/people/{id}/offboarding/{wfId}/items",
    "PATCH /api/people/{id}/offboarding/{wfId}/items/{itemId}",
    "POST /api/people/{id}/offboarding/{wfId}/complete",
    "POST /api/vendors",
    "POST /api/vendors/{id}/properties",
    "POST /api/brands",
    "POST /api/brands/{id}/models",
    "POST /api/brands/{id}/aliases",
    "POST /api/brands/{id}/verify",
    "POST /api/brands/{id}/merge",
    // Bank, Receipts, Reconciliation, Ledger, Expenses, Finance, Fx
    "POST /api/bank/accounts/{id}/connect",
    "POST /api/bank/accounts/{id}/disconnect",
    "POST /api/bank/accounts/{id}/import",
    "POST /api/bank/accounts/{id}/csv/commit",
    "POST /api/bank/accounts/{id}/sync",
    "POST /api/receipts",
    "POST /api/receipts/upload",
    "PATCH /api/receipts/{id}",
    "POST /api/receipts/{id}/reparse",
    "POST /api/receipts/{id}/post-expense",
    "POST /api/receipts/{id}/lines/{lineId}/confirm",
    "POST /api/reconciliation/match",
    "POST /api/reconciliation/transactions/{id}/splits",
    "DELETE /api/reconciliation/transactions/{id}/splits",
    "POST /api/reconciliation/refund-link",
    "POST /api/reconciliation/transfer-link",
    "POST /api/reconciliation/allocate",
    "POST /api/reconciliation/categorize",
    "POST /api/ledger/accounts",
    "POST /api/ledger/transactions",
    "POST /api/ledger/transactions/{id}/reverse",
    "POST /api/ledger/cookbook/post-event",
    "POST /api/ledger/cookbook/sync-outbox",
    "POST /api/ledger/posting-failures/{id}/resolve",
    "POST /api/expenses",
    "POST /api/expenses/{id}/approve",
    "POST /api/expenses/{id}/reject",
    "POST /api/budgets",
    "DELETE /api/budgets/{id}",
    "POST /api/bills",
    "PATCH /api/bills/{id}",
    "POST /api/bills/{id}/skip-cycle",
    "POST /api/bills/{id}/seen",
    "POST /api/finance/reminders/sync",
    "POST /api/payments",
    "POST /api/payments/{id}/mark-paid",
    "POST /api/payment-methods",
    "POST /api/fx/refresh-rates",
    "POST /api/fx/refresh",
    "POST /api/fx/overrides",
    // Tasks, Lists, Maintenance, Products
    "POST /api/task-projects",
    "POST /api/tasks",
    "POST /api/tasks/{id}/complete",
    "PATCH /api/tasks/{id}",
    "DELETE /api/tasks/{id}",
    "POST /api/tasks/{id}/links",
    "DELETE /api/tasks/{id}/links/{targetType}/{targetId}",
    "POST /api/lists",
    "PATCH /api/lists/{id}",
    "POST /api/lists/{id}/items",
    "POST /api/list-items/{id}/approve",
    "POST /api/list-items/{id}/decline",
    "POST /api/lists/{id}/order",
    "POST /api/maintenance",
    "POST /api/maintenance/{id}/complete",
    "POST /api/maintenance/{id}/task",
    "POST /api/products",
    "PATCH /api/products/{id}",
    "POST /api/products/{id}/stock",
    "POST /api/products/{id}/stock-status",
    "POST /api/products/{id}/movements",
    "POST /api/products/{id}/vendors",
    "PATCH /api/products/{id}/vendors/{pvId}",
    "DELETE /api/products/{id}/vendors/{pvId}",
    "POST /api/products/{id}/documents",
    "DELETE /api/products/{id}/documents/{documentId}",
    "POST /api/products/{id}/tasks",
    "DELETE /api/products/{id}/tasks/{taskId}",
    "POST /api/products/{id}/propose-list-item",
    "POST /api/products/{id}/purchase-events",
    "POST /api/products/replenishment/scan",
    "POST /api/products/replenishment/suggestions/{id}/review",
    // Notifications & Devices & Extensibility
    "POST /api/notifications/{id}/read",
    "PUT /api/notifications/preferences",
    "PUT /api/notifications/policy",
    "POST /api/notifications/deferred/release",
    "POST /api/notifications/dlq/replay",
    "DELETE /api/notifications/devices/{token}",
    "POST /api/notification-subscriptions",
    "DELETE /api/notification-subscriptions/{id}",
    "POST /api/devices",
    // Guarded NL Action Proposals
    "POST /api/nl/proposals/{id}/confirm",
    "POST /api/nl/proposals/{id}/dismiss",
    "POST /api/tags",
    "DELETE /api/extensibility/tags/{id}",
    "POST /api/extensibility/tags/{id}/merge",
    "POST /api/tag-links",
    "DELETE /api/tag-links/{tagId}/{entityType}/{entityId}",
    "POST /api/taxonomies",
    "POST /api/taxonomies/{id}/nodes",
    "PATCH /api/extensibility/taxonomies/{id}/nodes/{nodeId}",
    "DELETE /api/extensibility/taxonomies/{id}/nodes/{nodeId}",
    "POST /api/taxonomy-links",
    "POST /api/custom-fields",
    "PATCH /api/custom-fields/{id}",
    "POST /api/extensibility/fields/{id}/migrate-option",
    "POST /api/extensibility/fields/{id}/rename-key",
    "DELETE /api/custom-fields/{id}",
    // Calendar, Agent, Inbox, Collab, Chat
    "POST /api/calendar/events",
    "PATCH /api/calendar/events/{id}",
    "POST /api/calendar/events/{id}/reschedule",
    "DELETE /api/calendar/events/{id}",
    "POST /api/agent/ingest",
    "POST /api/agent/actions/{id}/confirm",
    "POST /api/agent/actions/{id}/reject",
    "POST /api/agent/actions/{id}/auto-execute",
    "POST /api/agent/trust",
    "POST /api/inbox/inboxes/{id}/sync",
    "POST /api/inbox/threads/{id}/assign",
    "POST /api/inbox/threads/{id}/status",
    "POST /api/inbox/threads/{id}/read",
    "POST /api/inbox/threads/{id}/comments",
    "POST /api/inbox/threads/{id}/draft",
    "POST /api/inbox/threads/{id}/send",
    "POST /api/inbox/threads/{id}/task",
    "POST /api/inbox/proposals/{id}/confirm",
    "POST /api/inbox/proposals/{id}/reject",
    "POST /api/inbox/ingest-eml",
    "POST /api/comments",
    "PATCH /api/comments/{id}",
    "POST /api/collab/links",
    "DELETE /api/collab/links/{id}",
    "POST /api/chats",
    // Backup, Wealth, Investments
    "POST /api/backup/export",
    "POST /api/backup/restore",
    "POST /api/wealth/entities",
    "PATCH /api/wealth/entities/{id}",
    "POST /api/wealth/ownership-edges",
    "DELETE /api/wealth/ownership-edges/{id}",
    "POST /api/wealth/accounts",
    "POST /api/wealth/transactions",
    "POST /api/wealth/liabilities",
    "POST /api/wealth/liabilities/{id}/repayments",
    "POST /api/wealth/period-locks",
    "POST /api/wealth/period-locks/{id}/unlock",
    "POST /api/investments/securities",
    "POST /api/investments/securities/{id}/price",
    "POST /api/investments/securities/{id}/price-override",
    "POST /api/investments/lots",
    "POST /api/investments/sell",
    "POST /api/investments/distributions",
    "POST /api/investments/corporate-actions",
    "POST /api/investments/refresh-quotes",
    // Impersonate, Roles, RbacAdmin
    "POST /api/impersonate",
    "POST /api/admin/roles",
    "DELETE /api/admin/roles",
    "PUT /api/admin/permissions",
    "DELETE /api/admin/permissions",
    "POST /api/admin/rbac/sets",
    "PUT /api/admin/rbac/sets/{id}",
    "DELETE /api/admin/rbac/sets/{id}",
    "PUT /api/admin/rbac/sets/{id}/grants",
    "DELETE /api/admin/rbac/sets/{id}/grants",
    "PUT /api/admin/rbac/roles/{role}/parent",
    "POST /api/admin/rbac/roles/{role}/sets",
    "DELETE /api/admin/rbac/roles/{role}/sets/{setId}",
    "POST /api/admin/rbac/teams",
    "PUT /api/admin/rbac/teams/{id}",
    "DELETE /api/admin/rbac/teams/{id}",
    "POST /api/admin/rbac/teams/{id}/members",
    "DELETE /api/admin/rbac/teams/{id}/members/{userId}",
    "POST /api/admin/rbac/teams/{id}/roles",
    "DELETE /api/admin/rbac/teams/{id}/roles/{role}",
    "POST /api/admin/rbac/teams/{id}/scopes",
    "DELETE /api/admin/rbac/teams/{id}/scopes/{propertyId}",
    "POST /api/admin/rbac/users/{userId}/roles",
    "DELETE /api/admin/rbac/users/{userId}/roles/{role}"
  )

  pureTest("every mutating Tapir endpoint in Api is accounted for in the audited-mutations inventory") {
    val actualMutating = allApiEndpoints
      .filter(e => e.method.exists(mutatingMethods.contains))
      .map(signature)
      .toSet

    val accountedFor = AuditedMutatingEndpoints ++ ReadOnlyPostEndpoints
    val unaudited = (actualMutating -- accountedFor).toList.sorted
    val stale = (accountedFor -- actualMutating).toList.sorted
    val overlap = (AuditedMutatingEndpoints & ReadOnlyPostEndpoints).toList.sorted

    expect.eql(Nil, unaudited) and
      expect.eql(Nil, stale) and
      expect.eql(Nil, overlap)
  }

  pureTest("SensitiveRedactor recursively masks all 15 secret/credential/banking keys across naming styles") {
    val raw = Json.obj(
      "title" -> "Connect Coutts & Google".asJson,
      "password" -> "hunter2".asJson,
      "newPassword" -> "hunter3".asJson,
      "secret" -> "s3cr3t".asJson,
      "secret_key" -> "sk_live_123".asJson,
      "access-key" -> "AKIA123456".asJson,
      "nested" -> Json.obj(
        "token" -> "apns-push-tok".asJson,
        "refreshToken" -> "rt_999".asJson,
        "privateKey" -> "-----BEGIN PRIVATE KEY-----".asJson,
        "serviceAccountJson" -> """{"private_key":"secret"}""".asJson,
        "json_key" -> "raw-json-key".asJson,
        "safeLabel" -> "Coutts Current".asJson
      ),
      "items" -> Json.arr(
        Json.obj(
          "ssn" -> "123-45-6789".asJson,
          "niNumber" -> "QQ123456C".asJson,
          "iban" -> "GB29NWBK60161331926819".asJson,
          "sort_code" -> "18-00-02".asJson,
          "accountNumber" -> "12345678".asJson,
          "amountMinor" -> 5000L.asJson
        )
      )
    )

    val redacted = SensitiveRedactor.redact(raw)
    val dump = redacted.noSpaces

    expect(redacted.hcursor.get[String]("title").contains("Connect Coutts & Google")) and
      expect(redacted.hcursor.get[String]("password").contains("[REDACTED]")) and
      expect(redacted.hcursor.get[String]("newPassword").contains("[REDACTED]")) and
      expect(redacted.hcursor.get[String]("secret").contains("[REDACTED]")) and
      expect(redacted.hcursor.get[String]("secret_key").contains("[REDACTED]")) and
      expect(redacted.hcursor.get[String]("access-key").contains("[REDACTED]")) and
      expect(redacted.hcursor.downField("nested").get[String]("token").contains("[REDACTED]")) and
      expect(redacted.hcursor.downField("nested").get[String]("refreshToken").contains("[REDACTED]")) and
      expect(redacted.hcursor.downField("nested").get[String]("privateKey").contains("[REDACTED]")) and
      expect(redacted.hcursor.downField("nested").get[String]("serviceAccountJson").contains("[REDACTED]")) and
      expect(redacted.hcursor.downField("nested").get[String]("json_key").contains("[REDACTED]")) and
      expect(redacted.hcursor.downField("nested").get[String]("safeLabel").contains("Coutts Current")) and
      expect(redacted.hcursor.downField("items").downArray.get[String]("ssn").contains("[REDACTED]")) and
      expect(redacted.hcursor.downField("items").downArray.get[String]("niNumber").contains("[REDACTED]")) and
      expect(redacted.hcursor.downField("items").downArray.get[String]("iban").contains("[REDACTED]")) and
      expect(redacted.hcursor.downField("items").downArray.get[String]("sort_code").contains("[REDACTED]")) and
      expect(redacted.hcursor.downField("items").downArray.get[String]("accountNumber").contains("[REDACTED]")) and
      expect(redacted.hcursor.downField("items").downArray.get[Long]("amountMinor").contains(5000L)) and
      expect(!dump.contains("hunter2")) and
      expect(!dump.contains("BEGIN PRIVATE KEY")) and
      expect(!dump.contains("GB29NWBK"))
  }
}
