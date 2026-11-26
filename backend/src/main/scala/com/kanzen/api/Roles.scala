package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz, Level, PermissionRepo}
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

/** F02 — admin role-management: read and edit the permission matrix scoped strictly to `p.tenantId`. Custom roles and
  * rule overrides are isolated per tenant; global system/starter roles cannot be deleted by a tenant; every allowed and
  * denied write is transactionally audited.
  */
object Roles {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class RoleDto(name: String, description: Option[String], isSystem: Boolean)
  final case class RuleDto(
      role: String,
      resource: String,
      field: Option[String],
      level: String,
      propertyIds: Option[List[UUID]] = None
  )
  final case class SetRuleReq(
      role: String,
      resource: String,
      field: Option[String],
      level: String,
      propertyIds: Option[List[UUID]] = None
  )
  final case class CreateRoleReq(name: String, description: Option[String])
  final case class ActionDto(resource: String, verb: String, minLevel: String, sensitive: Boolean)
  final case class Ok(ok: Boolean)

  private val levels = Set("none", "read", "write", "admin")

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "Only an admin can manage roles."))
  private def badRequest(msg: String): (StatusCode, ApiError) =
    (StatusCode.BadRequest, ApiError(400, "bad_request", msg))
  private val locked: (StatusCode, ApiError) =
    (
      StatusCode.Conflict,
      ApiError(409, "locked", "The principal's root admin grant can't be changed (lockout protection).")
    )
  private val notFoundRole: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such role."))
  private val systemRole: (StatusCode, ApiError) =
    (StatusCode.Conflict, ApiError(409, "system_role", "System roles can't be deleted."))
  private val roleExistsErr: (StatusCode, ApiError) =
    (StatusCode.Conflict, ApiError(409, "exists", "A role with that name already exists."))
  private def inUse(n: Int): (StatusCode, ApiError) =
    (StatusCode.Conflict, ApiError(409, "role_in_use", s"$n user(s) still have this role — reassign them first."))

  /** The one rule that must never be weakened or removed, else the admin loses all access. */
  private def isRootGrant(role: String, resource: String, field: Option[String]): Boolean =
    role == "principal" && resource == "*" && field.isEmpty

  private def adminOnlyRead[A](p: Principal)(body: => ConnectionIO[Out[A]]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(authz => if (authz.can(Level.Admin, "*")) body else (Left(forbidden): Out[A]).pure[ConnectionIO])

  private def adminOnlyWrite[A](
      p: Principal,
      auditAction: String,
      targetType: String,
      deniedDetail: Json = Json.obj()
  )(body: => ConnectionIO[Out[A]]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(authz =>
        if (authz.can(Level.Admin, "*")) body
        else MutationBoundary.deny(p, auditAction, targetType, None, deniedDetail, forbidden)
      )

  def listRoles(xa: Transactor[IO], p: Principal): IO[Out[List[RoleDto]]] =
    adminOnlyRead(p)(
      PermissionRepo
        .roles(p.tenantId)
        .map(rs => Right(rs.map(r => RoleDto(r.name, r.description, r.isSystem))): Out[List[RoleDto]])
    ).transact(xa)

  /** F02 v2 — the canonical action catalogue (object × verb) the builder UI renders. */
  def catalogue(xa: Transactor[IO], p: Principal): IO[Out[List[ActionDto]]] =
    adminOnlyRead(p)(
      (Right(Actions.all.map(a => ActionDto(a.resource, a.verb, Level.label(a.minLevel), a.sensitive))): Out[
        List[ActionDto]
      ])
        .pure[ConnectionIO]
    ).transact(xa)

  def listRules(xa: Transactor[IO], p: Principal): IO[Out[List[RuleDto]]] =
    adminOnlyRead(p)(
      PermissionRepo
        .allRules(p.tenantId)
        .map(rs => Right(rs.map(r => RuleDto(r.role, r.resource, r.field, r.level, r.propertyIds))): Out[List[RuleDto]])
    ).transact(xa)

  def setRule(xa: Transactor[IO], p: Principal, req: SetRuleReq): IO[Out[RuleDto]] =
    adminOnlyWrite(
      p,
      "permission.set",
      "permission_rule",
      Json.obj("role" -> req.role.asJson, "resource" -> req.resource.asJson, "level" -> req.level.asJson)
    ) {
      val scoped = req.propertyIds.map(_.distinct).filter(_.nonEmpty)
      if (!levels(req.level))
        (Left(badRequest(s"level must be one of ${levels.mkString(", ")}")): Out[RuleDto]).pure[ConnectionIO]
      else if (isRootGrant(req.role, req.resource, req.field) && (req.level != "admin" || scoped.nonEmpty))
        (Left(locked): Out[RuleDto]).pure[ConnectionIO]
      else
        PermissionRepo.roleExists(req.role, p.tenantId).flatMap {
          case false => (Left(badRequest(s"no such role: ${req.role}")): Out[RuleDto]).pure[ConnectionIO]
          case true =>
            MutationBoundary
              .audited(
                p,
                "permission.set",
                "permission_rule",
                None,
                Json.obj(
                  "role" -> req.role.asJson,
                  "resource" -> req.resource.asJson,
                  "field" -> req.field.asJson,
                  "level" -> req.level.asJson,
                  "propertyIds" -> scoped.asJson
                )
              )(
                PermissionRepo
                  .upsert(req.role, req.resource, req.field, req.level, scoped, p.tenantId)
                  .as(RuleDto(req.role, req.resource, req.field, req.level, scoped))
              )
              .map(Right(_): Out[RuleDto])
        }
    }.transact(xa)

  def deleteRule(xa: Transactor[IO], p: Principal, role: String, resource: String, field: Option[String]): IO[Out[Ok]] =
    adminOnlyWrite(
      p,
      "permission.delete",
      "permission_rule",
      Json.obj("role" -> role.asJson, "resource" -> resource.asJson, "field" -> field.asJson)
    ) {
      if (isRootGrant(role, resource, field)) (Left(locked): Out[Ok]).pure[ConnectionIO]
      else
        MutationBoundary
          .audited(
            p,
            "permission.delete",
            "permission_rule",
            None,
            Json.obj("role" -> role.asJson, "resource" -> resource.asJson, "field" -> field.asJson)
          )(PermissionRepo.delete(role, resource, field, p.tenantId).as(Ok(true)))
          .map(Right(_): Out[Ok])
    }.transact(xa)

  def createRole(xa: Transactor[IO], p: Principal, req: CreateRoleReq): IO[Out[RoleDto]] =
    adminOnlyWrite(p, "role.create", "role", Json.obj("name" -> req.name.asJson)) {
      val name = req.name.trim
      if (name.isEmpty) (Left(badRequest("role name is required")): Out[RoleDto]).pure[ConnectionIO]
      else
        PermissionRepo.roleExists(name, p.tenantId).flatMap {
          case true => (Left(roleExistsErr): Out[RoleDto]).pure[ConnectionIO]
          case false =>
            MutationBoundary
              .audited(
                p,
                "role.create",
                "role",
                None,
                Json.obj("name" -> name.asJson, "description" -> req.description.asJson)
              )(
                PermissionRepo
                  .createRole(name, req.description, p.tenantId)
                  .as(RoleDto(name, req.description, isSystem = false))
              )
              .map(Right(_): Out[RoleDto])
        }
    }.transact(xa)

  def deleteRole(xa: Transactor[IO], p: Principal, name: String): IO[Out[Ok]] =
    adminOnlyWrite(p, "role.delete", "role", Json.obj("name" -> name.asJson)) {
      PermissionRepo.isSystemRole(name, p.tenantId).flatMap {
        case None => (Left(notFoundRole): Out[Ok]).pure[ConnectionIO]
        case Some(true) => (Left(systemRole): Out[Ok]).pure[ConnectionIO]
        case Some(false) =>
          PermissionRepo.usersWithRole(name, p.tenantId).flatMap { n =>
            if (n > 0) (Left(inUse(n)): Out[Ok]).pure[ConnectionIO]
            else
              MutationBoundary
                .audited(p, "role.delete", "role", None, Json.obj("name" -> name.asJson))(
                  PermissionRepo.deleteRoleCascade(name, p.tenantId).as(Ok(true))
                )
                .map(Right(_): Out[Ok])
          }
      }
    }.transact(xa)

  private val err = statusCode.and(jsonBody[ApiError])

  val rolesEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[RoleDto], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "admin" / "roles")
      .errorOut(err)
      .out(jsonBody[List[RoleDto]])
      .summary("List roles (admin only)")

  val createRoleEndpoint: Endpoint[String, CreateRoleReq, (StatusCode, ApiError), RoleDto, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "admin" / "roles")
      .in(jsonBody[CreateRoleReq])
      .errorOut(err)
      .out(jsonBody[RoleDto])
      .summary("Create a custom role — starts default-deny (admin only; audited)")

  val deleteRoleEndpoint: Endpoint[String, String, (StatusCode, ApiError), Ok, Any] =
    sttp.tapir.endpoint.delete
      .securityIn(auth.bearer[String]())
      .in("api" / "admin" / "roles")
      .in(query[String]("name"))
      .errorOut(err)
      .out(jsonBody[Ok])
      .summary("Delete a custom role + its rules (admin only; system + in-use protected; audited)")

  val catalogueEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[ActionDto], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "admin" / "permission-catalogue")
      .errorOut(err)
      .out(jsonBody[List[ActionDto]])
      .summary("The canonical action catalogue — object × verb (admin only)")

  val rulesEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[RuleDto], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "admin" / "permissions")
      .errorOut(err)
      .out(jsonBody[List[RuleDto]])
      .summary("The full permission matrix (admin only)")

  val setEndpoint: Endpoint[String, SetRuleReq, (StatusCode, ApiError), RuleDto, Any] =
    sttp.tapir.endpoint.put
      .securityIn(auth.bearer[String]())
      .in("api" / "admin" / "permissions")
      .in(jsonBody[SetRuleReq])
      .errorOut(err)
      .out(jsonBody[RuleDto])
      .summary("Set a permission rule (admin only; audited; root grant protected)")

  val deleteEndpoint: Endpoint[String, (String, String, Option[String]), (StatusCode, ApiError), Ok, Any] =
    sttp.tapir.endpoint.delete
      .securityIn(auth.bearer[String]())
      .in("api" / "admin" / "permissions")
      .in(query[String]("role").and(query[String]("resource")).and(query[Option[String]]("field")))
      .errorOut(err)
      .out(jsonBody[Ok])
      .summary("Delete a permission rule → role falls back to default-deny (admin only; audited)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    rolesEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => listRoles(xa, p)),
    createRoleEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CreateRoleReq) => createRole(xa, p, r)),
    deleteRoleEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (n: String) => deleteRole(xa, p, n)),
    catalogueEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => catalogue(xa, p)),
    rulesEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => listRules(xa, p)),
    setEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: SetRuleReq) => setRule(xa, p, r)),
    deleteEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (role: String, resource: String, field: Option[String]) =>
        deleteRule(xa, p, role, resource, field)
      })
  )

  val endpoints: List[AnyEndpoint] =
    List(
      rolesEndpoint,
      createRoleEndpoint,
      deleteRoleEndpoint,
      catalogueEndpoint,
      rulesEndpoint,
      setEndpoint,
      deleteEndpoint
    )
}
