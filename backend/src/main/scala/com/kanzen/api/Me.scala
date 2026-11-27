package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, JwtVerifier, Principal}
import com.kanzen.authz.{Authz, Level, PermissionRepo}
import com.kanzen.docs.DocumentRepo
import com.kanzen.identity.{LoginIdentityRow, UserRepo}
import com.kanzen.profile.ColourPalette
import com.kanzen.property.PropertyRepo
import com.kanzen.s3.ObjectStore
import doobie.ConnectionIO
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

import java.time.Instant
import java.util.UUID

/** Phase 0 / F01-F02 / Issues #11 & #35 — `GET /api/me`, profile colour & photo lifecycle, and self-service multi-login
  * identity management (`GET /api/me/identities`, `POST /api/me/identities/link`, `DELETE /api/me/identities/{id}`)
  * accessible to every authenticated workspace user (Principal, Manager, Staff).
  */
object Me {
  private val PHOTO_TTL = 3600
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class Perm(
      resource: String,
      field: Option[String],
      level: String,
      propertyIds: Option[List[String]] = None
  )
  final case class MeResponse(
      userId: String,
      name: String,
      email: String,
      role: String,
      colour: String, // F47 — palette key or hex; drives the avatar glow ring everywhere
      permissions: List[Perm],
      impersonatedBy: Option[String],
      photoUrl: Option[String] = None
  )
  final case class ColourReq(colour: String)
  final case class PhotoReq(documentId: Option[UUID])
  final case class OkResult(ok: Boolean)

  // ── Multi-login self-service DTOs ─────────────────────────────────────────────────────────────
  final case class IdentityView(
      id: UUID,
      provider: String,
      providerLabel: String,
      emailAtLink: Option[String],
      displayLabel: Option[String],
      emailVerified: Boolean,
      createdAt: Instant,
      lastUsedAt: Option[Instant],
      isCurrent: Boolean
  )
  final case class AvailableProviderDto(
      id: String,
      cognitoName: String,
      label: String,
      kind: String
  )
  final case class IdentitiesResp(
      identities: List[IdentityView],
      availableProviders: List[AvailableProviderDto],
      canUnlink: Boolean
  )
  final case class LinkIdentityReq(idToken: String, displayLabel: Option[String] = None)

  private val builtInProviders: List[AvailableProviderDto] = List(
    AvailableProviderDto("google", "Google", "Google", "oauth"),
    AvailableProviderDto("apple", "SignInWithApple", "Apple", "oauth"),
    AvailableProviderDto("oidc:microsoft", "Microsoft", "Microsoft Entra ID", "oidc"),
    AvailableProviderDto("oidc:okta", "Okta", "Okta SSO", "oidc")
  )

  /** Combines built-in Cognito providers with any custom OIDC/SAML IdPs configured in `KANZEN_COGNITO_IDPS` (format:
    * `ProviderName:oidc:Display Label,OtherIdP:saml:Enterprise SAML`).
    */
  def configuredProviders(rawEnv: Option[String] = sys.env.get("KANZEN_COGNITO_IDPS")): List[AvailableProviderDto] = {
    val extra = rawEnv
      .getOrElse("")
      .split(',')
      .map(_.trim)
      .filter(_.nonEmpty)
      .flatMap { entry =>
        entry.split(":", 3) match {
          case Array(cogName, kind, label) if cogName.trim.nonEmpty =>
            val k = kind.trim.toLowerCase
            val norm = JwtVerifier.normalizeProvider(cogName.trim, Some(k))
            Some(AvailableProviderDto(norm, cogName.trim, label.trim, k))
          case Array(cogName) if cogName.trim.nonEmpty =>
            val norm = JwtVerifier.normalizeProvider(cogName.trim, Some("oidc"))
            Some(AvailableProviderDto(norm, cogName.trim, cogName.trim, "oidc"))
          case _ => None
        }
      }
      .toList
    (builtInProviders ++ extra).foldLeft(List.empty[AvailableProviderDto]) { (acc, item) =>
      if (acc.exists(_.id == item.id)) acc else acc :+ item
    }
  }

  private def toIdentityView(row: LoginIdentityRow, currentSub: String): IdentityView =
    IdentityView(
      id = row.id,
      provider = row.provider,
      providerLabel = JwtVerifier.providerLabel(row.provider),
      emailAtLink = row.emailAtLink,
      displayLabel = row.displayLabel,
      emailVerified = row.emailVerified,
      createdAt = row.createdAt,
      lastUsedAt = row.lastUsedAt,
      isCurrent = row.cognitoSub == currentSub || row.providerSubject.contains(currentSub)
    )

  val endpoint: Endpoint[String, Unit, (StatusCode, ApiError), MeResponse, Any] =
    sttp.tapir.endpoint.get
      .in("api" / "me")
      .securityIn(auth.bearer[String]())
      .errorOut(statusCode.and(jsonBody[ApiError]))
      .out(jsonBody[MeResponse])
      .summary("The authenticated principal + its effective permission set (drives UI recalibration)")

  val colourEndpoint: Endpoint[String, ColourReq, (StatusCode, ApiError), Unit, Any] =
    sttp.tapir.endpoint.patch
      .in("api" / "me" / "colour")
      .securityIn(auth.bearer[String]())
      .in(jsonBody[ColourReq])
      .errorOut(statusCode.and(jsonBody[ApiError]))
      .out(jsonBody[Unit])
      .summary("Update your identity colour (palette key or hex)")

  val photoEndpoint: Endpoint[String, PhotoReq, (StatusCode, ApiError), Unit, Any] =
    sttp.tapir.endpoint.patch
      .in("api" / "me" / "photo")
      .securityIn(auth.bearer[String]())
      .in(jsonBody[PhotoReq])
      .errorOut(statusCode.and(jsonBody[ApiError]))
      .out(jsonBody[Unit])
      .summary("Update your profile avatar photo from an uploaded document")

  val deletePhotoEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), OkResult, Any] =
    sttp.tapir.endpoint.delete
      .in("api" / "me" / "photo")
      .securityIn(auth.bearer[String]())
      .errorOut(statusCode.and(jsonBody[ApiError]))
      .out(jsonBody[OkResult])
      .summary("Remove your profile avatar photo (retains immutable document original)")

  val identitiesEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), IdentitiesResp, Any] =
    sttp.tapir.endpoint.get
      .in("api" / "me" / "identities")
      .securityIn(auth.bearer[String]())
      .errorOut(statusCode.and(jsonBody[ApiError]))
      .out(jsonBody[IdentitiesResp])
      .summary("List sign-in identities linked to your account and available Cognito providers")

  val linkIdentityEndpoint: Endpoint[String, LinkIdentityReq, (StatusCode, ApiError), IdentityView, Any] =
    sttp.tapir.endpoint.post
      .in("api" / "me" / "identities" / "link")
      .securityIn(auth.bearer[String]())
      .in(jsonBody[LinkIdentityReq])
      .errorOut(statusCode.and(jsonBody[ApiError]))
      .out(jsonBody[IdentityView])
      .summary("Link an additional Cognito / Google / Apple / OIDC / SAML identity token to your account")

  val unlinkIdentityEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), OkResult, Any] =
    sttp.tapir.endpoint.delete
      .in("api" / "me" / "identities" / path[UUID]("id"))
      .securityIn(auth.bearer[String]())
      .errorOut(statusCode.and(jsonBody[ApiError]))
      .out(jsonBody[OkResult])
      .summary("Remove a linked sign-in identity (prevents removing your last remaining sign-in method)")

  def getMe(xa: Transactor[IO], p: Principal, store: Option[ObjectStore] = None): IO[Out[MeResponse]] = {
    val tx = for {
      rules <- PermissionRepo.rulesFor(p.role, p.tenantId)
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
      row <- sql"""select u.display_name, u.colour,
                          coalesce(
                            u.photo_document_id,
                            (select er.photo_document_id from employment_records er
                             where er.user_id = u.id and er.tenant_id = ${p.tenantId}
                               and er.deleted_at is null order by er.created_at limit 1)
                          )
                   from users u
                   where u.id = ${p.userId} and u.tenant_id = ${p.tenantId}"""
        .query[(String, String, Option[UUID])]
        .option
    } yield (rules, authz, scoped, row)

    tx.transact(xa).flatMap { case (rules, authz, scoped, row) =>
      val (nm, col, photoDocId) = row.getOrElse((p.email, ColourPalette.defaultFor(p.userId), None))
      DocumentRepo
        .resolvePhotoUrls(store, xa, p, authz, scoped, photoDocId.toSet, PHOTO_TTL)
        .map { urlMap =>
          Right(
            MeResponse(
              p.userId.toString,
              nm,
              p.email,
              p.role,
              if (col.isEmpty) ColourPalette.defaultFor(p.userId) else col,
              rules.map(r =>
                Perm(
                  r.resource,
                  r.field,
                  Level.label(r.level),
                  r.propertyIds.filter(_.nonEmpty).map(_.toList.map(_.toString).sorted)
                )
              ),
              p.impersonatedBy.map(_.toString),
              photoDocId.flatMap(urlMap.get)
            )
          ): Out[MeResponse]
        }
    }
  }

  def getIdentities(xa: Transactor[IO], p: Principal): IO[Out[IdentitiesResp]] =
    UserRepo
      .listIdentitiesForUser(p.userId, p.tenantId)
      .transact(xa)
      .map { rows =>
        val views = rows.map(r => toIdentityView(r, p.subject))
        Right(
          IdentitiesResp(
            identities = views,
            availableProviders = configuredProviders(),
            canUnlink = views.size > 1
          )
        ): Out[IdentitiesResp]
      }

  def linkIdentity(a: Auth, xa: Transactor[IO], p: Principal, req: LinkIdentityReq): IO[Out[IdentityView]] =
    if (p.impersonatedBy.isDefined)
      IO.pure(
        Left(
          (
            StatusCode.Forbidden,
            ApiError(403, "impersonation_forbidden", "Cannot modify sign-in identities while impersonating a user.")
          )
        )
      )
    else
      JwtVerifier.verify(req.idToken.trim, a.jwks, a.issuer, a.audience).flatMap {
        case Left(err) =>
          IO.pure(
            Left((StatusCode.BadRequest, ApiError(400, "invalid_identity_token", s"Invalid identity token: $err")))
          )
        case Right(claims) if claims.subject.trim.isEmpty =>
          IO.pure(
            Left((StatusCode.BadRequest, ApiError(400, "invalid_identity_token", "Identity token has no subject.")))
          )
        case Right(claims) =>
          val cleanLabel = req.displayLabel.map(_.trim).filter(_.nonEmpty)
          val tx: ConnectionIO[Out[IdentityView]] =
            UserRepo.findIdentityOwner(claims.provider, claims.subject, claims.providerSubject).flatMap {
              case Some((_, otherUser)) if otherUser.id != p.userId =>
                MutationBoundary.deny[ApiError, IdentityView](
                  p,
                  "me.identity.link",
                  "login_identity",
                  None,
                  Json.obj(
                    "provider" -> claims.provider.asJson,
                    "emailAtLink" -> claims.email.asJson,
                    "reason" -> "already_linked_to_other_user".asJson
                  ),
                  (
                    StatusCode.Conflict,
                    ApiError(
                      409,
                      "identity_already_linked",
                      "That sign-in account is already linked to another Kanzen user."
                    )
                  )
                )
              case _ =>
                MutationBoundary
                  .auditedResult(p, "me.identity.link", "login_identity")(
                    UserRepo.upsertIdentityForUser(
                      userId = p.userId,
                      tenantId = p.tenantId,
                      provider = claims.provider,
                      cognitoSub = claims.subject,
                      emailAtLink = claims.email,
                      providerSubject = claims.providerSubject,
                      displayLabel = cleanLabel,
                      emailVerified = claims.emailVerified
                    )
                  )(
                    targetIdOf = r => Some(r.id),
                    detailOf = r =>
                      Json.obj(
                        "provider" -> r.provider.asJson,
                        "emailAtLink" -> r.emailAtLink.asJson,
                        "displayLabel" -> r.displayLabel.asJson
                      )
                  )
                  .map(r => Right(toIdentityView(r, p.subject)): Out[IdentityView])
            }
          tx.transact(xa)
      }

  def unlinkIdentity(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[OkResult]] =
    if (p.impersonatedBy.isDefined)
      IO.pure(
        Left(
          (
            StatusCode.Forbidden,
            ApiError(403, "impersonation_forbidden", "Cannot modify sign-in identities while impersonating a user.")
          )
        )
      )
    else {
      val tx: ConnectionIO[Out[OkResult]] = for {
        targetOpt <- UserRepo.findIdentityForUser(id, p.userId, p.tenantId)
        total <- UserRepo.countIdentitiesForUser(p.userId, p.tenantId)
        res <- targetOpt match {
          case None =>
            (Left((StatusCode.NotFound, ApiError(404, "not_found", "Sign-in identity not found."))): Out[OkResult])
              .pure[ConnectionIO]
          case Some(_) if total <= 1L =>
            (Left(
              (
                StatusCode.Conflict,
                ApiError(
                  409,
                  "last_identity",
                  "You cannot remove your last remaining sign-in method. Link another login first."
                )
              )
            ): Out[OkResult]).pure[ConnectionIO]
          case Some(target) =>
            MutationBoundary
              .audited(
                p,
                "me.identity.unlink",
                "login_identity",
                Some(target.id),
                Json.obj(
                  "provider" -> target.provider.asJson,
                  "emailAtLink" -> target.emailAtLink.asJson
                )
              )(UserRepo.deleteIdentityForUser(target.id, p.userId, p.tenantId).as(OkResult(true)))
              .map(Right(_): Out[OkResult])
        }
      } yield res
      tx.transact(xa)
    }

  def setPhoto(xa: Transactor[IO], p: Principal, r: PhotoReq): IO[Out[Unit]] = {
    val tx: ConnectionIO[Out[Unit]] = r.documentId match {
      case Some(did) =>
        for {
          authz <- Authz.forUser(p.userId, p.role, p.tenantId)
          scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
          docOpt <- DocumentRepo.find(did, p.tenantId)
          accessible = docOpt.filter(d => DocumentRepo.canAccessDocument(p, authz, scoped, d))
          res <- accessible match {
            case None =>
              (Left((StatusCode.BadRequest, ApiError(400, "bad_request", "Document not found."))): Out[Unit])
                .pure[ConnectionIO]
            case Some(_) =>
              MutationBoundary
                .audited(p, "me.photo", "user", Some(p.userId), Json.obj("documentId" -> did.asJson))(
                  (sql"update users set photo_document_id = $did where id = ${p.userId} and tenant_id = ${p.tenantId}".update.run *>
                    sql"update employment_records set photo_document_id = $did where user_id = ${p.userId} and tenant_id = ${p.tenantId} and deleted_at is null".update.run).void
                )
                .as(Right(()): Out[Unit])
          }
        } yield res
      case None =>
        MutationBoundary
          .audited(p, "me.photo", "user", Some(p.userId), Json.obj("documentId" -> Json.Null))(
            (sql"update users set photo_document_id = null where id = ${p.userId} and tenant_id = ${p.tenantId}".update.run *>
              sql"update employment_records set photo_document_id = null where user_id = ${p.userId} and tenant_id = ${p.tenantId} and deleted_at is null".update.run).void
          )
          .as(Right(()): Out[Unit])
    }
    tx.transact(xa)
  }

  def deletePhoto(xa: Transactor[IO], p: Principal): IO[Out[OkResult]] =
    MutationBoundary
      .audited(p, "me.photo.delete", "user", Some(p.userId))(
        (sql"update users set photo_document_id = null where id = ${p.userId} and tenant_id = ${p.tenantId}".update.run *>
          sql"update employment_records set photo_document_id = null where user_id = ${p.userId} and tenant_id = ${p.tenantId} and deleted_at is null".update.run)
          .as(OkResult(true))
      )
      .transact(xa)
      .map(Right(_): Out[OkResult])

  def serverEndpoint(
      a: Auth,
      xa: Transactor[IO],
      store: Option[ObjectStore] = None
  ): ServerEndpoint[Any, IO] =
    endpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (_: Unit) => getMe(xa, p, store))

  /** F47 — PATCH your own colour. Server validates the format; the AA-contrast check (custom hex) lives on the web. */
  def colourServerEndpoint(a: Auth, xa: Transactor[IO]): ServerEndpoint[Any, IO] =
    colourEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic { p => (r: ColourReq) =>
        val v = r.colour.trim
        if (!ColourPalette.isValid(v))
          IO.pure(
            Left(
              (
                StatusCode.UnprocessableEntity,
                ApiError(422, "bad_colour", "Colour must be a palette key or a hex like #A45B6E.")
              )
            )
          )
        else
          MutationBoundary
            .audited(p, "me.colour", "user", Some(p.userId), Json.obj("colour" -> v.asJson))(
              sql"update users set colour = $v where id = ${p.userId} and tenant_id = ${p.tenantId}".update.run.void
            )
            .transact(xa)
            .as(Right(()): Out[Unit])
      }

  /** F01/F10 — PATCH your own profile photo (updates both `users` and any linked `employment_records` row). */
  def photoServerEndpoint(a: Auth, xa: Transactor[IO]): ServerEndpoint[Any, IO] =
    photoEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: PhotoReq) => setPhoto(xa, p, r))

  /** F01/F10 / Issue #35 — DELETE your own profile photo reference cleanly. */
  def deletePhotoServerEndpoint(a: Auth, xa: Transactor[IO]): ServerEndpoint[Any, IO] =
    deletePhotoEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (_: Unit) => deletePhoto(xa, p))

  def identitiesServerEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] =
    List(
      identitiesEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => (_: Unit) => getIdentities(xa, p)),
      linkIdentityEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => (r: LinkIdentityReq) => linkIdentity(a, xa, p, r)),
      unlinkIdentityEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => (id: UUID) => unlinkIdentity(xa, p, id))
    )

  val endpoints: List[AnyEndpoint] = List(
    endpoint,
    colourEndpoint,
    photoEndpoint,
    deletePhotoEndpoint,
    identitiesEndpoint,
    linkIdentityEndpoint,
    unlinkIdentityEndpoint
  )
}
