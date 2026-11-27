package com.kanzen.notify

import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

final case class Device(id: UUID, platform: String, token: String, lastSeenAt: String, active: Boolean = true)

/** F34 / Issue #15 — Push device registry strictly scoped to `tenantId` + `userId`, enforcing:
  *   - Cross-user active token hijack prevention
  *   - Atomic token rotation (`previousToken` deactivated only for the same `(tenantId, userId)`)
  *   - Explicit revocation (`DELETE /api/notifications/devices/:token`)
  *   - Automatic provider unregistered-token deactivation (`410 Unregistered` / `UNREGISTERED`).
  */
object DeviceRepo {

  /** Check whether `token` is already actively bound to any user (prevents cross-user push hijack). */
  def activeOwnerOf(token: String): ConnectionIO[Option[(UUID, UUID)]] =
    sql"select tenant_id, user_id from device_tokens where token = $token and active = true limit 1"
      .query[(UUID, UUID)]
      .option

  def registerOrRotate(
      userId: UUID,
      platform: String,
      token: String,
      previousToken: Option[String] = None,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Either[String, UUID]] =
    activeOwnerOf(token).flatMap {
      case Some((ownerTenant, ownerUser)) if ownerTenant != tenantId || ownerUser != userId =>
        (Left("token_already_bound"): Either[String, UUID]).pure[ConnectionIO]
      case _ =>
        val rotatePrev: ConnectionIO[Unit] =
          previousToken.map(_.trim).filter(prev => prev.nonEmpty && prev != token) match {
            case None => ().pure[ConnectionIO]
            case Some(prev) =>
              sql"""update device_tokens
                  set active = false, revoked_at = now(), revoked_reason = 'rotated'
                  where user_id = $userId and tenant_id = $tenantId and token = $prev and active = true""".update.run.void
          }
        rotatePrev *>
          sql"""insert into device_tokens (tenant_id, user_id, platform, token, active, revoked_at, revoked_reason, last_seen_at)
                values ($tenantId, $userId, $platform, $token, true, null, null, now())
                on conflict (user_id, token) do update set
                  platform = excluded.platform,
                  active = true,
                  revoked_at = null,
                  revoked_reason = null,
                  last_seen_at = now(),
                  tenant_id = excluded.tenant_id
                returning id"""
            .query[UUID]
            .unique
            .map(Right(_): Either[String, UUID])
    }

  def register(
      userId: UUID,
      platform: String,
      token: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    registerOrRotate(userId, platform, token, None, tenantId).flatMap {
      case Right(id) => id.pure[ConnectionIO]
      case Left(err) => FC.raiseError(new IllegalStateException(err))
    }

  /** Active push devices for `(userId, tenantId)`. */
  def forUser(userId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[Device]] =
    sql"""select id, platform, token, last_seen_at::text, active
          from device_tokens
          where user_id = $userId and tenant_id = $tenantId and active = true
          order by last_seen_at desc""".query[Device].to[List]

  /** Explicit self-scoped revocation (`DELETE /api/notifications/devices/:token`). */
  def revoke(userId: UUID, token: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""update device_tokens
          set active = false, revoked_at = now(), revoked_reason = 'user_revoked'
          where user_id = $userId and tenant_id = $tenantId and token = $token and active = true""".update.run

  /** Automatic deactivation when APNs (`410 Unregistered`) or FCM (`UNREGISTERED`) reports a dead token. */
  def deactivateUnregistered(
      tenantId: UUID,
      token: String,
      reason: String = "provider_unregistered"
  ): ConnectionIO[Int] =
    sql"""update device_tokens
          set active = false, revoked_at = now(), revoked_reason = $reason
          where tenant_id = $tenantId and token = $token and active = true""".update.run
}
