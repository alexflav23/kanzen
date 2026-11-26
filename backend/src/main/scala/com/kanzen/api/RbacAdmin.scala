package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz, Level, PermissionRepo, RbacAdminRepo}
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

/** F02 v2 (S4) — the enterprise RBAC builder's management API: permission sets + grants, role composition (sets +
  * parent inheritance), nested teams (members / roles / property scopes), multi-role users, and an
  * **effective-permissions preview** (runs the real `Authz.forUser` resolution). Gated on `*`-admin, strictly isolated
  * per tenant (`p.tenantId`), with immutable system starter sets and centralized transactional audit logging.
  */
object RbacAdmin {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  // ── DTOs ──────────────────────────────────────────────────────────────────────────────────────
  final case class SetDto(id: UUID, name: String, description: Option[String], isSystem: Boolean, grantCount: Int)
  final case class GrantDto(resource: String, action: String, field: String, scope: String, effect: String)
  final case class SetReq(name: String, description: Option[String])
  final case class RoleCompositionDto(role: String, parentRole: Option[String], setIds: List[UUID])
  final case class ParentReq(parent: Option[String])
  final case class AttachSetReq(setId: UUID)
  final case class TeamDto(
      id: UUID,
      name: String,
      parentTeamId: Option[UUID],
      description: Option[String],
      memberCount: Int,
      roleCount: Int
  )
  final case class TeamDetailDto(
      id: UUID,
      name: String,
      parentTeamId: Option[UUID],
      description: Option[String],
      members: List[UUID],
      roles: List[String],
      propertyScopes: List[UUID]
  )
  final case class TeamReq(name: String, parentTeamId: Option[UUID], description: Option[String])
  final case class MemberReq(userId: UUID)
  final case class RoleNameReq(role: String)
  final case class ScopeReq(propertyId: UUID)
  final case class EffActionDto(key: String, resource: String, verb: String, scope: String, sensitive: Boolean)
  final case class EffectiveDto(
      userId: UUID,
      primaryRole: Option[String],
      effectiveRoles: List[String],
      allowed: List[EffActionDto]
  )
  final case class Ok(ok: Boolean)

  private val SCOPES = Set("all", "property", "team", "own")
  private val EFFECTS = Set("allow", "deny")

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "Only an admin can manage RBAC."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private def notFound(m: String): (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", m))
  private def conflict(m: String): (StatusCode, ApiError) = (StatusCode.Conflict, ApiError(409, "conflict", m))

  private def adminOnlyRead[A](p: Principal)(body: => ConnectionIO[Out[A]]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(authz => if (authz.can(Level.Admin, "*")) body else (Left(forbidden): Out[A]).pure[ConnectionIO])

  private def adminOnlyWrite[A](
      p: Principal,
      auditAction: String,
      targetType: String,
      targetId: Option[UUID] = None,
      deniedDetail: Json = Json.obj()
  )(body: => ConnectionIO[Out[A]]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(authz =>
        if (authz.can(Level.Admin, "*")) body
        else MutationBoundary.deny(p, auditAction, targetType, targetId, deniedDetail, forbidden)
      )

  // ── permission sets ──────────────────────────────────────────────────────────────────────────
  def listSets(xa: Transactor[IO], p: Principal): IO[Out[List[SetDto]]] =
    adminOnlyRead(p)(
      RbacAdminRepo
        .listSets(p.tenantId)
        .map(rs => Right(rs.map(s => SetDto(s.id, s.name, s.description, s.isSystem, s.grantCount))): Out[List[SetDto]])
    ).transact(xa)

  def createSet(xa: Transactor[IO], p: Principal, req: SetReq): IO[Out[SetDto]] =
    adminOnlyWrite(p, "rbac.set.create", "permission_set", deniedDetail = Json.obj("name" -> req.name.asJson)) {
      val name = req.name.trim
      if (name.isEmpty) (Left(badReq("name is required")): Out[SetDto]).pure[ConnectionIO]
      else
        RbacAdminRepo.setNameTaken(name, p.tenantId).flatMap {
          case true =>
            (Left(conflict("a permission set with that name already exists")): Out[SetDto]).pure[ConnectionIO]
          case false =>
            MutationBoundary
              .auditedResult(p, "rbac.set.create", "permission_set")(
                RbacAdminRepo
                  .createSet(name, req.description, p.tenantId)
                  .map(id => SetDto(id, name, req.description, isSystem = false, 0))
              )(
                targetIdOf = s => Some(s.id),
                detailOf = s => Json.obj("id" -> s.id.asJson, "name" -> s.name.asJson)
              )
              .map(Right(_): Out[SetDto])
        }
    }.transact(xa)

  def updateSet(xa: Transactor[IO], p: Principal, id: UUID, req: SetReq): IO[Out[Ok]] =
    adminOnlyWrite(p, "rbac.set.update", "permission_set", Some(id), Json.obj("name" -> req.name.asJson)) {
      val name = req.name.trim
      if (name.isEmpty) (Left(badReq("name is required")): Out[Ok]).pure[ConnectionIO]
      else
        RbacAdminRepo.isSystemSet(id, p.tenantId).flatMap {
          case None => (Left(notFound("no such permission set")): Out[Ok]).pure[ConnectionIO]
          case Some(true) => (Left(conflict("system permission sets can't be modified")): Out[Ok]).pure[ConnectionIO]
          case Some(false) =>
            MutationBoundary
              .audited(
                p,
                "rbac.set.update",
                "permission_set",
                Some(id),
                Json.obj("id" -> id.asJson, "name" -> name.asJson)
              )(RbacAdminRepo.updateSet(id, name, req.description, p.tenantId).as(Ok(true)))
              .map(Right(_): Out[Ok])
        }
    }.transact(xa)

  def deleteSet(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[Ok]] =
    adminOnlyWrite(p, "rbac.set.delete", "permission_set", Some(id)) {
      RbacAdminRepo.isSystemSet(id, p.tenantId).flatMap {
        case None => (Left(notFound("no such permission set")): Out[Ok]).pure[ConnectionIO]
        case Some(true) => (Left(conflict("system permission sets can't be deleted")): Out[Ok]).pure[ConnectionIO]
        case Some(false) =>
          MutationBoundary
            .audited(p, "rbac.set.delete", "permission_set", Some(id), Json.obj("id" -> id.asJson))(
              RbacAdminRepo.softDeleteSet(id, p.tenantId).as(Ok(true))
            )
            .map(Right(_): Out[Ok])
      }
    }.transact(xa)

  def grants(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[List[GrantDto]]] =
    adminOnlyRead(p) {
      RbacAdminRepo.setExists(id, p.tenantId).flatMap {
        case false => (Left(notFound("no such permission set")): Out[List[GrantDto]]).pure[ConnectionIO]
        case true =>
          RbacAdminRepo
            .grantsForSet(id, p.tenantId)
            .map(gs =>
              Right(gs.map(g => GrantDto(g.resource, g.action, g.field, g.scope, g.effect))): Out[List[GrantDto]]
            )
      }
    }.transact(xa)

  private def validGrant(resource: String, action: String): Option[String] =
    if (resource == "*") None
    else if (!Actions.resources.contains(resource)) Some(s"unknown resource: $resource")
    else if (action == "*") None
    else if (!Actions.all.exists(a => a.resource == resource && a.verb == action))
      Some(s"unknown action $resource:$action")
    else None

  def upsertGrant(xa: Transactor[IO], p: Principal, id: UUID, g: GrantDto): IO[Out[GrantDto]] =
    adminOnlyWrite(p, "rbac.grant.set", "permission_set", Some(id), Json.obj("grant" -> g.asJson)) {
      val v = validGrant(g.resource, g.action)
      if (!SCOPES(g.scope))
        (Left(badReq(s"scope must be one of ${SCOPES.mkString(", ")}")): Out[GrantDto]).pure[ConnectionIO]
      else if (!EFFECTS(g.effect))
        (Left(badReq(s"effect must be one of ${EFFECTS.mkString(", ")}")): Out[GrantDto]).pure[ConnectionIO]
      else if (v.isDefined) (Left(badReq(v.get)): Out[GrantDto]).pure[ConnectionIO]
      else
        RbacAdminRepo.isSystemSet(id, p.tenantId).flatMap {
          case None => (Left(notFound("no such permission set")): Out[GrantDto]).pure[ConnectionIO]
          case Some(true) =>
            (Left(conflict("system permission sets can't be modified")): Out[GrantDto]).pure[ConnectionIO]
          case Some(false) =>
            MutationBoundary
              .audited(
                p,
                "rbac.grant.set",
                "permission_set",
                Some(id),
                Json.obj("setId" -> id.asJson, "grant" -> g.asJson)
              )(RbacAdminRepo.upsertGrant(id, g.resource, g.action, g.field, g.scope, g.effect).as(g))
              .map(Right(_): Out[GrantDto])
        }
    }.transact(xa)

  def deleteGrant(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      resource: String,
      action: String,
      field: String
  ): IO[Out[Ok]] =
    adminOnlyWrite(
      p,
      "rbac.grant.delete",
      "permission_set",
      Some(id),
      Json.obj("resource" -> resource.asJson, "action" -> action.asJson)
    ) {
      RbacAdminRepo.isSystemSet(id, p.tenantId).flatMap {
        case None => (Left(notFound("no such permission set")): Out[Ok]).pure[ConnectionIO]
        case Some(true) => (Left(conflict("system permission sets can't be modified")): Out[Ok]).pure[ConnectionIO]
        case Some(false) =>
          MutationBoundary
            .audited(
              p,
              "rbac.grant.delete",
              "permission_set",
              Some(id),
              Json.obj("setId" -> id.asJson, "resource" -> resource.asJson, "action" -> action.asJson)
            )(RbacAdminRepo.deleteGrant(id, resource, action, field).as(Ok(true)))
            .map(Right(_): Out[Ok])
      }
    }.transact(xa)

  // ── role composition ──────────────────────────────────────────────────────────────────────────
  def composition(xa: Transactor[IO], p: Principal, role: String): IO[Out[RoleCompositionDto]] =
    adminOnlyRead(p) {
      PermissionRepo.roleExists(role, p.tenantId).flatMap {
        case false => (Left(notFound("no such role")): Out[RoleCompositionDto]).pure[ConnectionIO]
        case true =>
          for {
            parent <- RbacAdminRepo.parentOf(role, p.tenantId)
            sets <- RbacAdminRepo.setsForRole(role, p.tenantId)
          } yield Right(RoleCompositionDto(role, parent, sets)): Out[RoleCompositionDto]
      }
    }.transact(xa)

  def setParent(xa: Transactor[IO], p: Principal, role: String, req: ParentReq): IO[Out[Ok]] =
    adminOnlyWrite(
      p,
      "rbac.role.parent",
      "role",
      deniedDetail = Json.obj("role" -> role.asJson, "parent" -> req.parent.asJson)
    ) {
      PermissionRepo.isSystemRole(role, p.tenantId).flatMap {
        case None => (Left(notFound("no such role")): Out[Ok]).pure[ConnectionIO]
        case Some(true) => (Left(conflict("system roles can't be reparented")): Out[Ok]).pure[ConnectionIO]
        case Some(false) =>
          req.parent match {
            case None =>
              MutationBoundary
                .audited(p, "rbac.role.parent", "role", None, Json.obj("role" -> role.asJson, "parent" -> Json.Null))(
                  RbacAdminRepo.setParentRole(role, None, p.tenantId).as(Ok(true))
                )
                .map(Right(_): Out[Ok])
            case Some(par) if par == role =>
              (Left(badReq("a role can't be its own parent")): Out[Ok]).pure[ConnectionIO]
            case Some(par) =>
              PermissionRepo.roleExists(par, p.tenantId).flatMap {
                case false => (Left(badReq(s"no such parent role: $par")): Out[Ok]).pure[ConnectionIO]
                case true =>
                  RbacAdminRepo.wouldCycle(role, par, p.tenantId).flatMap {
                    case true =>
                      (Left(conflict("that parent would create an inheritance cycle")): Out[Ok]).pure[ConnectionIO]
                    case false =>
                      MutationBoundary
                        .audited(
                          p,
                          "rbac.role.parent",
                          "role",
                          None,
                          Json.obj("role" -> role.asJson, "parent" -> par.asJson)
                        )(RbacAdminRepo.setParentRole(role, Some(par), p.tenantId).as(Ok(true)))
                        .map(Right(_): Out[Ok])
                  }
              }
          }
      }
    }.transact(xa)

  def attachSet(xa: Transactor[IO], p: Principal, role: String, req: AttachSetReq): IO[Out[Ok]] =
    adminOnlyWrite(
      p,
      "rbac.role.attach_set",
      "role",
      deniedDetail = Json.obj("role" -> role.asJson, "setId" -> req.setId.asJson)
    ) {
      for {
        roleOk <- PermissionRepo.roleExists(role, p.tenantId)
        setOk <- RbacAdminRepo.setExists(req.setId, p.tenantId)
        res <-
          if (!roleOk) (Left(notFound("no such role")): Out[Ok]).pure[ConnectionIO]
          else if (!setOk) (Left(notFound("no such permission set")): Out[Ok]).pure[ConnectionIO]
          else
            MutationBoundary
              .audited(
                p,
                "rbac.role.attach_set",
                "role",
                Some(req.setId),
                Json.obj("role" -> role.asJson, "setId" -> req.setId.asJson)
              )(RbacAdminRepo.attachSet(role, req.setId, p.tenantId).as(Ok(true)))
              .map(Right(_): Out[Ok])
      } yield res
    }.transact(xa)

  def detachSet(xa: Transactor[IO], p: Principal, role: String, setId: UUID): IO[Out[Ok]] =
    adminOnlyWrite(
      p,
      "rbac.role.detach_set",
      "role",
      Some(setId),
      Json.obj("role" -> role.asJson, "setId" -> setId.asJson)
    ) {
      MutationBoundary
        .audited(
          p,
          "rbac.role.detach_set",
          "role",
          Some(setId),
          Json.obj("role" -> role.asJson, "setId" -> setId.asJson)
        )(RbacAdminRepo.detachSet(role, setId, p.tenantId).as(Ok(true)))
        .map(Right(_): Out[Ok])
    }.transact(xa)

  // ── teams ─────────────────────────────────────────────────────────────────────────────────────
  def listTeams(xa: Transactor[IO], p: Principal): IO[Out[List[TeamDto]]] =
    adminOnlyRead(p)(
      RbacAdminRepo
        .listTeams(p.tenantId)
        .map(ts =>
          Right(
            ts.map(t => TeamDto(t.id, t.name, t.parentTeamId, t.description, t.memberCount, t.roleCount))
          ): Out[List[TeamDto]]
        )
    ).transact(xa)

  def teamDetail(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[TeamDetailDto]] =
    adminOnlyRead(p) {
      RbacAdminRepo.teamExists(id, p.tenantId).flatMap {
        case false => (Left(notFound("no such team")): Out[TeamDetailDto]).pure[ConnectionIO]
        case true =>
          for {
            t <- RbacAdminRepo.listTeams(p.tenantId).map(_.find(_.id == id))
            members <- RbacAdminRepo.teamMembers(id, p.tenantId)
            roles <- RbacAdminRepo.teamRoles(id, p.tenantId)
            scopes <- RbacAdminRepo.teamScopes(id, p.tenantId)
          } yield t match {
            case None => Left(notFound("no such team"))
            case Some(row) =>
              Right(TeamDetailDto(row.id, row.name, row.parentTeamId, row.description, members, roles, scopes))
          }
      }
    }.transact(xa)

  def createTeam(xa: Transactor[IO], p: Principal, req: TeamReq): IO[Out[TeamDto]] =
    adminOnlyWrite(p, "rbac.team.create", "team", deniedDetail = Json.obj("name" -> req.name.asJson)) {
      val name = req.name.trim
      if (name.isEmpty) (Left(badReq("name is required")): Out[TeamDto]).pure[ConnectionIO]
      else
        req.parentTeamId
          .fold(true.pure[ConnectionIO])(pid => RbacAdminRepo.teamExists(pid, p.tenantId))
          .flatMap { parentOk =>
            if (!parentOk) (Left(notFound("no such parent team")): Out[TeamDto]).pure[ConnectionIO]
            else
              MutationBoundary
                .auditedResult(p, "rbac.team.create", "team")(
                  RbacAdminRepo
                    .createTeam(name, req.parentTeamId, req.description, p.tenantId)
                    .map(id => TeamDto(id, name, req.parentTeamId, req.description, 0, 0))
                )(
                  targetIdOf = t => Some(t.id),
                  detailOf = t => Json.obj("id" -> t.id.asJson, "name" -> t.name.asJson)
                )
                .map(Right(_): Out[TeamDto])
          }
    }.transact(xa)

  def updateTeam(xa: Transactor[IO], p: Principal, id: UUID, req: TeamReq): IO[Out[Ok]] =
    adminOnlyWrite(p, "rbac.team.update", "team", Some(id), Json.obj("name" -> req.name.asJson)) {
      val name = req.name.trim
      if (name.isEmpty) (Left(badReq("name is required")): Out[Ok]).pure[ConnectionIO]
      else
        RbacAdminRepo.teamExists(id, p.tenantId).flatMap {
          case false => (Left(notFound("no such team")): Out[Ok]).pure[ConnectionIO]
          case true =>
            req.parentTeamId
              .fold(true.pure[ConnectionIO])(par => RbacAdminRepo.teamExists(par, p.tenantId))
              .flatMap {
                case false => (Left(notFound("no such parent team")): Out[Ok]).pure[ConnectionIO]
                case true =>
                  val cycle = req.parentTeamId match {
                    case Some(par) if par == id => true.pure[ConnectionIO]
                    case Some(par) => RbacAdminRepo.teamWouldCycle(id, par, p.tenantId)
                    case None => false.pure[ConnectionIO]
                  }
                  cycle.flatMap {
                    case true => (Left(conflict("that parent would create a team cycle")): Out[Ok]).pure[ConnectionIO]
                    case false =>
                      MutationBoundary
                        .audited(
                          p,
                          "rbac.team.update",
                          "team",
                          Some(id),
                          Json.obj("id" -> id.asJson, "name" -> name.asJson)
                        )(
                          RbacAdminRepo.updateTeam(id, name, req.parentTeamId, req.description, p.tenantId).as(Ok(true))
                        )
                        .map(Right(_): Out[Ok])
                  }
              }
        }
    }.transact(xa)

  def deleteTeam(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[Ok]] =
    adminOnlyWrite(p, "rbac.team.delete", "team", Some(id)) {
      RbacAdminRepo.teamExists(id, p.tenantId).flatMap {
        case false => (Left(notFound("no such team")): Out[Ok]).pure[ConnectionIO]
        case true =>
          MutationBoundary
            .audited(p, "rbac.team.delete", "team", Some(id), Json.obj("id" -> id.asJson))(
              RbacAdminRepo.softDeleteTeam(id, p.tenantId).as(Ok(true))
            )
            .map(Right(_): Out[Ok])
      }
    }.transact(xa)

  def addMember(xa: Transactor[IO], p: Principal, id: UUID, req: MemberReq): IO[Out[Ok]] =
    adminOnlyWrite(
      p,
      "rbac.team.add_member",
      "team",
      Some(id),
      Json.obj("userId" -> req.userId.asJson)
    ) {
      for {
        teamOk <- RbacAdminRepo.teamExists(id, p.tenantId)
        otherTenantUser <- RbacAdminRepo.userBelongsToOtherTenant(req.userId, p.tenantId)
        res <-
          if (!teamOk) (Left(notFound("no such team")): Out[Ok]).pure[ConnectionIO]
          else if (otherTenantUser) (Left(notFound("no such user")): Out[Ok]).pure[ConnectionIO]
          else
            MutationBoundary
              .audited(
                p,
                "rbac.team.add_member",
                "team",
                Some(id),
                Json.obj("teamId" -> id.asJson, "userId" -> req.userId.asJson)
              )(RbacAdminRepo.addMember(id, req.userId, p.tenantId).as(Ok(true)))
              .map(Right(_): Out[Ok])
      } yield res
    }.transact(xa)

  def removeMember(xa: Transactor[IO], p: Principal, id: UUID, userId: UUID): IO[Out[Ok]] =
    adminOnlyWrite(
      p,
      "rbac.team.remove_member",
      "team",
      Some(id),
      Json.obj("userId" -> userId.asJson)
    ) {
      RbacAdminRepo.teamExists(id, p.tenantId).flatMap {
        case false => (Left(notFound("no such team")): Out[Ok]).pure[ConnectionIO]
        case true =>
          MutationBoundary
            .audited(
              p,
              "rbac.team.remove_member",
              "team",
              Some(id),
              Json.obj("teamId" -> id.asJson, "userId" -> userId.asJson)
            )(RbacAdminRepo.removeMember(id, userId, p.tenantId).as(Ok(true)))
            .map(Right(_): Out[Ok])
      }
    }.transact(xa)

  def addTeamRole(xa: Transactor[IO], p: Principal, id: UUID, req: RoleNameReq): IO[Out[Ok]] =
    adminOnlyWrite(p, "rbac.team.add_role", "team", Some(id), Json.obj("role" -> req.role.asJson)) {
      for {
        teamOk <- RbacAdminRepo.teamExists(id, p.tenantId)
        roleOk <- PermissionRepo.roleExists(req.role, p.tenantId)
        res <-
          if (!teamOk) (Left(notFound("no such team")): Out[Ok]).pure[ConnectionIO]
          else if (!roleOk) (Left(notFound("no such role")): Out[Ok]).pure[ConnectionIO]
          else
            MutationBoundary
              .audited(
                p,
                "rbac.team.add_role",
                "team",
                Some(id),
                Json.obj("teamId" -> id.asJson, "role" -> req.role.asJson)
              )(RbacAdminRepo.addTeamRole(id, req.role, p.tenantId).as(Ok(true)))
              .map(Right(_): Out[Ok])
      } yield res
    }.transact(xa)

  def removeTeamRole(xa: Transactor[IO], p: Principal, id: UUID, role: String): IO[Out[Ok]] =
    adminOnlyWrite(p, "rbac.team.remove_role", "team", Some(id), Json.obj("role" -> role.asJson)) {
      RbacAdminRepo.teamExists(id, p.tenantId).flatMap {
        case false => (Left(notFound("no such team")): Out[Ok]).pure[ConnectionIO]
        case true =>
          MutationBoundary
            .audited(
              p,
              "rbac.team.remove_role",
              "team",
              Some(id),
              Json.obj("teamId" -> id.asJson, "role" -> role.asJson)
            )(RbacAdminRepo.removeTeamRole(id, role, p.tenantId).as(Ok(true)))
            .map(Right(_): Out[Ok])
      }
    }.transact(xa)

  def addTeamScope(xa: Transactor[IO], p: Principal, id: UUID, req: ScopeReq): IO[Out[Ok]] =
    adminOnlyWrite(
      p,
      "rbac.team.add_scope",
      "team",
      Some(id),
      Json.obj("propertyId" -> req.propertyId.asJson)
    ) {
      for {
        teamOk <- RbacAdminRepo.teamExists(id, p.tenantId)
        propOk <-
          sql"select exists(select 1 from properties where id = ${req.propertyId} and tenant_id = ${p.tenantId} and deleted_at is null)"
            .query[Boolean]
            .unique
        res <-
          if (!teamOk) (Left(notFound("no such team")): Out[Ok]).pure[ConnectionIO]
          else if (!propOk) (Left(notFound("no such property")): Out[Ok]).pure[ConnectionIO]
          else
            MutationBoundary
              .audited(
                p,
                "rbac.team.add_scope",
                "team",
                Some(id),
                Json.obj("teamId" -> id.asJson, "propertyId" -> req.propertyId.asJson)
              )(RbacAdminRepo.addTeamScope(id, req.propertyId, p.tenantId).as(Ok(true)))
              .map(Right(_): Out[Ok])
      } yield res
    }.transact(xa)

  def removeTeamScope(xa: Transactor[IO], p: Principal, id: UUID, propertyId: UUID): IO[Out[Ok]] =
    adminOnlyWrite(p, "rbac.team.remove_scope", "team", Some(id), Json.obj("propertyId" -> propertyId.asJson)) {
      RbacAdminRepo.teamExists(id, p.tenantId).flatMap {
        case false => (Left(notFound("no such team")): Out[Ok]).pure[ConnectionIO]
        case true =>
          MutationBoundary
            .audited(
              p,
              "rbac.team.remove_scope",
              "team",
              Some(id),
              Json.obj("teamId" -> id.asJson, "propertyId" -> propertyId.asJson)
            )(RbacAdminRepo.removeTeamScope(id, propertyId, p.tenantId).as(Ok(true)))
            .map(Right(_): Out[Ok])
      }
    }.transact(xa)

  // ── multi-role users ──────────────────────────────────────────────────────────────────────────
  final case class UserDto(id: UUID, displayName: String, email: String, role: String)

  def listUsers(xa: Transactor[IO], p: Principal): IO[Out[List[UserDto]]] =
    adminOnlyRead(p)(
      RbacAdminRepo
        .listUsers(p.tenantId)
        .map(us => Right(us.map(u => UserDto(u.id, u.displayName, u.email, u.role))): Out[List[UserDto]])
    ).transact(xa)

  def userRoles(xa: Transactor[IO], p: Principal, userId: UUID): IO[Out[List[String]]] =
    adminOnlyRead(p) {
      RbacAdminRepo.userBelongsToOtherTenant(userId, p.tenantId).flatMap {
        case true => (Left(notFound("no such user")): Out[List[String]]).pure[ConnectionIO]
        case false => RbacAdminRepo.rolesForUser(userId, p.tenantId).map(rs => Right(rs): Out[List[String]])
      }
    }.transact(xa)

  def addUserRole(xa: Transactor[IO], p: Principal, userId: UUID, req: RoleNameReq): IO[Out[Ok]] =
    adminOnlyWrite(p, "rbac.user.add_role", "user", Some(userId), Json.obj("role" -> req.role.asJson)) {
      for {
        otherTenantUser <- RbacAdminRepo.userBelongsToOtherTenant(userId, p.tenantId)
        roleOk <- PermissionRepo.roleExists(req.role, p.tenantId)
        res <-
          if (otherTenantUser) (Left(notFound("no such user")): Out[Ok]).pure[ConnectionIO]
          else if (!roleOk) (Left(badReq("no such role")): Out[Ok]).pure[ConnectionIO]
          else
            MutationBoundary
              .audited(
                p,
                "rbac.user.add_role",
                "user",
                Some(userId),
                Json.obj("userId" -> userId.asJson, "role" -> req.role.asJson)
              )(RbacAdminRepo.addUserRole(userId, req.role, p.tenantId).as(Ok(true)))
              .map(Right(_): Out[Ok])
      } yield res
    }.transact(xa)

  def removeUserRole(xa: Transactor[IO], p: Principal, userId: UUID, role: String): IO[Out[Ok]] =
    adminOnlyWrite(p, "rbac.user.remove_role", "user", Some(userId), Json.obj("role" -> role.asJson)) {
      RbacAdminRepo.userBelongsToOtherTenant(userId, p.tenantId).flatMap {
        case true => (Left(notFound("no such user")): Out[Ok]).pure[ConnectionIO]
        case false =>
          MutationBoundary
            .audited(
              p,
              "rbac.user.remove_role",
              "user",
              Some(userId),
              Json.obj("userId" -> userId.asJson, "role" -> role.asJson)
            )(RbacAdminRepo.removeUserRole(userId, role, p.tenantId).as(Ok(true)))
            .map(Right(_): Out[Ok])
      }
    }.transact(xa)

  // ── effective-permissions preview ──────────────────────────────────────────────────────────────
  def effective(xa: Transactor[IO], p: Principal, userId: UUID): IO[Out[EffectiveDto]] =
    adminOnlyRead(p) {
      RbacAdminRepo.userBelongsToOtherTenant(userId, p.tenantId).flatMap {
        case true => (Left(notFound("no such user")): Out[EffectiveDto]).pure[ConnectionIO]
        case false =>
          for {
            primary <- RbacAdminRepo.primaryRoleOf(userId, p.tenantId)
            prim = primary.getOrElse("")
            authz <- Authz.forUser(userId, prim, p.tenantId)
            roles <- PermissionRepo.effectiveRoleNames(userId, prim, p.tenantId)
          } yield {
            val allowed = Actions.all.filter(authz.can).map { a =>
              EffActionDto(a.key, a.resource, a.verb, authz.scopeFor(a).name, a.sensitive)
            }
            Right(EffectiveDto(userId, primary, roles.filter(_.nonEmpty).sorted, allowed)): Out[EffectiveDto]
          }
      }
    }.transact(xa)

  // ── endpoints ────────────────────────────────────────────────────────────────────────────────
  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()
  private val base = "api" / "admin" / "rbac"

  val listSetsEp = endpoint.get
    .securityIn(bearer)
    .in(base / "sets")
    .errorOut(err)
    .out(jsonBody[List[SetDto]])
    .summary("List permission sets (admin)")
  val createSetEp = endpoint.post
    .securityIn(bearer)
    .in(base / "sets")
    .in(jsonBody[SetReq])
    .errorOut(err)
    .out(jsonBody[SetDto])
    .summary("Create a permission set")
  val updateSetEp = endpoint.put
    .securityIn(bearer)
    .in(base / "sets" / path[UUID]("id"))
    .in(jsonBody[SetReq])
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Rename/redescribe a permission set")
  val deleteSetEp = endpoint.delete
    .securityIn(bearer)
    .in(base / "sets" / path[UUID]("id"))
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Delete a (non-system) permission set")
  val grantsEp = endpoint.get
    .securityIn(bearer)
    .in(base / "sets" / path[UUID]("id") / "grants")
    .errorOut(err)
    .out(jsonBody[List[GrantDto]])
    .summary("Grants in a permission set")
  val upsertGrantEp = endpoint.put
    .securityIn(bearer)
    .in(base / "sets" / path[UUID]("id") / "grants")
    .in(jsonBody[GrantDto])
    .errorOut(err)
    .out(jsonBody[GrantDto])
    .summary("Add/update a grant (object × action + scope + effect)")
  val deleteGrantEp = endpoint.delete
    .securityIn(bearer)
    .in(base / "sets" / path[UUID]("id") / "grants")
    .in(query[String]("resource").and(query[String]("action")).and(query[String]("field")))
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Remove a grant")

  val compositionEp = endpoint.get
    .securityIn(bearer)
    .in(base / "roles" / path[String]("role") / "composition")
    .errorOut(err)
    .out(jsonBody[RoleCompositionDto])
    .summary("A role's parent + attached sets")
  val parentEp = endpoint.put
    .securityIn(bearer)
    .in(base / "roles" / path[String]("role") / "parent")
    .in(jsonBody[ParentReq])
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Set/clear a role's parent (cycle-guarded)")
  val attachSetEp = endpoint.post
    .securityIn(bearer)
    .in(base / "roles" / path[String]("role") / "sets")
    .in(jsonBody[AttachSetReq])
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Attach a permission set to a role")
  val detachSetEp = endpoint.delete
    .securityIn(bearer)
    .in(base / "roles" / path[String]("role") / "sets" / path[UUID]("setId"))
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Detach a permission set from a role")

  val listTeamsEp = endpoint.get
    .securityIn(bearer)
    .in(base / "teams")
    .errorOut(err)
    .out(jsonBody[List[TeamDto]])
    .summary("List teams")
  val teamDetailEp = endpoint.get
    .securityIn(bearer)
    .in(base / "teams" / path[UUID]("id"))
    .errorOut(err)
    .out(jsonBody[TeamDetailDto])
    .summary("A team's members, roles + property scopes")
  val createTeamEp = endpoint.post
    .securityIn(bearer)
    .in(base / "teams")
    .in(jsonBody[TeamReq])
    .errorOut(err)
    .out(jsonBody[TeamDto])
    .summary("Create a team (optionally nested)")
  val updateTeamEp = endpoint.put
    .securityIn(bearer)
    .in(base / "teams" / path[UUID]("id"))
    .in(jsonBody[TeamReq])
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Rename/reparent a team (cycle-guarded)")
  val deleteTeamEp = endpoint.delete
    .securityIn(bearer)
    .in(base / "teams" / path[UUID]("id"))
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Delete a team")
  val addMemberEp = endpoint.post
    .securityIn(bearer)
    .in(base / "teams" / path[UUID]("id") / "members")
    .in(jsonBody[MemberReq])
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Add a member to a team")
  val removeMemberEp = endpoint.delete
    .securityIn(bearer)
    .in(base / "teams" / path[UUID]("id") / "members" / path[UUID]("userId"))
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Remove a member from a team")
  val addTeamRoleEp = endpoint.post
    .securityIn(bearer)
    .in(base / "teams" / path[UUID]("id") / "roles")
    .in(jsonBody[RoleNameReq])
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Grant a role to a team")
  val removeTeamRoleEp = endpoint.delete
    .securityIn(bearer)
    .in(base / "teams" / path[UUID]("id") / "roles" / path[String]("role"))
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Remove a role from a team")
  val addTeamScopeEp = endpoint.post
    .securityIn(bearer)
    .in(base / "teams" / path[UUID]("id") / "scopes")
    .in(jsonBody[ScopeReq])
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Add a property scope to a team")
  val removeTeamScopeEp = endpoint.delete
    .securityIn(bearer)
    .in(base / "teams" / path[UUID]("id") / "scopes" / path[UUID]("propertyId"))
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Remove a property scope from a team")

  val listUsersEp = endpoint.get
    .securityIn(bearer)
    .in(base / "users")
    .errorOut(err)
    .out(jsonBody[List[UserDto]])
    .summary("List accounts (for member/assignment pickers + the effective preview)")
  val userRolesEp = endpoint.get
    .securityIn(bearer)
    .in(base / "users" / path[UUID]("userId") / "roles")
    .errorOut(err)
    .out(jsonBody[List[String]])
    .summary("A user's additional (non-primary) roles")
  val addUserRoleEp = endpoint.post
    .securityIn(bearer)
    .in(base / "users" / path[UUID]("userId") / "roles")
    .in(jsonBody[RoleNameReq])
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Assign an additional role to a user")
  val removeUserRoleEp = endpoint.delete
    .securityIn(bearer)
    .in(base / "users" / path[UUID]("userId") / "roles" / path[String]("role"))
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Remove an additional role from a user")
  val effectiveEp = endpoint.get
    .securityIn(bearer)
    .in(base / "users" / path[UUID]("userId") / "effective")
    .errorOut(err)
    .out(jsonBody[EffectiveDto])
    .summary("A user's effective permissions (real Authz.forUser resolution)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    listSetsEp.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => listSets(xa, p)),
    createSetEp.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: SetReq) => createSet(xa, p, r)),
    updateSetEp.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => updateSet(xa, p, id, r) }),
    deleteSetEp.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => deleteSet(xa, p, id)),
    grantsEp.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => grants(xa, p, id)),
    upsertGrantEp.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, g) => upsertGrant(xa, p, id, g) }),
    deleteGrantEp
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, res, act, fld) =>
        deleteGrant(xa, p, id, res, act, fld)
      }),
    compositionEp.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: String) => composition(xa, p, r)),
    parentEp.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (r, req) => setParent(xa, p, r, req) }),
    attachSetEp.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (r, req) => attachSet(xa, p, r, req) }),
    detachSetEp.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (r, sid) => detachSet(xa, p, r, sid) }),
    listTeamsEp.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => listTeams(xa, p)),
    teamDetailEp.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => teamDetail(xa, p, id)),
    createTeamEp.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: TeamReq) => createTeam(xa, p, r)),
    updateTeamEp.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => updateTeam(xa, p, id, r) }),
    deleteTeamEp.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => deleteTeam(xa, p, id)),
    addMemberEp.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => addMember(xa, p, id, r) }),
    removeMemberEp
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, uid) =>
        removeMember(xa, p, id, uid)
      }),
    addTeamRoleEp.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => addTeamRole(xa, p, id, r) }),
    removeTeamRoleEp
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, role) =>
        removeTeamRole(xa, p, id, role)
      }),
    addTeamScopeEp
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => addTeamScope(xa, p, id, r) }),
    removeTeamScopeEp
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, pid) =>
        removeTeamScope(xa, p, id, pid)
      }),
    listUsersEp.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => listUsers(xa, p)),
    userRolesEp.serverSecurityLogic(a.securityLogic).serverLogic(p => (uid: UUID) => userRoles(xa, p, uid)),
    addUserRoleEp
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (uid, r) => addUserRole(xa, p, uid, r) }),
    removeUserRoleEp
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (uid, role) =>
        removeUserRole(xa, p, uid, role)
      }),
    effectiveEp.serverSecurityLogic(a.securityLogic).serverLogic(p => (uid: UUID) => effective(xa, p, uid))
  )

  val endpoints: List[AnyEndpoint] = List(
    listSetsEp,
    createSetEp,
    updateSetEp,
    deleteSetEp,
    grantsEp,
    upsertGrantEp,
    deleteGrantEp,
    compositionEp,
    parentEp,
    attachSetEp,
    detachSetEp,
    listTeamsEp,
    teamDetailEp,
    createTeamEp,
    updateTeamEp,
    deleteTeamEp,
    addMemberEp,
    removeMemberEp,
    addTeamRoleEp,
    removeTeamRoleEp,
    addTeamScopeEp,
    removeTeamScopeEp,
    listUsersEp,
    userRolesEp,
    addUserRoleEp,
    removeUserRoleEp,
    effectiveEp
  )
}
