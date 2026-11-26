package com.kanzen.authz

import cats.data.NonEmptyList
import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

/** F02 + F45 — DB-backed roles and permission rules, strictly tenant-scoped:
  *   - Global starter roles (`roles.tenant_id is null`) are visible across tenants; custom roles created at runtime
  *     belong strictly to `tenantId` (`roles.tenant_id = $tenantId`).
  *   - Global default rules (`permission_rules.tenant_id is null`) provide baseline grants; tenant-level edits write
  *     rows with `tenant_id = $tenantId` which shadow the global default for that `(role_name, resource, field)`
  *     without affecting any other tenant.
  */
object PermissionRepo {
  final case class RoleRow(name: String, description: Option[String], isSystem: Boolean)
  final case class RuleRow(
      role: String,
      resource: String,
      field: Option[String],
      level: String,
      propertyIds: Option[List[UUID]] = None
  )

  private def normPids(pids: Option[List[UUID]]): Option[List[UUID]] =
    pids.map(_.distinct).filter(_.nonEmpty)

  /** Merge global (`isTenant = false`) and tenant-override (`isTenant = true`) rules, preferring the tenant row. */
  private def mergeEffective(
      rows: List[(Boolean, String, Option[String], String, Option[List[UUID]])]
  ): List[(String, Option[String], String, Option[List[UUID]])] =
    rows
      .groupBy { case (_, res, f, _, _) => (res, f) }
      .values
      .toList
      .map { candidates =>
        val chosen = candidates.find(_._1).getOrElse(candidates.head)
        (chosen._2, chosen._3, chosen._4, chosen._5)
      }

  def rulesFor(roleName: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[Rule]] =
    sql"""select (pr.tenant_id is not null) as is_tenant, pr.resource, pr.field, pr.level, pr.property_ids
          from permission_rules pr
          where pr.role_name = $roleName
            and (pr.tenant_id is null or pr.tenant_id = $tenantId)
            and exists (
              select 1 from roles r
              where r.name = pr.role_name and (r.tenant_id is null or r.tenant_id = $tenantId)
            )"""
      .query[(Boolean, String, Option[String], String, Option[List[UUID]])]
      .to[List]
      .map(rows =>
        mergeEffective(rows).map { case (r, f, l, pids) =>
          Rule(r, f, Level.parse(l), normPids(pids).map(_.toSet))
        }
      )

  /** The full effective role set for a user within `tenantId`. */
  def effectiveRoleNames(
      userId: UUID,
      primaryRole: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[String]] =
    sql"""
      with recursive
      my_teams as (
        select t.id, t.parent_team_id from teams t join team_members m on m.team_id = t.id
          where m.user_id = $userId and m.tenant_id = $tenantId and t.tenant_id = $tenantId and t.deleted_at is null
        union
        select p.id, p.parent_team_id from teams p join my_teams c on p.id = c.parent_team_id
          where p.tenant_id = $tenantId and p.deleted_at is null
      ),
      base_roles(name) as (
        select $primaryRole
        union select role_name from user_roles where user_id = $userId and tenant_id = $tenantId
        union select role_name from team_roles where team_id in (select id from my_teams) and tenant_id = $tenantId
      ),
      all_roles(name) as (
        select b.name from base_roles b
        where b.name = $primaryRole or exists (
          select 1 from roles r where r.name = b.name and (r.tenant_id is null or r.tenant_id = $tenantId)
        )
        union
        select r.parent_role from roles r join all_roles a on r.name = a.name
        where r.parent_role is not null and (r.tenant_id is null or r.tenant_id = $tenantId)
      )
      select distinct name from all_roles where name is not null
    """.query[String].to[List]

  /** Each role's effective rules in `tenantId`, grouped per role. */
  def rulesForRolesGrouped(roles: List[String], tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[List[Rule]]] =
    NonEmptyList.fromList(roles) match {
      case None => List.empty[List[Rule]].pure[ConnectionIO]
      case Some(nel) =>
        (fr"""select pr.role_name, (pr.tenant_id is not null) as is_tenant, pr.resource, pr.field, pr.level, pr.property_ids
              from permission_rules pr
              where (pr.tenant_id is null or pr.tenant_id = $tenantId)
                and exists (
                  select 1 from roles r
                  where r.name = pr.role_name and (r.tenant_id is null or r.tenant_id = $tenantId)
                ) and""" ++ Fragments.in(fr"pr.role_name", nel))
          .query[(String, Boolean, String, Option[String], String, Option[List[UUID]])]
          .to[List]
          .map(
            _.groupBy(_._1).values.toList.map { roleRows =>
              val stripped = roleRows.map { case (_, isT, res, f, l, pids) => (isT, res, f, l, pids) }
              mergeEffective(stripped).map { case (res, f, l, pids) =>
                Rule(res, f, Level.parse(l), normPids(pids).map(_.toSet))
              }
            }
          )
    }

  /** Action grants from permission sets attached to any of `roles` within `tenantId`. */
  def setGrantsForRoles(roles: List[String], tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[Grant]] =
    NonEmptyList.fromList(roles) match {
      case None => List.empty[Grant].pure[ConnectionIO]
      case Some(nel) =>
        (fr"""select g.resource, g.action, g.effect, g.scope
              from permission_set_grants g
              join role_sets rs on rs.set_id = g.set_id and rs.tenant_id = $tenantId
              join permission_sets s on s.id = g.set_id
              where s.deleted_at is null
                and (s.is_system or s.tenant_id = $tenantId) and""" ++ Fragments.in(fr"rs.role_name", nel))
          .query[(String, String, String, String)]
          .to[List]
          .map(_.map { case (res, act, eff, sc) => Grant(res, act, eff == "allow", Scope.parse(sc)) })
    }

  def roles(tenantId: UUID): ConnectionIO[List[RoleRow]] =
    sql"""select distinct on (name) name, description, is_system
          from roles
          where tenant_id is null or tenant_id = $tenantId
          order by name, (tenant_id is not null) desc"""
      .query[(String, Option[String], Boolean)]
      .to[List]
      .map(_.map { case (n, d, s) => RoleRow(n, d, s) }.sortBy(r => (!r.isSystem, r.name)))

  def roles: ConnectionIO[List[RoleRow]] = roles(Tenant.DefaultId)

  def allRules(tenantId: UUID): ConnectionIO[List[RuleRow]] =
    sql"""select pr.role_name, (pr.tenant_id is not null) as is_tenant, pr.resource, pr.field, pr.level, pr.property_ids
          from permission_rules pr
          where (pr.tenant_id is null or pr.tenant_id = $tenantId)
            and exists (
              select 1 from roles r
              where r.name = pr.role_name and (r.tenant_id is null or r.tenant_id = $tenantId)
            )"""
      .query[(String, Boolean, String, Option[String], String, Option[List[UUID]])]
      .to[List]
      .map { rows =>
        rows
          .groupBy { case (r, _, res, f, _, _) => (r, res, f) }
          .values
          .toList
          .map { candidates =>
            val chosen = candidates.find(_._2).getOrElse(candidates.head)
            RuleRow(chosen._1, chosen._3, chosen._4, chosen._5, normPids(chosen._6))
          }
          .sortBy(r => (r.role, r.resource, r.field.getOrElse("")))
      }

  def allRules: ConnectionIO[List[RuleRow]] = allRules(Tenant.DefaultId)

  def roleExists(role: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists (select 1 from roles where name = $role and (tenant_id is null or tenant_id = $tenantId))"
      .query[Boolean]
      .unique

  /** Idempotent tenant-scoped upsert of a single rule (never mutates global `tenant_id is null` rows). */
  def upsert(
      role: String,
      resource: String,
      field: Option[String],
      level: String,
      propertyIds: Option[List[UUID]] = None,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] = {
    val scoped = normPids(propertyIds)
    for {
      _ <-
        sql"""delete from permission_rules
              where tenant_id = $tenantId and role_name = $role and resource = $resource and field is not distinct from $field""".update.run
      n <-
        sql"""insert into permission_rules (tenant_id, role_name, resource, field, level, property_ids)
              values ($tenantId, $role, $resource, $field, $level, $scoped)""".update.run
    } yield n
  }

  /** Delete a tenant rule; if a global seed rule exists for `(role, resource, field)`, write a tenant `none` override
    * so the role falls back to default-deny in this tenant without affecting other tenants.
    */
  def delete(
      role: String,
      resource: String,
      field: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    for {
      hasGlobal <-
        sql"""select exists (
                select 1 from permission_rules
                where tenant_id is null and role_name = $role and resource = $resource and field is not distinct from $field
              )""".query[Boolean].unique
      _ <-
        sql"""delete from permission_rules
              where tenant_id = $tenantId and role_name = $role and resource = $resource and field is not distinct from $field""".update.run
      n <-
        if (hasGlobal)
          sql"""insert into permission_rules (tenant_id, role_name, resource, field, level, property_ids)
                values ($tenantId, $role, $resource, $field, 'none', null)""".update.run
        else 1.pure[ConnectionIO]
    } yield n

  /** Create a custom (non-system) role scoped to `tenantId`. */
  def createRole(name: String, description: Option[String], tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""insert into roles (tenant_id, name, description, is_system)
          values ($tenantId, $name, $description, false)
          on conflict do nothing""".update.run

  /** `Some(true)` if system/shared-protected role, `Some(false)` if a custom role owned by `tenantId`, `None` if no
    * such role exists in `tenantId`.
    */
  def isSystemRole(name: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[Boolean]] =
    sql"""select (is_system or tenant_id is null)
          from roles
          where name = $name and (tenant_id = $tenantId or tenant_id is null)
          order by (tenant_id is not null) desc
          limit 1""".query[Boolean].option

  /** Live users in `tenantId` currently assigned this role. */
  def usersWithRole(name: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"select count(*) from users where role = $name and tenant_id = $tenantId and deleted_at is null"
      .query[Int]
      .unique

  /** Delete a custom tenant role and its tenant permission rules / role-set links. */
  def deleteRoleCascade(name: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    for {
      _ <- sql"delete from permission_rules where role_name = $name and tenant_id = $tenantId".update.run
      _ <- sql"delete from role_sets where role_name = $name and tenant_id = $tenantId".update.run
      _ <- sql"delete from team_roles where role_name = $name and tenant_id = $tenantId".update.run
      _ <- sql"delete from user_roles where role_name = $name and tenant_id = $tenantId".update.run
      n <- sql"delete from roles where name = $name and tenant_id = $tenantId and not is_system".update.run
    } yield n
}
