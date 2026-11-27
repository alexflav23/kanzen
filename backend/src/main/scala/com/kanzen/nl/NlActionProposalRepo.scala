package com.kanzen.nl

import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.util.UUID

final case class NlProposalRow(
    id: UUID,
    tenantId: UUID,
    createdBy: UUID,
    prompt: String,
    actionType: String,
    summary: String,
    fields: Json,
    status: String,
    resultEntityType: Option[String],
    resultEntityId: Option[UUID]
)

/** Issue #17 — Tenant-scoped persistence for guarded NL action proposals (`nl_action_proposals`). Proposals are
  * inserted with `status = 'pending'` during `POST /api/nl/query` WITHOUT mutating domain tables, and only transition
  * to `'confirmed'` (executing the domain write inside `MutationBoundary`) on `POST /api/nl/proposals/:id/confirm`.
  */
object NlActionProposalRepo {
  private val cols =
    fr"id, tenant_id, created_by, prompt, action_type, summary, fields, status, result_entity_type, result_entity_id"

  def create(
      tenantId: UUID,
      createdBy: UUID,
      prompt: String,
      actionType: String,
      summary: String,
      fields: Json
  ): ConnectionIO[NlProposalRow] =
    (fr"""insert into nl_action_proposals (tenant_id, created_by, prompt, action_type, summary, fields, status)
          values ($tenantId, $createdBy, $prompt, $actionType, $summary, $fields, 'pending')
          returning""" ++ cols).query[NlProposalRow].unique

  def find(id: UUID, tenantId: UUID): ConnectionIO[Option[NlProposalRow]] =
    (fr"select" ++ cols ++ fr"from nl_action_proposals where id = $id and tenant_id = $tenantId")
      .query[NlProposalRow]
      .option

  def markConfirmed(
      id: UUID,
      tenantId: UUID,
      confirmedBy: UUID,
      resultEntityType: String,
      resultEntityId: UUID
  ): ConnectionIO[Int] =
    sql"""update nl_action_proposals
          set status = 'confirmed',
              confirmed_by = $confirmedBy,
              result_entity_type = $resultEntityType,
              result_entity_id = $resultEntityId,
              decided_at = now()
          where id = $id and tenant_id = $tenantId and status = 'pending'""".update.run

  def markDismissed(id: UUID, tenantId: UUID, actorId: UUID): ConnectionIO[Int] =
    sql"""update nl_action_proposals
          set status = 'dismissed',
              confirmed_by = $actorId,
              decided_at = now()
          where id = $id and tenant_id = $tenantId and status = 'pending'""".update.run
}
