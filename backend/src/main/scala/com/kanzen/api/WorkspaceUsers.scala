package com.kanzen.api

import cats.data.NonEmptyList
import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.{AuditRepo, MutationBoundary}
import com.kanzen.auth.{Auth, DevAuth, JwtVerifier, Principal}
import com.kanzen.authz.{Authz, Level, PermissionRepo}
import com.kanzen.identity.UserRepo
import com.kanzen.mail.Mailer
import com.kanzen.people.PeopleRepo
import com.kanzen.profile.ColourPalette
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.nio.charset.StandardCharsets
import java.security.{MessageDigest, SecureRandom}
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.{Base64, UUID}

/** F01 / F46 / #11 — Workspace user management & invitation lifecycle:
  *   - `GET /api/workspace/users`: list active/invited workspace accounts, property scopes, and linked login provider
  *     types
  *   - `POST /api/workspace/users/invite`: invite a new Kanzen user (optionally creating a linked HR roster record &
  *     property scope) and mint a 7-day SHA-256 capability invite link
  *   - `POST /api/workspace/users/{id}/resend-invite` & `DELETE /api/workspace/users/{id}/invite`
  *   - Public `GET /api/invites/{token}` & `POST /api/invites/accept`: preview & accept an invite, activating the user
  *     and linking Google / Apple / OIDC / SAML / workspace sign-in immediately.
  */
object WorkspaceUsers {
  private type Out[A] = Either[(StatusCode, ApiError), A]
  private val inviteTtlDays = 7L
  private val rng = new SecureRandom()

  final case class WorkspaceUserView(
      id: UUID,
      displayName: String,
      email: String,
      role: String,
      status: String,
      colour: String,
      propertyIds: List[UUID],
      providers: List[String],
      pendingInviteExpiresAt: Option[Instant],
      createdAt: Instant
  )

  final case class InviteUserReq(
      displayName: String,
      email: String,
      role: String,
      propertyIds: Option[List[UUID]] = None,
      createPersonRecord: Option[Boolean] = None,
      jobTitle: Option[String] = None
  )

  final case class InviteUserResp(
      user: WorkspaceUserView,
      invitePath: String,
      expiresAt: Instant
  )

  final case class InvitePreviewResp(
      tenantName: String,
      tenantSlug: String,
      displayName: String,
      email: String,
      role: String,
      status: String,
      expiresAt: Instant
  )

  final case class AcceptInviteReq(
      token: String,
      displayName: Option[String] = None,
      idToken: Option[String] = None
  )

  final case class AcceptInviteResp(
      accepted: Boolean,
      userId: UUID,
      email: String,
      role: String,
      tenantName: String,
      linkedProvider: String,
      sessionToken: Option[String] = None
  )

  final case class OkResult(ok: Boolean)

  private def bad(msg: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", msg))
  private def notFound(msg: String): (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", msg))
  private def conflict(msg: String): (StatusCode, ApiError) = (StatusCode.Conflict, ApiError(409, "conflict", msg))
  private val forbiddenRead: (StatusCode, ApiError) =
    (
      StatusCode.Forbidden,
      ApiError(403, "forbidden", "Only workspace principals or managers can view workspace users.")
    )
  private val forbiddenWrite: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "Only workspace principals or administrators can invite users."))

  private def generateRawToken(): String = {
    val bytes = new Array[Byte](32)
    rng.nextBytes(bytes)
    Base64.getUrlEncoder.withoutPadding().encodeToString(bytes)
  }

  def sha256Hex(raw: String): String = {
    val digest = MessageDigest.getInstance("SHA-256").digest(raw.trim.getBytes(StandardCharsets.UTF_8))
    digest.map("%02x".format(_)).mkString
  }

  private def canReadUsers(p: Principal): ConnectionIO[Boolean] =
    if (p.role == "principal" || p.role == "manager") true.pure[ConnectionIO]
    else Authz.forUser(p.userId, p.role, p.tenantId).map(_.can(Level.Admin, "*"))

  private def canManageUsers(p: Principal): ConnectionIO[Boolean] =
    if (p.role == "principal") true.pure[ConnectionIO]
    else Authz.forUser(p.userId, p.role, p.tenantId).map(_.can(Level.Admin, "*"))

  private def loadWorkspaceUsers(
      tenantId: UUID,
      filterUserId: Option[UUID] = None
  ): ConnectionIO[List[WorkspaceUserView]] = {
    val userPred = filterUserId.fold(Fragment.empty)(uid => fr"and u.id = $uid")
    for {
      baseRows <- (fr"""select u.id, u.display_name, u.email, u.role, u.status, u.colour, u.created_at
                        from users u
                        where u.tenant_id = $tenantId and u.deleted_at is null""" ++ userPred ++
        fr"order by (u.status = 'active') desc, u.created_at asc, u.display_name asc")
        .query[(UUID, String, String, String, String, String, Instant)]
        .to[List]
      scopes <- sql"select user_id, property_id from user_property_scopes where tenant_id = $tenantId"
        .query[(UUID, UUID)]
        .to[List]
      providers <-
        sql"select user_id, provider from login_identities where tenant_id = $tenantId order by created_at asc"
          .query[(UUID, String)]
          .to[List]
      invites <- sql"""select user_id, max(expires_at)
                       from workspace_invites
                       where tenant_id = $tenantId
                         and accepted_at is null and revoked_at is null and expires_at > now()
                       group by user_id"""
        .query[(UUID, Instant)]
        .to[List]
    } yield {
      val scopesByUser = scopes.groupMap(_._1)(_._2)
      val provByUser = providers.groupMap(_._1)(_._2).view.mapValues(_.distinct).toMap
      val expByUser = invites.toMap
      baseRows.map { case (uid, nm, em, rl, st, col, createdAt) =>
        WorkspaceUserView(
          id = uid,
          displayName = nm,
          email = em,
          role = rl,
          status = st,
          colour = if (col.isEmpty) ColourPalette.defaultFor(uid) else col,
          propertyIds = scopesByUser.getOrElse(uid, Nil),
          providers = provByUser.getOrElse(uid, Nil),
          pendingInviteExpiresAt = expByUser.get(uid),
          createdAt = createdAt
        )
      }
    }
  }

  def listUsers(xa: Transactor[IO], p: Principal): IO[Out[List[WorkspaceUserView]]] =
    canReadUsers(p)
      .flatMap {
        case false => (Left(forbiddenRead): Out[List[WorkspaceUserView]]).pure[ConnectionIO]
        case true => loadWorkspaceUsers(p.tenantId).map(Right(_): Out[List[WorkspaceUserView]])
      }
      .transact(xa)

  private def validatePropertiesInTenant(tenantId: UUID, propIds: List[UUID]): ConnectionIO[Boolean] =
    NonEmptyList.fromList(propIds.distinct) match {
      case None => true.pure[ConnectionIO]
      case Some(nel) =>
        (fr"select count(*) from properties where tenant_id = $tenantId and deleted_at is null and" ++
          Fragments.in(fr"id", nel)).query[Long].unique.map(_ == nel.size.toLong)
    }

  private def sendInviteEmail(
      mailer: Mailer,
      tenantId: UUID,
      tenantName: String,
      inviterName: String,
      toEmail: String,
      inviteeName: String,
      role: String,
      invitePath: String
  ): IO[Unit] = {
    val body =
      s"""Hi $inviteeName,
         |
         |$inviterName invited you to join "$tenantName" on Kanzen as $role.
         |
         |Accept your invitation and connect your preferred sign-in method (Google, Apple, SSO, or workspace email):
         |$invitePath
         |
         |This invitation expires in 7 days.""".stripMargin
    mailer.send(
      Some(tenantId),
      toEmail,
      s"Invitation to join $tenantName on Kanzen",
      body,
      "workspace_invite"
    )
  }

  def inviteUser(
      xa: Transactor[IO],
      mailer: Mailer,
      p: Principal,
      req: InviteUserReq
  ): IO[Out[InviteUserResp]] = {
    val cleanName = req.displayName.trim
    val cleanEmail = req.email.trim.toLowerCase
    val cleanRole = req.role.trim.toLowerCase
    val propIds = req.propertyIds.getOrElse(Nil).distinct
    val wantPerson = req.createPersonRecord.getOrElse(cleanRole != "principal")

    if (cleanName.isEmpty) IO.pure(Left(bad("Name is required.")))
    else if (!cleanEmail.contains("@") || cleanEmail.startsWith("@") || cleanEmail.endsWith("@"))
      IO.pure(Left(bad("A valid email address is required.")))
    else if (cleanRole.isEmpty) IO.pure(Left(bad("Role is required.")))
    else {
      IO.realTimeInstant.flatMap { now =>
        val rawToken = generateRawToken()
        val tokenHash = sha256Hex(rawToken)
        val expiresAt = now.plus(inviteTtlDays, ChronoUnit.DAYS)
        val invitePath = s"/accept-invite?token=$rawToken"

        val tx: ConnectionIO[Out[(InviteUserResp, String, String)]] = canManageUsers(p).flatMap {
          case false =>
            MutationBoundary.deny(
              p,
              "workspace.user.invite",
              "user",
              None,
              Json.obj("email" -> cleanEmail.asJson, "role" -> cleanRole.asJson),
              forbiddenWrite
            )
          case true =>
            for {
              roleOk <- PermissionRepo.roleExists(cleanRole, p.tenantId)
              propsOk <- validatePropertiesInTenant(p.tenantId, propIds)
              existingEmail <- UserRepo.findByEmailIncludingDeleted(cleanEmail)
              res <-
                if (!roleOk)
                  (Left(bad(s"Unknown role '$cleanRole'.")): Out[(InviteUserResp, String, String)]).pure[ConnectionIO]
                else if (!propsOk)
                  (Left(notFound("One or more selected properties were not found in this workspace.")): Out[
                    (InviteUserResp, String, String)
                  ]).pure[ConnectionIO]
                else
                  existingEmail match {
                    case Some((u, _)) if u.tenantId != p.tenantId =>
                      (Left(conflict("That email address is already registered to another Kanzen account.")): Out[
                        (InviteUserResp, String, String)
                      ]).pure[ConnectionIO]
                    case Some((u, isDeleted)) if !isDeleted =>
                      (Left(
                        conflict(
                          s"${u.displayName} (${u.email}) is already a member of this workspace (${u.status})."
                        )
                      ): Out[(InviteUserResp, String, String)]).pure[ConnectionIO]
                    case maybeRevokedSameTenant =>
                      MutationBoundary
                        .auditedResult(p, "workspace.user.invite", "user")(
                          for {
                            user <- maybeRevokedSameTenant match {
                              case Some((revokedUser, _)) =>
                                sql"""update users
                                      set display_name = $cleanName,
                                          role = $cleanRole,
                                          status = 'invited',
                                          deleted_at = null,
                                          updated_at = now()
                                      where id = ${revokedUser.id} and tenant_id = ${p.tenantId}
                                      returning id, display_name, email, role, status, tenant_id"""
                                  .query[com.kanzen.identity.User]
                                  .unique
                              case None =>
                                UserRepo.createInvitedInTenant(
                                  cleanName,
                                  cleanEmail,
                                  cleanRole,
                                  p.tenantId,
                                  Some(p.userId)
                                )
                            }
                            _ <-
                              sql"delete from user_property_scopes where user_id = ${user.id} and tenant_id = ${p.tenantId}".update.run
                            _ <- propIds.traverse_(pid =>
                              sql"""insert into user_property_scopes (tenant_id, user_id, property_id)
                                    values (${p.tenantId}, ${user.id}, $pid)
                                    on conflict do nothing""".update.run
                            )
                            _ <-
                              if (wantPerson)
                                PeopleRepo.listForUser(user.id, p.tenantId).flatMap {
                                  case Nil =>
                                    val title = req.jobTitle
                                      .map(_.trim)
                                      .filter(_.nonEmpty)
                                      .orElse(Some(cleanRole.capitalize))
                                    PeopleRepo
                                      .insert(
                                        ownerId = p.userId,
                                        tenantId = p.tenantId,
                                        userId = Some(user.id),
                                        name = cleanName,
                                        role = title,
                                        jurisdiction = None,
                                        propertyId = propIds.headOption,
                                        permitExpiry = None,
                                        reviewDue = None
                                      )
                                      .void
                                  case _ => ().pure[ConnectionIO]
                                }
                              else ().pure[ConnectionIO]
                            _ <- sql"""update workspace_invites
                                       set revoked_at = now()
                                       where tenant_id = ${p.tenantId} and user_id = ${user.id}
                                         and accepted_at is null and revoked_at is null""".update.run
                            _ <- sql"""insert into workspace_invites (
                                         tenant_id, user_id, email, role, property_ids, token_hash, invited_by, expires_at
                                       )
                                       values (
                                         ${p.tenantId}, ${user.id}, $cleanEmail, $cleanRole, $propIds, $tokenHash, ${p.userId}, $expiresAt
                                       )""".update.run
                            tenantName <- sql"select name from tenants where id = ${p.tenantId}".query[String].unique
                            inviterName <-
                              sql"select display_name from users where id = ${p.userId} and tenant_id = ${p.tenantId}"
                                .query[String]
                                .option
                                .map(_.getOrElse(p.email))
                            views <- loadWorkspaceUsers(p.tenantId, Some(user.id))
                          } yield (
                            InviteUserResp(views.head, invitePath, expiresAt),
                            tenantName,
                            inviterName
                          )
                        )(
                          targetIdOf = out => Some(out._1.user.id),
                          detailOf = out =>
                            Json.obj(
                              "email" -> out._1.user.email.asJson,
                              "role" -> out._1.user.role.asJson,
                              "propertyIds" -> out._1.user.propertyIds.asJson
                            )
                        )
                        .map(Right(_): Out[(InviteUserResp, String, String)])
                  }
            } yield res
        }

        tx.transact(xa).flatMap {
          case Right((resp, tenantName, inviterName)) =>
            sendInviteEmail(
              mailer,
              p.tenantId,
              tenantName,
              inviterName,
              cleanEmail,
              cleanName,
              cleanRole,
              invitePath
            ).as(Right(resp): Out[InviteUserResp])
          case Left(err) => IO.pure(Left(err))
        }
      }
    }
  }

  def resendInvite(
      xa: Transactor[IO],
      mailer: Mailer,
      p: Principal,
      userId: UUID
  ): IO[Out[InviteUserResp]] =
    IO.realTimeInstant.flatMap { now =>
      val rawToken = generateRawToken()
      val tokenHash = sha256Hex(rawToken)
      val expiresAt = now.plus(inviteTtlDays, ChronoUnit.DAYS)
      val invitePath = s"/accept-invite?token=$rawToken"

      val tx: ConnectionIO[Out[(InviteUserResp, String, String)]] = canManageUsers(p).flatMap {
        case false =>
          MutationBoundary.deny(p, "workspace.user.resend_invite", "user", Some(userId), Json.obj(), forbiddenWrite)
        case true =>
          UserRepo.findInTenant(userId, p.tenantId).flatMap {
            case None =>
              (Left(notFound("Workspace user not found.")): Out[(InviteUserResp, String, String)]).pure[ConnectionIO]
            case Some(u) if u.status != "invited" =>
              (Left(conflict("That user has already accepted their invitation.")): Out[
                (InviteUserResp, String, String)
              ]).pure[ConnectionIO]
            case Some(u) =>
              MutationBoundary
                .audited(
                  p,
                  "workspace.user.resend_invite",
                  "user",
                  Some(u.id),
                  Json.obj("email" -> u.email.asJson)
                )(
                  for {
                    propIds <-
                      sql"select property_id from user_property_scopes where user_id = ${u.id} and tenant_id = ${p.tenantId}"
                        .query[UUID]
                        .to[List]
                    _ <- sql"""update workspace_invites
                               set revoked_at = now()
                               where tenant_id = ${p.tenantId} and user_id = ${u.id}
                                 and accepted_at is null and revoked_at is null""".update.run
                    _ <- sql"""insert into workspace_invites (
                                 tenant_id, user_id, email, role, property_ids, token_hash, invited_by, expires_at
                               )
                               values (
                                 ${p.tenantId}, ${u.id}, ${u.email}, ${u.role}, $propIds, $tokenHash, ${p.userId}, $expiresAt
                               )""".update.run
                    tenantName <- sql"select name from tenants where id = ${p.tenantId}".query[String].unique
                    inviterName <-
                      sql"select display_name from users where id = ${p.userId} and tenant_id = ${p.tenantId}"
                        .query[String]
                        .option
                        .map(_.getOrElse(p.email))
                    views <- loadWorkspaceUsers(p.tenantId, Some(u.id))
                  } yield (InviteUserResp(views.head, invitePath, expiresAt), tenantName, inviterName)
                )
                .map(Right(_): Out[(InviteUserResp, String, String)])
          }
      }

      tx.transact(xa).flatMap {
        case Right((resp, tenantName, inviterName)) =>
          sendInviteEmail(
            mailer,
            p.tenantId,
            tenantName,
            inviterName,
            resp.user.email,
            resp.user.displayName,
            resp.user.role,
            invitePath
          ).as(Right(resp): Out[InviteUserResp])
        case Left(err) => IO.pure(Left(err))
      }
    }

  def revokeInvite(xa: Transactor[IO], p: Principal, userId: UUID): IO[Out[OkResult]] = {
    val tx: ConnectionIO[Out[OkResult]] = canManageUsers(p).flatMap {
      case false =>
        MutationBoundary.deny(p, "workspace.user.revoke_invite", "user", Some(userId), Json.obj(), forbiddenWrite)
      case true =>
        UserRepo.findInTenant(userId, p.tenantId).flatMap {
          case None => (Left(notFound("Workspace user not found.")): Out[OkResult]).pure[ConnectionIO]
          case Some(u) if u.status != "invited" =>
            (Left(conflict("Only pending invitations can be revoked.")): Out[OkResult]).pure[ConnectionIO]
          case Some(u) =>
            MutationBoundary
              .audited(
                p,
                "workspace.user.revoke_invite",
                "user",
                Some(u.id),
                Json.obj("email" -> u.email.asJson)
              )(
                for {
                  _ <- sql"""update workspace_invites
                             set revoked_at = now()
                             where tenant_id = ${p.tenantId} and user_id = ${u.id} and accepted_at is null""".update.run
                  _ <- sql"""update users
                             set status = 'suspended', deleted_at = now(), updated_at = now()
                             where id = ${u.id} and tenant_id = ${p.tenantId}""".update.run
                  _ <- sql"""update employment_records
                             set deleted_at = now()
                             where user_id = ${u.id} and tenant_id = ${p.tenantId} and deleted_at is null""".update.run
                } yield OkResult(true)
              )
              .map(Right(_): Out[OkResult])
        }
    }
    tx.transact(xa)
  }

  private final case class InviteLookupRow(
      inviteId: UUID,
      tenantId: UUID,
      tenantName: String,
      tenantSlug: String,
      userId: UUID,
      displayName: String,
      email: String,
      role: String,
      userStatus: String,
      expiresAt: Instant,
      acceptedAt: Option[Instant],
      revokedAt: Option[Instant]
  )

  private def findInviteByRawToken(rawToken: String): ConnectionIO[Option[InviteLookupRow]] = {
    val hash = sha256Hex(rawToken)
    sql"""select wi.id, wi.tenant_id, t.name, t.slug, wi.user_id, u.display_name, u.email, u.role, u.status,
                 wi.expires_at, wi.accepted_at, wi.revoked_at
          from workspace_invites wi
          join tenants t on t.id = wi.tenant_id
          join users u on u.id = wi.user_id and u.tenant_id = wi.tenant_id
          where wi.token_hash = $hash
          limit 1"""
      .query[InviteLookupRow]
      .option
  }

  def previewInvite(xa: Transactor[IO], rawToken: String): IO[Out[InvitePreviewResp]] =
    if (rawToken.trim.isEmpty) IO.pure(Left(bad("Invitation token is required.")))
    else
      IO.realTimeInstant.flatMap { now =>
        findInviteByRawToken(rawToken.trim).transact(xa).map {
          case None => Left(notFound("This invitation link is invalid."))
          case Some(row) =>
            val st =
              if (row.revokedAt.isDefined) "revoked"
              else if (row.acceptedAt.isDefined || row.userStatus == "active") "accepted"
              else if (row.expiresAt.isBefore(now)) "expired"
              else "pending"
            Right(
              InvitePreviewResp(
                tenantName = row.tenantName,
                tenantSlug = row.tenantSlug,
                displayName = row.displayName,
                email = row.email,
                role = row.role,
                status = st,
                expiresAt = row.expiresAt
              )
            ): Out[InvitePreviewResp]
        }
      }

  def acceptInvite(
      a: Auth,
      xa: Transactor[IO],
      dev: Option[DevAuth],
      req: AcceptInviteReq
  ): IO[Out[AcceptInviteResp]] = {
    val cleanToken = req.token.trim
    if (cleanToken.isEmpty) IO.pure(Left(bad("Invitation token is required.")))
    else
      IO.realTimeInstant.flatMap { now =>
        val verifyTokIO: IO[Either[(StatusCode, ApiError), Option[com.kanzen.auth.Claims]]] =
          req.idToken.map(_.trim).filter(_.nonEmpty) match {
            case None => IO.pure(Right(None))
            case Some(tok) =>
              JwtVerifier.verify(tok, a.jwks, a.issuer, a.audience).map {
                case Left(err) => Left(bad(s"Invalid sign-in token: $err"))
                case Right(c) if c.subject.trim.isEmpty => Left(bad("Sign-in token is missing subject."))
                case Right(c) => Right(Some(c))
              }
          }

        verifyTokIO.flatMap {
          case Left(err) => IO.pure(Left(err))
          case Right(None) if dev.isEmpty =>
            IO.pure(
              Left(
                bad(
                  "Sign in with Google, Apple, SSO, or your workspace password to accept this invitation."
                )
              )
            )
          case Right(claimsOpt) =>
            val tx: ConnectionIO[Out[AcceptInviteResp]] = findInviteByRawToken(cleanToken).flatMap {
              case None =>
                (Left(notFound("This invitation link is invalid.")): Out[AcceptInviteResp]).pure[ConnectionIO]
              case Some(inv) if inv.revokedAt.isDefined =>
                (Left(bad("This invitation has been revoked by a workspace administrator.")): Out[AcceptInviteResp])
                  .pure[ConnectionIO]
              case Some(inv) if inv.acceptedAt.isDefined =>
                (Left(conflict("This invitation has already been accepted — sign in directly.")): Out[AcceptInviteResp])
                  .pure[ConnectionIO]
              case Some(inv) if inv.expiresAt.isBefore(now) =>
                (Left(bad("This invitation link has expired. Ask your workspace admin to resend it.")): Out[
                  AcceptInviteResp
                ]).pure[ConnectionIO]
              case Some(inv) =>
                val ownerCheck: ConnectionIO[Option[UUID]] = claimsOpt match {
                  case Some(c) =>
                    UserRepo.findIdentityOwner(c.provider, c.subject, c.providerSubject).map(_.map(_._2.id))
                  case None =>
                    (None: Option[UUID]).pure[ConnectionIO]
                }
                ownerCheck.flatMap {
                  case Some(existingOwner) if existingOwner != inv.userId =>
                    (Left(
                      conflict("That sign-in account is already linked to a different Kanzen user.")
                    ): Out[AcceptInviteResp]).pure[ConnectionIO]
                  case _ =>
                    val finalName = req.displayName.map(_.trim).filter(_.nonEmpty).getOrElse(inv.displayName)
                    val (provider, sub, pSub, linkEmail, emailVer) = claimsOpt match {
                      case Some(c) => (c.provider, c.subject, c.providerSubject, c.email, c.emailVerified)
                      case None => ("cognito_native", inv.email, Some(inv.email), inv.email, true)
                    }
                    val outToken = req.idToken
                      .map(_.trim)
                      .filter(_.nonEmpty)
                      .orElse(dev.map(_.mint(inv.email, inv.role)))
                    for {
                      _ <- sql"""update users
                                 set status = 'active',
                                     display_name = $finalName,
                                     deleted_at = null,
                                     updated_at = now()
                                 where id = ${inv.userId} and tenant_id = ${inv.tenantId}""".update.run
                      _ <- sql"""update employment_records
                                 set name = $finalName
                                 where user_id = ${inv.userId} and tenant_id = ${inv.tenantId} and deleted_at is null""".update.run
                      _ <- sql"update workspace_invites set accepted_at = now() where id = ${inv.inviteId}".update.run
                      _ <- UserRepo.upsertIdentityForUser(
                        userId = inv.userId,
                        tenantId = inv.tenantId,
                        provider = provider,
                        cognitoSub = sub,
                        emailAtLink = linkEmail,
                        providerSubject = pSub,
                        displayLabel = None,
                        emailVerified = emailVer
                      )
                      _ <- AuditRepo.write(
                        actorType = "user",
                        actorId = Some(inv.userId),
                        action = "workspace.invite.accept",
                        targetType = Some("user"),
                        targetId = Some(inv.userId),
                        detail = Json.obj(
                          "email" -> inv.email.asJson,
                          "role" -> inv.role.asJson,
                          "linkedProvider" -> provider.asJson,
                          "linkedEmail" -> linkEmail.asJson
                        ),
                        ownerId = Some(inv.userId),
                        tenantId = inv.tenantId,
                        realActorId = Some(inv.userId)
                      )
                    } yield Right(
                      AcceptInviteResp(
                        accepted = true,
                        userId = inv.userId,
                        email = inv.email,
                        role = inv.role,
                        tenantName = inv.tenantName,
                        linkedProvider = provider,
                        sessionToken = outToken
                      )
                    ): Out[AcceptInviteResp]
                }
            }
            tx.transact(xa)
        }
      }
  }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val listUsersEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[WorkspaceUserView], Any] =
    endpoint.get
      .securityIn(bearer)
      .in("api" / "workspace" / "users")
      .errorOut(err)
      .out(jsonBody[List[WorkspaceUserView]])
      .summary("List workspace members, invitations, property scopes, and connected sign-in provider badges")

  val inviteUserEndpoint: Endpoint[String, InviteUserReq, (StatusCode, ApiError), InviteUserResp, Any] =
    endpoint.post
      .securityIn(bearer)
      .in("api" / "workspace" / "users" / "invite")
      .in(jsonBody[InviteUserReq])
      .errorOut(err)
      .out(jsonBody[InviteUserResp])
      .summary("Invite a person as a Kanzen user of this workspace (sends invite email + returns capability link)")

  val resendInviteEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), InviteUserResp, Any] =
    endpoint.post
      .securityIn(bearer)
      .in("api" / "workspace" / "users" / path[UUID]("id") / "resend-invite")
      .errorOut(err)
      .out(jsonBody[InviteUserResp])
      .summary("Rotate and resend a pending workspace invitation")

  val revokeInviteEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), OkResult, Any] =
    endpoint.delete
      .securityIn(bearer)
      .in("api" / "workspace" / "users" / path[UUID]("id") / "invite")
      .errorOut(err)
      .out(jsonBody[OkResult])
      .summary("Revoke a pending workspace invitation")

  val previewInviteEndpoint: PublicEndpoint[String, (StatusCode, ApiError), InvitePreviewResp, Any] =
    endpoint.get
      .in("api" / "invites" / path[String]("token"))
      .errorOut(err)
      .out(jsonBody[InvitePreviewResp])
      .summary("Public: preview a workspace invitation before accepting")

  val acceptInviteEndpoint: PublicEndpoint[AcceptInviteReq, (StatusCode, ApiError), AcceptInviteResp, Any] =
    endpoint.post
      .in("api" / "invites" / "accept")
      .in(jsonBody[AcceptInviteReq])
      .errorOut(err)
      .out(jsonBody[AcceptInviteResp])
      .summary("Public: accept a workspace invitation and bind initial sign-in identity")

  def publicServerEndpoints(
      a: Auth,
      xa: Transactor[IO],
      dev: Option[DevAuth]
  ): List[ServerEndpoint[Any, IO]] =
    List(
      previewInviteEndpoint.serverLogic(tok => previewInvite(xa, tok)),
      acceptInviteEndpoint.serverLogic(req => acceptInvite(a, xa, dev, req))
    )

  def securedServerEndpoints(
      a: Auth,
      xa: Transactor[IO],
      mailer: Mailer
  ): List[ServerEndpoint[Any, IO]] =
    List(
      listUsersEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => (_: Unit) => listUsers(xa, p)),
      inviteUserEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => (req: InviteUserReq) => inviteUser(xa, mailer, p, req)),
      resendInviteEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => (id: UUID) => resendInvite(xa, mailer, p, id)),
      revokeInviteEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => (id: UUID) => revokeInvite(xa, p, id))
    )

  val endpoints: List[AnyEndpoint] = List(
    listUsersEndpoint,
    inviteUserEndpoint,
    resendInviteEndpoint,
    revokeInviteEndpoint,
    previewInviteEndpoint,
    acceptInviteEndpoint
  )
}
