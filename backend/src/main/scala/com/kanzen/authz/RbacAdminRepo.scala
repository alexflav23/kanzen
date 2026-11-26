package com.kanzen.authz

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

/** F02 v2 (S4) + F45 — enterprise RBAC management repository, strictly scoped to `tenantId`:
  *   - System permission sets (`is_system = true`, `tenant_id is null`) are readable/attachable by all tenants and
  *     immutable/undeletable.
  *   - Custom permission sets (`is_system = false`, `tenant_id = $tenantId`) are strictly isolated per tenant.
  *   - Teams, team members/roles/scopes, role-set attachments, and multi-role user assignments are strictly isolated
  *     per tenant.
  */
object RbacAdminRepo {

  // ── permission sets ──────────────────────────────────────────────────────────────────────────
  final case class SetRow(id: UUID, name: String, description: Option[String], isSystem: Boolean, grantCount: Int)
  final case class GrantRow(resource: String, action: String, field: String, scope: String, effect: String)

  def listSets(tenantId: UUID): ConnectionIO[List[SetRow]] =
    sql"""select s.id, s.name, s.description, s.is_system, count(g.set_id)
          from permission_sets s left join permission_set_grants g on g.set_id = s.id
          where s.deleted_at is null and (s.is_system or s.tenant_id = $tenantId)
          group by s.id, s.name, s.description, s.is_system
          order by s.is_system desc, s.name"""
      .query[(UUID, String, Option[String], Boolean, Int)]
      .to[List]
      .map(_.map { case (i, n, d, sys, c) => SetRow(i, n, d, sys, c) })

  def listSets: ConnectionIO[List[SetRow]] = listSets(Tenant.DefaultId)

  /** True if `id` is a live system set OR a live custom set owned by `tenantId`. */
  def setExists(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"""select exists(
            select 1 from permission_sets
            where id = $id and deleted_at is null and (is_system or tenant_id = $tenantId)
          )""".query[Boolean].unique

  /** True if `id` is a custom (non-system) set owned by `tenantId` (eligible for mutation). */
  def customSetOwnedBy(id: UUID, tenantId: UUID): ConnectionIO[Boolean] =
    sql"""select exists(
            select 1 from permission_sets
            where id = $id and deleted_at is null and not is_system and tenant_id = $tenantId
          )""".query[Boolean].unique

  def setNameTaken(name: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"""select exists(
            select 1 from permission_sets
            where name = $name and deleted_at is null and (is_system or tenant_id = $tenantId)
          )""".query[Boolean].unique

  def isSystemSet(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[Boolean]] =
    sql"""select is_system from permission_sets
          where id = $id and deleted_at is null and (is_system or tenant_id = $tenantId)"""
      .query[Boolean]
      .option

  def createSet(name: String, description: Option[String], tenantId: UUID = Tenant.DefaultId): ConnectionIO[UUID] =
    sql"""insert into permission_sets (tenant_id, name, description, is_system)
          values ($tenantId, $name, $description, false) returning id""".query[UUID].unique

  def updateSet(
      id: UUID,
      name: String,
      description: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""update permission_sets set name = $name, description = $description
          where id = $id and tenant_id = $tenantId and not is_system and deleted_at is null""".update.run

  def softDeleteSet(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""update permission_sets set deleted_at = now()
          where id = $id and tenant_id = $tenantId and not is_system and deleted_at is null""".update.run

  def grantsForSet(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[GrantRow]] =
    sql"""select g.resource, g.action, g.field, g.scope, g.effect
          from permission_set_grants g
          join permission_sets s on s.id = g.set_id
          where g.set_id = $id and s.deleted_at is null and (s.is_system or s.tenant_id = $tenantId)
          order by g.resource, g.action, g.field"""
      .query[(String, String, String, String, String)]
      .to[List]
      .map(_.map { case (r, a, f, sc, e) => GrantRow(r, a, f, sc, e) })

  def upsertGrant(
      setId: UUID,
      resource: String,
      action: String,
      field: String,
      scope: String,
      effect: String
  ): ConnectionIO[Int] =
    sql"""insert into permission_set_grants (set_id, resource, action, field, scope, effect)
          values ($setId, $resource, $action, $field, $scope, $effect)
          on conflict (set_id, resource, action, field)
          do update set scope = excluded.scope, effect = excluded.effect""".update.run

  def deleteGrant(setId: UUID, resource: String, action: String, field: String): ConnectionIO[Int] =
    sql"""delete from permission_set_grants
          where set_id = $setId and resource = $resource and action = $action and field = $field""".update.run

  // ── role composition (sets + inheritance) ─────────────────────────────────────────────────────
  def setsForRole(role: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[UUID]] =
    sql"""select rs.set_id from role_sets rs join permission_sets s on s.id = rs.set_id
          where rs.role_name = $role and rs.tenant_id = $tenantId
            and s.deleted_at is null and (s.is_system or s.tenant_id = $tenantId)""".query[UUID].to[List]

  def attachSet(role: String, setId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"insert into role_sets (tenant_id, role_name, set_id) values ($tenantId, $role, $setId) on conflict do nothing".update.run

  def detachSet(role: String, setId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"delete from role_sets where tenant_id = $tenantId and role_name = $role and set_id = $setId".update.run

  def parentOf(role: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[String]] =
    sql"""select parent_role from roles
          where name = $role and (tenant_id = $tenantId or tenant_id is null)
          order by (tenant_id is not null) desc limit 1"""
      .query[Option[String]]
      .option
      .map(_.flatten)

  def setParentRole(role: String, parent: Option[String], tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update roles set parent_role = $parent where name = $role and tenant_id = $tenantId and not is_system".update.run

  def wouldCycle(role: String, parent: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"""with recursive chain(name) as (
            select $parent
            union
            select r.parent_role from roles r join chain c on r.name = c.name
            where r.parent_role is not null and (r.tenant_id is null or r.tenant_id = $tenantId)
          )
          select exists(select 1 from chain where name = $role)""".query[Boolean].unique

  // ── teams (nested) ────────────────────────────────────────────────────────────────────────────
  final case class TeamRow(
      id: UUID,
      name: String,
      parentTeamId: Option[UUID],
      description: Option[String],
      memberCount: Int,
      roleCount: Int
  )

  def listTeams(tenantId: UUID): ConnectionIO[List[TeamRow]] =
    sql"""select t.id, t.name, t.parent_team_id, t.description,
                 (select count(*) from team_members m where m.team_id = t.id and m.tenant_id = $tenantId),
                 (select count(*) from team_roles r where r.team_id = t.id and r.tenant_id = $tenantId)
          from teams t where t.tenant_id = $tenantId and t.deleted_at is null order by t.name"""
      .query[(UUID, String, Option[UUID], Option[String], Int, Int)]
      .to[List]
      .map(_.map { case (i, n, p, d, mc, rc) => TeamRow(i, n, p, d, mc, rc) })

  def listTeams: ConnectionIO[List[TeamRow]] = listTeams(Tenant.DefaultId)

  def teamExists(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from teams where id = $id and tenant_id = $tenantId and deleted_at is null)"
      .query[Boolean]
      .unique

  def createTeam(
      name: String,
      parentTeamId: Option[UUID],
      description: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into teams (tenant_id, name, parent_team_id, description)
          values ($tenantId, $name, $parentTeamId, $description) returning id"""
      .query[UUID]
      .unique

  def updateTeam(
      id: UUID,
      name: String,
      parentTeamId: Option[UUID],
      description: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""update teams set name = $name, parent_team_id = $parentTeamId, description = $description
          where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run

  def softDeleteTeam(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update teams set deleted_at = now() where id = $id and tenant_id = $tenantId and deleted_at is null".update.run

  def teamWouldCycle(team: UUID, parent: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"""with recursive chain(id) as (
            select $parent::uuid
            union
            select t.parent_team_id from teams t join chain c on t.id = c.id
            where t.parent_team_id is not null and t.tenant_id = $tenantId
          )
          select exists(select 1 from chain where id = $team)""".query[Boolean].unique

  def teamMembers(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[UUID]] =
    sql"select user_id from team_members where team_id = $id and tenant_id = $tenantId".query[UUID].to[List]
  def addMember(teamId: UUID, userId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"insert into team_members (tenant_id, team_id, user_id) values ($tenantId, $teamId, $userId) on conflict do nothing".update.run
  def removeMember(teamId: UUID, userId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"delete from team_members where team_id = $teamId and user_id = $userId and tenant_id = $tenantId".update.run

  def teamRoles(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[String]] =
    sql"select role_name from team_roles where team_id = $id and tenant_id = $tenantId order by role_name"
      .query[String]
      .to[List]
  def addTeamRole(teamId: UUID, role: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"insert into team_roles (tenant_id, team_id, role_name) values ($tenantId, $teamId, $role) on conflict do nothing".update.run
  def removeTeamRole(teamId: UUID, role: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"delete from team_roles where team_id = $teamId and role_name = $role and tenant_id = $tenantId".update.run

  def teamScopes(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[UUID]] =
    sql"select property_id from team_property_scopes where team_id = $id and tenant_id = $tenantId".query[UUID].to[List]
  def addTeamScope(teamId: UUID, propertyId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"insert into team_property_scopes (tenant_id, team_id, property_id) values ($tenantId, $teamId, $propertyId) on conflict do nothing".update.run
  def removeTeamScope(teamId: UUID, propertyId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"delete from team_property_scopes where team_id = $teamId and property_id = $propertyId and tenant_id = $tenantId".update.run

  // ── multi-role users ──────────────────────────────────────────────────────────────────────────
  /** True if `userId` exists in `users` under a DIFFERENT tenant (prevents cross-tenant user probing/assignment while
    * permitting unprovisioned/synthetic UUIDs within the caller's own tenant).
    */
  def userBelongsToOtherTenant(userId: UUID, tenantId: UUID): ConnectionIO[Boolean] =
    sql"select exists(select 1 from users where id = $userId and tenant_id <> $tenantId)".query[Boolean].unique

  def rolesForUser(userId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[String]] =
    sql"select role_name from user_roles where user_id = $userId and tenant_id = $tenantId order by role_name"
      .query[String]
      .to[List]
  def addUserRole(userId: UUID, role: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"insert into user_roles (tenant_id, user_id, role_name) values ($tenantId, $userId, $role) on conflict do nothing".update.run
  def removeUserRole(userId: UUID, role: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"delete from user_roles where user_id = $userId and role_name = $role and tenant_id = $tenantId".update.run

  def primaryRoleOf(userId: UUID, tenantId: UUID): ConnectionIO[Option[String]] =
    sql"select role from users where id = $userId and tenant_id = $tenantId and deleted_at is null".query[String].option

  def primaryRoleOf(userId: UUID): ConnectionIO[Option[String]] =
    primaryRoleOf(userId, Tenant.DefaultId)

  // ── users (assignment + preview targets) ──────────────────────────────────────────────────────
  final case class UserRow(id: UUID, displayName: String, email: String, role: String)

  def listUsers(tenantId: UUID): ConnectionIO[List[UserRow]] =
    sql"select id, display_name, email, role from users where tenant_id = $tenantId and status = 'active' and deleted_at is null order by display_name"
      .query[(UUID, String, String, String)]
      .to[List]
      .map(_.map { case (i, n, e, r) => UserRow(i, n, e, r) })

  def listUsers: ConnectionIO[List[UserRow]] =
    listUsers(Tenant.DefaultId)
}
