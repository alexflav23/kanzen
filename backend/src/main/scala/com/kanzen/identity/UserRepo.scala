package com.kanzen.identity

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

final case class User(id: UUID, displayName: String, email: String, role: String, status: String, tenantId: UUID)

/** F01 — canonical user + login-identity persistence (Doobie). */
object UserRepo {
  def create(
      displayName: String,
      email: String,
      role: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[User] =
    sql"""insert into users (display_name, email, role, status, tenant_id)
          values ($displayName, $email, $role, 'active', $tenantId)
          returning id, display_name, email, role, status, tenant_id""".query[User].unique

  def createInTenant(displayName: String, email: String, role: String, tenantId: UUID): ConnectionIO[User] =
    sql"""insert into users (display_name, email, role, status, tenant_id)
          values ($displayName, $email, $role, 'active', $tenantId)
          returning id, display_name, email, role, status, tenant_id""".query[User].unique

  def linkIdentity(
      userId: UUID,
      provider: String,
      cognitoSub: String,
      emailAtLink: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""insert into login_identities (tenant_id, user_id, provider, cognito_sub, email_at_link, last_used_at)
          values (coalesce((select tenant_id from users where id = $userId), $tenantId),
                  $userId, $provider, $cognitoSub, $emailAtLink, now())
          on conflict (provider, cognito_sub) do update set last_used_at = now()""".update.run

  def touchIdentity(cognitoSub: String): ConnectionIO[Int] =
    sql"update login_identities set last_used_at = now() where cognito_sub = $cognitoSub".update.run

  def activateInvited(userId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update users set status = 'active', updated_at = now() where id = $userId and tenant_id = $tenantId and status = 'invited'".update.run

  def findByCognitoSub(sub: String): ConnectionIO[Option[User]] =
    sql"""select u.id, u.display_name, u.email, u.role, u.status, u.tenant_id
          from users u join login_identities li on li.user_id = u.id and li.tenant_id = u.tenant_id
          where li.cognito_sub = $sub""".query[User].option

  def findByEmail(email: String): ConnectionIO[Option[User]] =
    sql"select id, display_name, email, role, status, tenant_id from users where email = $email".query[User].option

  def findById(id: UUID): ConnectionIO[Option[User]] =
    sql"select id, display_name, email, role, status, tenant_id from users where id = $id".query[User].option

  def findInTenant(id: UUID, tenantId: UUID): ConnectionIO[Option[User]] =
    sql"select id, display_name, email, role, status, tenant_id from users where id = $id and tenant_id = $tenantId"
      .query[User]
      .option
}
