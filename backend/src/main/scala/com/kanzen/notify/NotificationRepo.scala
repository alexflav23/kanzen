package com.kanzen.notify

import cats.data.NonEmptyList
import cats.syntax.all._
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

  def computeBackoffSeconds(attemptAfterIncrement: Int): Long = {
    val exp = math.max(0, math.min(attemptAfterIncrement - 1, 8))
    math.min(300L, (1L << exp) * 2L)
  }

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
  ): ConnectionIO[Int] = {
    val hasPush = channels.asArray.exists(_.exists(_.asString.contains("push")))
    val initialPushStatus = if (hasPush) "pending" else "not_applicable"
    sql"""insert into notifications (tenant_id, user_id, owner_id, event_id, type, title, body, subject_type, subject_id, channels_sent, push_status)
          values ($tenantId, $userId, $ownerId, $eventId, $typ, $title, $body, $subjectType, $subjectId, $channels, $initialPushStatus)
          on conflict (event_id, user_id) do nothing""".update.run
  }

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

  // ── F34 / #15 APNs+FCM push delivery ─────────────────────────────────────────
  final case class PushPending(
      id: UUID,
      userId: UUID,
      title: String,
      body: Option[String],
      tenantId: UUID = Tenant.DefaultId,
      pushStatus: String = "pending",
      pushAttempts: Int = 0,
      pushMaxAttempts: Int = 5
  )

  final case class PushDlqRow(
      id: UUID,
      userId: UUID,
      userEmail: String,
      title: String,
      attempts: Int,
      lastError: Option[String],
      createdAt: String
  )

  def pendingPush(limit: Int): ConnectionIO[List[PushPending]] =
    sql"""select id, user_id, title, body, tenant_id, push_status, push_attempts, push_max_attempts
          from notifications
          where pushed_at is null
            and push_status in ('pending', 'retrying')
            and push_next_attempt_at <= now()
            and channels_sent @> '["push"]'::jsonb
          order by push_next_attempt_at, created_at
          limit $limit"""
      .query[PushPending]
      .to[List]

  def markPushed(id: UUID, providerId: Option[String] = None): ConnectionIO[Int] =
    sql"""update notifications
          set pushed_at = now(),
              push_status = 'sent',
              push_attempts = push_attempts + 1,
              push_provider_id = coalesce($providerId, push_provider_id),
              push_error = null
          where id = $id and push_status <> 'sent'""".update.run

  def markPushFailure(id: UUID, err: String, retryable: Boolean = true): ConnectionIO[String] =
    sql"select push_attempts, push_max_attempts from notifications where id = $id"
      .query[(Int, Int)]
      .option
      .flatMap {
        case None => "missing".pure[ConnectionIO]
        case Some((prevAttempts, maxAttempts)) =>
          val nextAttempts = prevAttempts + 1
          val isDead = !retryable || nextAttempts >= maxAttempts
          val nextStatus = if (isDead) "dead_letter" else "retrying"
          val backoffSec = if (isDead) 0L else computeBackoffSeconds(nextAttempts)
          sql"""update notifications
                set push_status = $nextStatus,
                    push_attempts = $nextAttempts,
                    push_next_attempt_at = now() + make_interval(secs => ${backoffSec.toDouble}),
                    push_error = $err
                where id = $id""".update.run.as(nextStatus)
      }

  def markPushError(id: UUID, err: String): ConnectionIO[Int] =
    markPushFailure(id, err, retryable = true).map(st => if (st == "missing") 0 else 1)

  def deadLetters(tenantId: UUID, limit: Int = 100): ConnectionIO[List[PushDlqRow]] =
    sql"""select n.id, n.user_id, coalesce(u.email, n.user_id::text), n.title, n.push_attempts, n.push_error, n.created_at::text
          from notifications n
          left join users u on u.id = n.user_id and u.tenant_id = n.tenant_id
          where n.tenant_id = $tenantId and n.push_status = 'dead_letter'
          order by n.created_at desc limit $limit"""
      .query[PushDlqRow]
      .to[List]

  def replayDeadLetters(tenantId: UUID, ids: Option[List[UUID]] = None): ConnectionIO[Int] = {
    val idPred = ids.flatMap(NonEmptyList.fromList) match {
      case None => Fragment.empty
      case Some(nel) => fr"and" ++ Fragments.in(fr"id", nel)
    }
    (fr"""update notifications
          set push_status = 'pending',
              push_attempts = 0,
              push_next_attempt_at = now(),
              pushed_at = null,
              push_error = null
          where tenant_id = $tenantId and push_status = 'dead_letter'""" ++ idPred).update.run
  }
}
