package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.asset.{FieldDef, TemplateEnumOption, TemplateRepo, TemplateService}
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

import java.util.UUID

/** F22 / #29 — category templates: typed per-vertical attribute schemas (including `enum` / `select` options with
  * stable IDs, deprecation, and per-field `displayLabel`) plus atomic key-rename and option-value migrations within
  * `p.tenantId`.
  */
object Templates {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class FieldView(
      key: String,
      fieldType: String,
      required: Boolean,
      displayLabel: Option[String] = None,
      options: List[TemplateEnumOption] = Nil
  )
  final case class TemplateSummaryView(
      id: UUID,
      verticalKey: String,
      name: Option[String],
      version: Int,
      isTenantOverride: Boolean,
      fields: List[FieldView]
  )
  final case class CreateReq(verticalKey: String, name: Option[String], fields: List[FieldView])
  final case class MigrateKeyReq(fromKey: String, toKey: String, newDisplayLabel: Option[String] = None)
  final case class MigrateKeyResult(
      templateId: UUID,
      verticalKey: String,
      fromKey: String,
      toKey: String,
      recordsMigrated: Int,
      fields: List[FieldView]
  )
  final case class MigrateOptionReq(
      fieldKey: String,
      fromValue: String,
      toValue: String,
      deprecateOld: Option[Boolean] = None
  )
  final case class MigrateOptionResult(
      templateId: UUID,
      verticalKey: String,
      fieldKey: String,
      fromValue: String,
      toValue: String,
      recordsMigrated: Int,
      fields: List[FieldView]
  )

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to templates"))
  private val notFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "template or field not found"))
  private def badReq(m: String): (StatusCode, ApiError) =
    (StatusCode.BadRequest, ApiError(400, "bad_request", m))

  private def toFieldDef(f: FieldView): FieldDef =
    FieldDef(
      f.key.trim,
      f.fieldType.trim,
      f.required,
      f.displayLabel.map(_.trim).filter(_.nonEmpty),
      TemplateService.normalizeOptions(f.key.trim, f.options)
    )

  private def fromFieldDef(f: FieldDef): FieldView =
    FieldView(f.key, f.fieldType, f.required, f.displayLabel, f.options)

  def list(xa: Transactor[IO], p: Principal): IO[Out[List[TemplateSummaryView]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("asset:view")))
        (Left(forbidden): Out[List[TemplateSummaryView]]).pure[ConnectionIO]
      else
        TemplateRepo.listEffective(p.tenantId).map { rows =>
          Right(
            rows.map(r =>
              TemplateSummaryView(
                r.id,
                r.verticalKey,
                r.name,
                r.version,
                r.isTenantOverride,
                TemplateService.parseSchema(r.schema).map(fromFieldDef)
              )
            )
          ): Out[List[TemplateSummaryView]]
        }
    }
    tx.transact(xa)
  }

  def schema(xa: Transactor[IO], p: Principal, vertical: String): IO[Out[List[FieldView]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("asset:view"))) (Left(forbidden): Out[List[FieldView]]).pure[ConnectionIO]
      else
        TemplateRepo.schemaFor(vertical, p.tenantId).map { s =>
          val fields = s.fold(List.empty[FieldView])(j => TemplateService.parseSchema(j).map(fromFieldDef))
          Right(fields): Out[List[FieldView]]
        }
    }
    tx.transact(xa)
  }

  def create(xa: Transactor[IO], p: Principal, req: CreateReq): IO[Out[List[FieldView]]] =
    if (req.verticalKey.trim.isEmpty) IO.pure(Left(badReq("verticalKey required")))
    else if (req.fields.exists(f => f.key.trim.isEmpty)) IO.pure(Left(badReq("field key required")))
    else if (req.fields.exists(f => !TemplateService.SupportedTypes.contains(f.fieldType.trim)))
      IO.pure(Left(badReq(s"fieldType must be one of ${TemplateService.SupportedTypes.toList.sorted.mkString(", ")}")))
    else {
      val defs = req.fields.map(toFieldDef)
      val normalizedViews = defs.map(fromFieldDef)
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
              TemplateRepo.create(req.verticalKey.trim, req.name, TemplateService.toJson(defs), p.tenantId)
            )(
              targetIdOf = id => Some(id),
              detailOf = _ =>
                Json.obj(
                  "verticalKey" -> req.verticalKey.trim.asJson,
                  "name" -> req.name.asJson,
                  "fieldCount" -> normalizedViews.size.asJson
                )
            )
            .as(Right(normalizedViews): Out[List[FieldView]])
      }
      tx.transact(xa)
    }

  def migrateKey(xa: Transactor[IO], p: Principal, vertical: String, req: MigrateKeyReq): IO[Out[MigrateKeyResult]] =
    if (req.fromKey.trim.isEmpty || req.toKey.trim.isEmpty)
      IO.pure(Left(badReq("fromKey and toKey are required")))
    else {
      val detail = Json.obj(
        "verticalKey" -> vertical.asJson,
        "fromKey" -> req.fromKey.trim.asJson,
        "toKey" -> req.toKey.trim.asJson
      )
      val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
        if (!authz.can(Actions.byKey("asset:edit")))
          MutationBoundary.deny[ApiError, MigrateKeyResult](
            p,
            "template.migrate_key",
            "category_template",
            detail = detail,
            err = forbidden
          )
        else
          TemplateRepo
            .migrateKey(vertical.trim, req.fromKey.trim, req.toKey.trim, req.newDisplayLabel, p.tenantId)
            .flatMap {
              case None => (Left(notFound): Out[MigrateKeyResult]).pure[ConnectionIO]
              case Some((tplId, migrated, updatedDefs)) =>
                val res = MigrateKeyResult(
                  tplId,
                  vertical.trim,
                  req.fromKey.trim,
                  req.toKey.trim,
                  migrated,
                  updatedDefs.map(fromFieldDef)
                )
                MutationBoundary
                  .audited(
                    p,
                    "template.migrate_key",
                    "category_template",
                    Some(tplId),
                    detail.deepMerge(Json.obj("recordsMigrated" -> migrated.asJson))
                  )(res.pure[ConnectionIO])
                  .map(Right(_): Out[MigrateKeyResult])
            }
      }
      tx.transact(xa)
    }

  def migrateOption(
      xa: Transactor[IO],
      p: Principal,
      vertical: String,
      req: MigrateOptionReq
  ): IO[Out[MigrateOptionResult]] =
    if (req.fieldKey.trim.isEmpty || req.fromValue.trim.isEmpty || req.toValue.trim.isEmpty)
      IO.pure(Left(badReq("fieldKey, fromValue, and toValue are required")))
    else {
      val deprecate = req.deprecateOld.getOrElse(true)
      val detail = Json.obj(
        "verticalKey" -> vertical.asJson,
        "fieldKey" -> req.fieldKey.trim.asJson,
        "fromValue" -> req.fromValue.trim.asJson,
        "toValue" -> req.toValue.trim.asJson,
        "deprecateOld" -> deprecate.asJson
      )
      val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
        if (!authz.can(Actions.byKey("asset:edit")))
          MutationBoundary.deny[ApiError, MigrateOptionResult](
            p,
            "template.migrate_option",
            "category_template",
            detail = detail,
            err = forbidden
          )
        else
          TemplateRepo
            .migrateOption(
              vertical.trim,
              req.fieldKey.trim,
              req.fromValue.trim,
              req.toValue.trim,
              deprecate,
              p.tenantId
            )
            .flatMap {
              case None => (Left(notFound): Out[MigrateOptionResult]).pure[ConnectionIO]
              case Some((tplId, migrated, updatedDefs)) =>
                val res = MigrateOptionResult(
                  tplId,
                  vertical.trim,
                  req.fieldKey.trim,
                  req.fromValue.trim,
                  req.toValue.trim,
                  migrated,
                  updatedDefs.map(fromFieldDef)
                )
                MutationBoundary
                  .audited(
                    p,
                    "template.migrate_option",
                    "category_template",
                    Some(tplId),
                    detail.deepMerge(Json.obj("recordsMigrated" -> migrated.asJson))
                  )(res.pure[ConnectionIO])
                  .map(Right(_): Out[MigrateOptionResult])
            }
      }
      tx.transact(xa)
    }

  private val err = statusCode.and(jsonBody[ApiError])

  val listEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[TemplateSummaryView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "templates")
      .errorOut(err)
      .out(jsonBody[List[TemplateSummaryView]])
      .summary("List active category templates across verticals")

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

  val migrateKeyEndpoint: Endpoint[String, (String, MigrateKeyReq), (StatusCode, ApiError), MigrateKeyResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "templates" / path[String]("vertical") / "migrate-key")
      .in(jsonBody[MigrateKeyReq])
      .errorOut(err)
      .out(jsonBody[MigrateKeyResult])
      .summary("Rename a template key and atomically migrate tenant asset JSONB attributes")

  val migrateOptionEndpoint
      : Endpoint[String, (String, MigrateOptionReq), (StatusCode, ApiError), MigrateOptionResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "templates" / path[String]("vertical") / "migrate-option")
      .in(jsonBody[MigrateOptionReq])
      .errorOut(err)
      .out(jsonBody[MigrateOptionResult])
      .summary("Migrate an enum/select option across tenant asset JSONB attributes")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    listEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => list(xa, p)),
    schemaEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (v: String) => schema(xa, p, v)),
    createEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateReq) => create(xa, p, r)),
    migrateKeyEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (v, r) => migrateKey(xa, p, v, r) }),
    migrateOptionEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (v, r) => migrateOption(xa, p, v, r) })
  )

  val endpoints: List[AnyEndpoint] =
    List(listEndpoint, schemaEndpoint, createEndpoint, migrateKeyEndpoint, migrateOptionEndpoint)
}
