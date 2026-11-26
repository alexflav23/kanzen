package com.kanzen.audit

import cats.data.NonEmptyList
import com.kanzen.auth.Principal
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.time.Instant
import java.util.UUID

/** Append-only audit log (`audit_log_entries`). Meaningful actions — especially security-sensitive ones like
  * impersonation — write an immutable entry here. The read side (F19/W2) powers the platform action log + per-entity
  * activity feeds; it's never mutated (corrections are new events).
  */
object AuditRepo {

  /** One audit entry with both effective (`actorId`) and real (`realActorId`) display names resolved. */
  final case class AuditRow(
      id: UUID,
      at: Instant,
      actorType: String,
      actorId: Option[UUID],
      actorName: Option[String],
      action: String,
      targetType: Option[String],
      targetId: Option[UUID],
      detail: Json,
      realActorId: Option[UUID] = None,
      realActorName: Option[String] = None,
      correlationId: Option[String] = None,
      outcome: String = "allow"
  )

  private val selectCols =
    fr"""select e.id, e.at, e.actor_type, e.actor_id, u.display_name, e.action, e.target_type, e.target_id, e.detail,
                e.real_actor_id, ru.display_name, e.correlation_id, e.outcome
         from audit_log_entries e
         left join users u on u.id = e.actor_id
         left join users ru on ru.id = e.real_actor_id"""

  /** The platform action log — newest first, keyset-paginated by `at` (`before`), strictly scoped to `tenantId`, with
    * optional actor/action/target filters. `limit` is clamped by the caller.
    */
  def list(
      limit: Int,
      before: Option[Instant] = None,
      actor: Option[UUID] = None,
      action: Option[String] = None,
      targetType: Option[String] = None,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[AuditRow]] = {
    val conds = NonEmptyList.of(
      fr"e.tenant_id = $tenantId"
    ) ++ List(
      before.map(b => fr"e.at < $b"),
      actor.map(a => fr"(e.actor_id = $a or e.real_actor_id = $a)"),
      action.map(a => fr"e.action = $a"),
      targetType.map(t => fr"e.target_type = $t")
    ).flatten
    val where = fr"where" ++ conds.reduceLeft((x, y) => x ++ fr"and" ++ y)
    (selectCols ++ where ++ fr"order by e.at desc limit $limit").query[AuditRow].to[List]
  }

  /** The activity feed for a single entity (its audit trail), newest first, strictly scoped to `tenantId`. */
  def forTarget(
      targetType: String,
      targetId: UUID,
      limit: Int,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[AuditRow]] =
    (selectCols ++
      fr"where e.tenant_id = $tenantId and e.target_type = $targetType and e.target_id = $targetId order by e.at desc limit $limit")
      .query[AuditRow]
      .to[List]

  /** Distinct action keys present in `tenantId` (for the audit-log filter dropdown). */
  def distinctActions(tenantId: UUID): ConnectionIO[List[String]] =
    sql"select distinct action from audit_log_entries where tenant_id = $tenantId order by action"
      .query[String]
      .to[List]

  def distinctActions: ConnectionIO[List[String]] =
    distinctActions(Tenant.DefaultId)

  def write(
      actorType: String,
      actorId: Option[UUID],
      action: String,
      targetType: Option[String],
      targetId: Option[UUID],
      detail: Json,
      ownerId: Option[UUID],
      tenantId: UUID = Tenant.DefaultId,
      realActorId: Option[UUID] = None,
      correlationId: Option[String] = None,
      outcome: String = "allow"
  ): ConnectionIO[Int] = {
    val safeDetail = SensitiveRedactor.redact(detail)
    val effectiveRealActor = realActorId.orElse(actorId)
    sql"""insert into audit_log_entries
            (tenant_id, actor_type, actor_id, real_actor_id, correlation_id, outcome, action, target_type, target_id, detail, owner_id)
          values
            ($tenantId, $actorType, $actorId, $effectiveRealActor, $correlationId, $outcome, $action, $targetType, $targetId, $safeDetail, $ownerId)""".update.run
  }

  /** Record a forbidden/denied attempt on a sensitive endpoint (`outcome = 'denied'`). */
  def writeDenied(
      p: Principal,
      action: String,
      targetType: Option[String],
      targetId: Option[UUID],
      detail: Json = Json.obj(),
      correlationId: Option[String] = None
  ): ConnectionIO[Int] =
    write(
      actorType = "user",
      actorId = Some(p.userId),
      action = action,
      targetType = targetType,
      targetId = targetId,
      detail = detail,
      ownerId = Some(p.userId),
      tenantId = p.tenantId,
      realActorId = p.impersonatedBy.orElse(Some(p.userId)),
      correlationId = correlationId,
      outcome = "denied"
    )
}
