package com.kanzen.notify

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.util.UUID

/** A subscription joined to its user's role (the role drives F02 trimming at fan-out). */
final case class Subscription(
    id: UUID,
    userId: UUID,
    ownerId: UUID,
    role: String,
    pattern: String,
    channels: Json,
    active: Boolean
)

object SubscriptionRepo {

  def matches(pattern: String, eventType: String): Boolean =
    pattern == "*" ||
      pattern == eventType ||
      (pattern.endsWith(".*") && eventType.startsWith(pattern.dropRight(1)))

  /** All active subscriptions in `tenantId`, filtered to those matching the event type. */
  def matching(eventType: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[Subscription]] =
    all(tenantId).map(_.filter(s => matches(s.pattern, eventType)))

  private def all(tenantId: UUID): ConnectionIO[List[Subscription]] =
    sql"""select s.id, s.user_id, s.owner_id, u.role, s.event_type_pattern, s.channels, s.active
          from notification_subscriptions s join users u on u.id = s.user_id
          where s.active and s.tenant_id = $tenantId and u.tenant_id = $tenantId""".query[Subscription].to[List]

  def forUser(userId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[Subscription]] =
    sql"""select s.id, s.user_id, s.owner_id, u.role, s.event_type_pattern, s.channels, s.active
          from notification_subscriptions s join users u on u.id = s.user_id
          where s.user_id = $userId and s.tenant_id = $tenantId
          order by s.event_type_pattern""".query[Subscription].to[List]

  def create(
      ownerId: UUID,
      userId: UUID,
      pattern: String,
      channels: Json,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into notification_subscriptions (tenant_id, owner_id, user_id, event_type_pattern, channels)
          values ($tenantId, $ownerId, $userId, $pattern, $channels) returning id""".query[UUID].unique

  /** Self + tenant-scoped delete (returns rows affected). */
  def delete(userId: UUID, id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"delete from notification_subscriptions where id = $id and user_id = $userId and tenant_id = $tenantId".update.run
}
