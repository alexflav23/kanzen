package com.kanzen.identity

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.AuditRepo
import com.kanzen.auth.{Claims, Principal}
import doobie._
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json

/** F01 / #11 — resolve validated JWT claims to the canonical Kanzen principal:
  *   1. Match Cognito `sub` in `login_identities` (touching `last_used_at`). 2. Otherwise match by `email` in `users`:
  *      if `status == 'invited'`, automatically promote to `'active'` + audit `user.invite_accepted`; if the JWT
  *      carries a real Cognito `sub` (distinct from email), link `login_identities` automatically without manual SQL.
  *      3. Suspended or unknown accounts return `None` (403 `no_account`).
  */
object Principals {
  def resolve(claims: Claims): ConnectionIO[Option[Principal]] =
    for {
      bySub <- UserRepo.findByCognitoSub(claims.subject)
      resolved <- bySub match {
        case Some(u) if u.status == "active" =>
          UserRepo.touchIdentity(claims.subject).as(Some(u))
        case Some(_) =>
          (None: Option[User]).pure[ConnectionIO]
        case None =>
          UserRepo.findByEmail(claims.email).flatMap {
            case None => (None: Option[User]).pure[ConnectionIO]
            case Some(u) if u.status == "active" || u.status == "invited" =>
              val activate =
                if (u.status == "invited")
                  UserRepo.activateInvited(u.id) *>
                    AuditRepo.write(
                      "user",
                      Some(u.id),
                      "user.invite_accepted",
                      Some("user"),
                      Some(u.id),
                      Json.obj("email" -> Json.fromString(u.email)),
                      Some(u.id)
                    )
                else 0.pure[ConnectionIO]
              val autoLink =
                if (claims.subject.nonEmpty && !claims.subject.equalsIgnoreCase(u.email))
                  UserRepo.linkIdentity(u.id, "cognito_native", claims.subject, u.email)
                else 0.pure[ConnectionIO]
              (activate *> autoLink).as(Some(u.copy(status = "active")): Option[User])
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
