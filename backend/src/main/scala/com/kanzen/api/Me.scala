package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.Auth
import com.kanzen.authz.{Level, PermissionRepo}
import com.kanzen.docs.DocumentRepo
import com.kanzen.profile.ColourPalette
import com.kanzen.s3.ObjectStore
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

/** Phase 0 / F01-F02 — `GET /api/me`: the authenticated principal **and its effective permission set**, so the web
  * recalibrates the whole UI to whoever is signed in (nav, actions and fields shown only where the principal has access
  * — default-deny, no "show-everything-then-403"). `impersonatedBy` is set when an admin is acting-as this user (the
  * impersonation engine).
  */
object Me {
  private val PHOTO_TTL = 3600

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

  def serverEndpoint(
      a: Auth,
      xa: Transactor[IO],
      store: Option[ObjectStore] = None
  ): ServerEndpoint[Any, IO] =
    endpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p =>
        (_: Unit) => {
          val tx = for {
            rules <- PermissionRepo.rulesFor(p.role, p.tenantId)
            row <- sql"""select u.display_name, u.colour, d.s3_key
                         from users u
                         left join documents d
                           on d.id = coalesce(
                                u.photo_document_id,
                                (select er.photo_document_id from employment_records er
                                 where er.user_id = u.id and er.tenant_id = ${p.tenantId}
                                   and er.deleted_at is null order by er.created_at limit 1)
                              )
                           and d.tenant_id = ${p.tenantId} and d.deleted_at is null
                         where u.id = ${p.userId} and u.tenant_id = ${p.tenantId}"""
              .query[(String, String, Option[String])]
              .option
          } yield (rules, row)
          tx.transact(xa).flatMap { case (rules, row) =>
            val (nm, col, s3Key) = row.getOrElse((p.email, ColourPalette.defaultFor(p.userId), None))
            val presigned: IO[Option[String]] = (store, s3Key) match {
              case (Some(st), Some(k)) => st.presignGet(k, PHOTO_TTL).map(Some(_))
              case _ => IO.pure(None)
            }
            presigned.map { photoUrl =>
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
                  photoUrl
                )
              ): Either[(StatusCode, ApiError), MeResponse]
            }
          }
        }
      )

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
            .as(Right(()): Either[(StatusCode, ApiError), Unit])
      }

  /** F01/F10 — PATCH your own profile photo (updates both `users` and any linked `employment_records` row). */
  def photoServerEndpoint(a: Auth, xa: Transactor[IO]): ServerEndpoint[Any, IO] =
    photoEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic { p => (r: PhotoReq) =>
        val tx = r.documentId match {
          case Some(did) =>
            DocumentRepo.find(did, p.tenantId).flatMap {
              case None =>
                (Left((StatusCode.BadRequest, ApiError(400, "bad_request", "Document not found."))): Either[
                  (StatusCode, ApiError),
                  Unit
                ]).pure[doobie.ConnectionIO]
              case Some(_) =>
                MutationBoundary
                  .audited(p, "me.photo", "user", Some(p.userId), Json.obj("documentId" -> did.asJson))(
                    (sql"update users set photo_document_id = $did where id = ${p.userId} and tenant_id = ${p.tenantId}".update.run *>
                      sql"update employment_records set photo_document_id = $did where user_id = ${p.userId} and tenant_id = ${p.tenantId} and deleted_at is null".update.run).void
                  )
                  .as(Right(()): Either[(StatusCode, ApiError), Unit])
            }
          case None =>
            MutationBoundary
              .audited(p, "me.photo", "user", Some(p.userId), Json.obj("documentId" -> Json.Null))(
                (sql"update users set photo_document_id = null where id = ${p.userId} and tenant_id = ${p.tenantId}".update.run *>
                  sql"update employment_records set photo_document_id = null where user_id = ${p.userId} and tenant_id = ${p.tenantId} and deleted_at is null".update.run).void
              )
              .as(Right(()): Either[(StatusCode, ApiError), Unit])
        }
        tx.transact(xa)
      }

  val endpoints: List[AnyEndpoint] = List(endpoint, colourEndpoint, photoEndpoint)
}
