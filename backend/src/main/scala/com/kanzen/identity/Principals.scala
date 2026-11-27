package com.kanzen.identity

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.AuditRepo
import com.kanzen.auth.{Claims, Principal}
import doobie._
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json

/** F01 / #11 — resolve validated JWT claims (Cognito native or federated Google / Apple / OIDC / SAML) to the canonical
  * Kanzen principal across one or more linked `login_identities`.
  */
object Principals {
  private def activateIfInvited(u: User, provider: String): ConnectionIO[Unit] =
    if (u.status == "invited")
      UserRepo.activateInvited(u.id, u.tenantId) *>
        AuditRepo
          .write(
            "user",
            Some(u.id),
            "user.invite_accepted",
            Some("user"),
            Some(u.id),
            Json.obj(
              "email" -> Json.fromString(u.email),
              "provider" -> Json.fromString(provider)
            ),
            Some(u.id),
            tenantId = u.tenantId,
            realActorId = Some(u.id)
          )
          .void
    else ().pure[ConnectionIO]

  def resolve(claims: Claims): ConnectionIO[Option[Principal]] =
    for {
      byIdentity <-
        if (claims.subject.nonEmpty)
          UserRepo.findIdentityOwner(claims.provider, claims.subject, claims.providerSubject)
        else (None: Option[(LoginIdentityRow, User)]).pure[ConnectionIO]
      resolved <- byIdentity match {
        case Some((li, u)) if u.status == "active" || u.status == "invited" =>
          (activateIfInvited(u, claims.provider) *> UserRepo.touchIdentityById(li.id))
            .as(Some(u.copy(status = "active")): Option[User])
        case Some(_) =>
          (None: Option[User]).pure[ConnectionIO]
        case None if !claims.emailVerified =>
          (None: Option[User]).pure[ConnectionIO]
        case None =>
          UserRepo.findByEmail(claims.email).flatMap {
            case None => (None: Option[User]).pure[ConnectionIO]
            case Some(u) if u.status == "active" || u.status == "invited" =>
              val autoLink =
                if (claims.subject.nonEmpty)
                  UserRepo.linkIdentity(
                    userId = u.id,
                    provider = claims.provider,
                    cognitoSub = claims.subject,
                    emailAtLink = claims.email,
                    tenantId = u.tenantId,
                    providerSubject = claims.providerSubject,
                    displayLabel = None,
                    emailVerified = claims.emailVerified
                  )
                else 0.pure[ConnectionIO]
              (activateIfInvited(u, claims.provider) *> autoLink).as(Some(u.copy(status = "active")): Option[User])
            case Some(_) =>
              (None: Option[User]).pure[ConnectionIO]
          }
      }
    } yield resolved.map(u =>
      Principal(
        u.id,
        claims.subject,
        u.email,
        u.role,
        claims.impersonatedBy.flatMap(s => scala.util.Try(java.util.UUID.fromString(s)).toOption),
        u.tenantId
      )
    )

  def resolver(xa: Transactor[IO]): Claims => IO[Option[Principal]] =
    claims => resolve(claims).transact(xa)
}
