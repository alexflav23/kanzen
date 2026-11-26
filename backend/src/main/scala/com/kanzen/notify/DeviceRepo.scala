package com.kanzen.notify

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

final case class Device(id: UUID, platform: String, token: String, lastSeenAt: String)

/** F34 — push device registry, strictly scoped to `tenantId` + `userId`. Re-registering the same token refreshes
  * `last_seen_at`.
  */
object DeviceRepo {
  def register(
      userId: UUID,
      platform: String,
      token: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into device_tokens (tenant_id, user_id, platform, token) values ($tenantId, $userId, $platform, $token)
          on conflict (user_id, token) do update set last_seen_at = now(), tenant_id = excluded.tenant_id
          returning id""".query[UUID].unique

  def forUser(userId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[Device]] =
    sql"""select id, platform, token, last_seen_at::text from device_tokens
          where user_id = $userId and tenant_id = $tenantId order by last_seen_at desc""".query[Device].to[List]
}
