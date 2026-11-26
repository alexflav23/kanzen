package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.asset.{TemplateRepo, TemplateService}
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import doobie.ConnectionIO
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

/** F22 — category templates: typed per-vertical attribute schemas that validate the asset JSONB (wired into asset
  * create) and drive the Specifications UI. System defaults (`tenant_id is null`) are shared; custom templates created
  * by a tenant override only within `p.tenantId`.
  */
object Templates {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class FieldView(key: String, fieldType: String, required: Boolean)
  final case class CreateReq(verticalKey: String, name: Option[String], fields: List[FieldView])

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to templates"))

  private def toJson(fields: List[FieldView]): Json =
    Json.arr(
      fields.map(f =>
        Json.obj(
          "key" -> Json.fromString(f.key),
          "type" -> Json.fromString(f.fieldType),
          "required" -> Json.fromBoolean(f.required)
        )
      ): _*
    )

  def schema(xa: Transactor[IO], p: Principal, vertical: String): IO[Out[List[FieldView]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("asset:view"))) (Left(forbidden): Out[List[FieldView]]).pure[ConnectionIO]
      else
        TemplateRepo.schemaFor(vertical, p.tenantId).map { s =>
          val fields = s.fold(List.empty[FieldView])(j =>
            TemplateService.parseSchema(j).map(f => FieldView(f.key, f.fieldType, f.required))
          )
          Right(fields): Out[List[FieldView]]
        }
    }
    tx.transact(xa)
  }

  def create(xa: Transactor[IO], p: Principal, req: CreateReq): IO[Out[List[FieldView]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("asset:edit")))
        MutationBoundary.deny[ApiError, List[FieldView]](
          p,
          "template.create",
          "category_template",
          detail = Json.obj("verticalKey" -> req.verticalKey.asJson),
          err = forbidden
        )
      else
        MutationBoundary
          .auditedResult(p, "template.create", "category_template")(
            TemplateRepo.create(req.verticalKey, req.name, toJson(req.fields), p.tenantId)
          )(
            targetIdOf = id => Some(id),
            detailOf = _ =>
              Json.obj(
                "verticalKey" -> req.verticalKey.asJson,
                "name" -> req.name.asJson,
                "fieldCount" -> req.fields.size.asJson
              )
          )
          .as(Right(req.fields): Out[List[FieldView]])
    }
    tx.transact(xa)
  }

  private val err = statusCode.and(jsonBody[ApiError])

  val schemaEndpoint: Endpoint[String, String, (StatusCode, ApiError), List[FieldView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "templates" / path[String]("vertical"))
      .errorOut(err)
      .out(jsonBody[List[FieldView]])
      .summary("Typed attribute schema for a vertical")

  val createEndpoint: Endpoint[String, CreateReq, (StatusCode, ApiError), List[FieldView], Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "templates")
      .in(jsonBody[CreateReq])
      .errorOut(err)
      .out(jsonBody[List[FieldView]])
      .summary("Create/version a category template (Manager+)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    schemaEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (v: String) => schema(xa, p, v)),
    createEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateReq) => create(xa, p, r))
  )

  val endpoints: List[AnyEndpoint] = List(schemaEndpoint, createEndpoint)
}
