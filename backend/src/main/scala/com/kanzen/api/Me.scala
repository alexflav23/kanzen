package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Authz, Level, PermissionRepo}
import com.kanzen.docs.DocumentRepo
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

import java.util.UUID

/** Phase 0 / F01-F02 / Issue #35 — `GET /api/me` + profile colour & photo lifecycle (`PATCH` + `DELETE /api/me/photo`),
  * obeying effective-principal document visibility and degrading cleanly to `photoUrl = None` when missing/deleted.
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

  val endpoints: List[AnyEndpoint] = List(endpoint, colourEndpoint, photoEndpoint, deletePhotoEndpoint)
}
