package com.kanzen.identity

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.Instant
import java.util.UUID

final case class User(id: UUID, displayName: String, email: String, role: String, status: String, tenantId: UUID)

final case class LoginIdentityRow(
    id: UUID,
    tenantId: UUID,
    userId: UUID,
    provider: String,
    cognitoSub: String,
    providerSubject: Option[String],
    displayLabel: Option[String],
    emailAtLink: Option[String],
    emailVerified: Boolean,
    createdAt: Instant,
    lastUsedAt: Option[Instant]
)

/** F01 / #11 — canonical user + multi-login Cognito/federated identity persistence (Doobie). */
object UserRepo {
  private val identityCols =
    fr"""id, tenant_id, user_id, provider, cognito_sub, provider_subject, display_label,
         email_at_link, email_verified, created_at, last_used_at"""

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

  def createInvitedInTenant(
      displayName: String,
      email: String,
      role: String,
      tenantId: UUID,
      ownerId: Option[UUID]
  ): ConnectionIO[User] =
    sql"""insert into users (owner_id, display_name, email, role, status, tenant_id)
          values ($ownerId, $displayName, $email, $role, 'invited', $tenantId)
          returning id, display_name, email, role, status, tenant_id""".query[User].unique

  def linkIdentity(
      userId: UUID,
      provider: String,
      cognitoSub: String,
      emailAtLink: String,
      tenantId: UUID = Tenant.DefaultId,
      providerSubject: Option[String] = None,
      displayLabel: Option[String] = None,
      emailVerified: Boolean = true
  ): ConnectionIO[Int] = {
    val effProviderSub = providerSubject.filter(_.nonEmpty).orElse(Some(cognitoSub))
    sql"""insert into login_identities (
            tenant_id, user_id, provider, cognito_sub, provider_subject, display_label,
            email_at_link, email_verified, last_used_at
          )
          values (
            coalesce((select tenant_id from users where id = $userId), $tenantId),
            $userId, $provider, $cognitoSub, $effProviderSub, $displayLabel,
            $emailAtLink, $emailVerified, now()
          )
          on conflict (provider, cognito_sub) do update
             set last_used_at = now(),
                 provider_subject = coalesce(excluded.provider_subject, login_identities.provider_subject),
                 display_label = coalesce(excluded.display_label, login_identities.display_label)""".update.run
  }

  def upsertIdentityForUser(
      userId: UUID,
      tenantId: UUID,
      provider: String,
      cognitoSub: String,
      emailAtLink: String,
      providerSubject: Option[String],
      displayLabel: Option[String],
      emailVerified: Boolean
  ): ConnectionIO[LoginIdentityRow] = {
    val effProviderSub = providerSubject.filter(_.nonEmpty).orElse(Some(cognitoSub))
    (fr"""insert into login_identities (
            tenant_id, user_id, provider, cognito_sub, provider_subject, display_label,
            email_at_link, email_verified, last_used_at
          )
          values (
            $tenantId, $userId, $provider, $cognitoSub, $effProviderSub, $displayLabel,
            $emailAtLink, $emailVerified, now()
          )
          on conflict (provider, cognito_sub) do update
             set last_used_at = now(),
                 email_at_link = excluded.email_at_link,
                 provider_subject = coalesce(excluded.provider_subject, login_identities.provider_subject),
                 display_label = coalesce(excluded.display_label, login_identities.display_label)
          returning""" ++ identityCols).query[LoginIdentityRow].unique
  }

  def findIdentityOwner(
      provider: String,
      cognitoSub: String,
      providerSubject: Option[String]
  ): ConnectionIO[Option[(LoginIdentityRow, User)]] = {
    val pSub = providerSubject.map(_.trim).filter(_.nonEmpty)
    val pred = pSub match {
      case Some(ps) =>
        fr"((li.provider = $provider and (li.cognito_sub = $cognitoSub or li.provider_subject = $ps)) or li.cognito_sub = $cognitoSub)"
      case None =>
        fr"((li.provider = $provider and li.cognito_sub = $cognitoSub) or li.cognito_sub = $cognitoSub)"
    }
    (fr"""select li.id, li.tenant_id, li.user_id, li.provider, li.cognito_sub, li.provider_subject,
                 li.display_label, li.email_at_link, li.email_verified, li.created_at, li.last_used_at,
                 u.id, u.display_name, u.email, u.role, u.status, u.tenant_id
          from login_identities li
          join users u on u.id = li.user_id and u.tenant_id = li.tenant_id
          where u.deleted_at is null and""" ++ pred ++ fr"order by (li.provider = $provider) desc limit 1")
      .query[(LoginIdentityRow, User)]
      .option
  }

  def listIdentitiesForUser(userId: UUID, tenantId: UUID): ConnectionIO[List[LoginIdentityRow]] =
    (fr"select" ++ identityCols ++ fr"""from login_identities
        where user_id = $userId and tenant_id = $tenantId
        order by created_at asc, id asc""").query[LoginIdentityRow].to[List]

  def findIdentityForUser(id: UUID, userId: UUID, tenantId: UUID): ConnectionIO[Option[LoginIdentityRow]] =
    (fr"select" ++ identityCols ++ fr"""from login_identities
        where id = $id and user_id = $userId and tenant_id = $tenantId""").query[LoginIdentityRow].option

  def countIdentitiesForUser(userId: UUID, tenantId: UUID): ConnectionIO[Long] =
    sql"select count(*) from login_identities where user_id = $userId and tenant_id = $tenantId".query[Long].unique

  def deleteIdentityForUser(id: UUID, userId: UUID, tenantId: UUID): ConnectionIO[Int] =
    sql"delete from login_identities where id = $id and user_id = $userId and tenant_id = $tenantId".update.run

  def touchIdentity(cognitoSub: String): ConnectionIO[Int] =
    sql"update login_identities set last_used_at = now() where cognito_sub = $cognitoSub".update.run

  def touchIdentityById(id: UUID): ConnectionIO[Int] =
    sql"update login_identities set last_used_at = now() where id = $id".update.run

  def activateInvited(userId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update users set status = 'active', updated_at = now() where id = $userId and tenant_id = $tenantId and status = 'invited'".update.run

  def findByCognitoSub(sub: String): ConnectionIO[Option[User]] =
    sql"""select u.id, u.display_name, u.email, u.role, u.status, u.tenant_id
          from users u join login_identities li on li.user_id = u.id and li.tenant_id = u.tenant_id
          where li.cognito_sub = $sub and u.deleted_at is null limit 1""".query[User].option

  def findByEmail(email: String): ConnectionIO[Option[User]] =
    sql"select id, display_name, email, role, status, tenant_id from users where email = $email and deleted_at is null"
      .query[User]
      .option

  def findByEmailIncludingDeleted(email: String): ConnectionIO[Option[(User, Boolean)]] =
    sql"select id, display_name, email, role, status, tenant_id, (deleted_at is not null) from users where email = $email"
      .query[(User, Boolean)]
      .option

  def findById(id: UUID): ConnectionIO[Option[User]] =
    sql"select id, display_name, email, role, status, tenant_id from users where id = $id and deleted_at is null"
      .query[User]
      .option

  def findInTenant(id: UUID, tenantId: UUID): ConnectionIO[Option[User]] =
    sql"select id, display_name, email, role, status, tenant_id from users where id = $id and tenant_id = $tenantId and deleted_at is null"
      .query[User]
      .option
}
