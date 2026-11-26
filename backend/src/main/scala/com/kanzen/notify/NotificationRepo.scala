package com.kanzen.notify

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.util.UUID

final case class Notification(
    id: UUID,
    `type`: String,
    title: String,
    body: Option[String],
    subjectType: Option[String],
    subjectId: Option[UUID],
    channelsSent: Json,
    readAt: Option[String],
    createdAt: String
)

object NotificationRepo {
  def insert(
      userId: UUID,
      ownerId: UUID,
      eventId: UUID,
      typ: String,
      title: String,
      body: Option[String],
      subjectType: Option[String],
      subjectId: Option[UUID],
      channels: Json,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""insert into notifications (tenant_id, user_id, owner_id, event_id, type, title, body, subject_type, subject_id, channels_sent)
          values ($tenantId, $userId, $ownerId, $eventId, $typ, $title, $body, $subjectType, $subjectId, $channels)
          on conflict (event_id, user_id) do nothing""".update.run

  def forUser(userId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[Notification]] =
    sql"""select id, type, title, body, subject_type, subject_id, channels_sent, read_at::text, created_at::text
          from notifications where user_id = $userId and tenant_id = $tenantId order by created_at desc limit 100"""
      .query[Notification]
      .to[List]

  def unreadCount(userId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Long] =
    sql"select count(*) from notifications where user_id = $userId and tenant_id = $tenantId and read_at is null"
      .query[Long]
      .unique

  /** Self + tenant-scoped: only marks a row the caller owns in their tenant. */
  def markRead(userId: UUID, id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""update notifications set read_at = now()
          where id = $id and user_id = $userId and tenant_id = $tenantId and read_at is null""".update.run

  // ── F34/APNs+FCM push delivery ───────────────────────────────────────────────
  final case class PushPending(
      id: UUID,
      userId: UUID,
      title: String,
      body: Option[String],
      tenantId: UUID = Tenant.DefaultId
  )

  def pendingPush(limit: Int): ConnectionIO[List[PushPending]] =
    sql"""select id, user_id, title, body, tenant_id from notifications
          where pushed_at is null and channels_sent @> '["push"]'::jsonb order by created_at limit $limit"""
      .query[PushPending]
      .to[List]

  def markPushed(id: UUID): ConnectionIO[Int] =
    sql"update notifications set pushed_at = now(), push_error = null where id = $id".update.run

  def markPushError(id: UUID, err: String): ConnectionIO[Int] =
    sql"update notifications set push_error = $err where id = $id".update.run
}
