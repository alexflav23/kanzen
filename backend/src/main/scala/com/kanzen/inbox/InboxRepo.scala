package com.kanzen.inbox

import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

/** F26 — unified Inbox: live counts across the review streams, scoped to `tenantId`. */
object InboxRepo {
  def counts(tenantId: UUID = com.kanzen.tenant.Tenant.DefaultId): ConnectionIO[Map[String, Long]] =
    for {
      agent <- sql"select count(*) from agent_actions where status = 'proposed' and tenant_id = $tenantId"
        .query[Long]
        .unique
      reconciliation <-
        sql"select count(*) from bank_transactions where reconciliation_state = 'unmatched' and tenant_id = $tenantId"
          .query[Long]
          .unique
    } yield Map("agent" -> agent, "reconciliation" -> reconciliation)

  def counts: ConnectionIO[Map[String, Long]] = counts(com.kanzen.tenant.Tenant.DefaultId)
}
