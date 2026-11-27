package com.kanzen.agent

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

/** F25 — classification + action mapping (Claude/Bedrock in production; rules here). */
object AgentService {
  def classify(subject: String): String = {
    val s = subject.toLowerCase
    if (s.contains("invoice") || s.contains("statement") || s.contains("bill")) "Bill / Invoice"
    else if (s.contains("receipt")) "Receipt"
    else if (s.contains("delivery") || s.contains("dispatched") || s.contains("shipped")) "Delivery"
    else if (s.contains("appointment") || s.contains("booking")) "Booking"
    else "Other"
  }

  def proposedActions(category: String): List[String] = category match {
    case "Delivery" => List("create_task", "create_event")
    case "Bill / Invoice" => List("file_document", "reconcile_bill")
    case "Receipt" => List("file_document", "create_receipt", "propose_asset")
    case "Booking" => List("create_event")
    case _ => Nil
  }
}

object AgentRepo {
  def ingest(
      mailbox: String,
      from: String,
      subject: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[(UUID, String)] = {
    val category = AgentService.classify(subject)
    sql"""insert into incoming_emails (tenant_id, mailbox, from_addr, subject, category)
          values ($tenantId, $mailbox, $from, $subject, $category) returning id"""
      .query[UUID]
      .unique
      .map(id => (id, category))
  }

  def propose(emailId: UUID, actionType: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[UUID] =
    sql"insert into agent_actions (tenant_id, email_id, action_type) values ($tenantId, $emailId, $actionType) returning id"
      .query[UUID]
      .unique

  def confirm(actionId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update agent_actions set status = 'executed' where id = $actionId and tenant_id = $tenantId".update.run

  def reject(actionId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update agent_actions set status = 'rejected' where id = $actionId and tenant_id = $tenantId".update.run

  /** Proposed actions joined to their email's category/subject (the Triage stream). */
  def listActions(tenantId: UUID, status: String): ConnectionIO[List[AgentActionRow]] =
    sql"""select a.id, a.email_id, a.action_type, a.status, e.category, e.subject
          from agent_actions a join incoming_emails e on e.id = a.email_id and e.tenant_id = $tenantId
          where a.status = $status and a.tenant_id = $tenantId
          order by a.created_at desc""".query[AgentActionRow].to[List]

  /** (category, current status, actionType) behind an action within `tenantId` — drives F27 trust enforcement across
    * both legacy `incoming_emails` and collaborative-inbox `email_classification_runs` proposals.
    */
  def actionCategoryAndType(
      actionId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Option[(String, String, String)]] =
    sql"""select coalesce(e.category, r.category, 'Other'), a.status, a.action_type
          from agent_actions a
          left join incoming_emails e on e.id = a.email_id and e.tenant_id = $tenantId
          left join email_classification_runs r on r.id = a.classification_run_id and r.tenant_id = $tenantId
          where a.id = $actionId and a.tenant_id = $tenantId""".query[(String, String, String)].option

  def actionCategory(
      actionId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Option[(String, String)]] =
    actionCategoryAndType(actionId, tenantId).map(_.map { case (cat, st, _) => (cat, st) })
}

final case class AgentActionRow(
    id: UUID,
    emailId: UUID,
    actionType: String,
    status: String,
    category: Option[String],
    subject: Option[String]
)
