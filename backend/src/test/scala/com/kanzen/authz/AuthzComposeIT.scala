package com.kanzen.authz

import cats.effect.IO
import com.kanzen.db.TestDb
import com.kanzen.tenant.Tenant
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.util.UUID

/** F02 v2 S2 — Authz.forUser composition: multi-role union, role inheritance, nested teams, permission-set grants
  * (allow adds / deny wins), and non-breaking equivalence to the single-role authorizer.
  */
object AuthzComposeIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private def sfx = UUID.randomUUID().toString.take(8)
  private def edit = Actions.byKey("asset:edit")
  private def view = Actions.byKey("asset:view")
  private def value = Actions.byKey("asset:value")
  private def approve = Actions.byKey("bill:approve")
  private val t0 = Tenant.DefaultId

  test("multi-role: roles are additive — read ∪ write = write") { xa =>
    val u = UUID.randomUUID(); val s = sfx
    val (a, b) = (s"rbac_a_$s", s"rbac_b_$s")
    (for {
      _ <- PermissionRepo.createRole(a, None, t0)
      _ <- PermissionRepo.createRole(b, None, t0)
      _ <- PermissionRepo.upsert(a, "asset", None, "read", None, t0)
      _ <- PermissionRepo.upsert(b, "asset", None, "write", None, t0)
      _ <- sql"insert into user_roles (tenant_id, user_id, role_name) values ($t0, $u, $b)".update.run
      az <- Authz.forUser(u, a, t0)
    } yield az).transact(xa).map(az => expect(az.can(edit)) and expect(az.can(view)))
  }

  test("inheritance: a child role inherits its parent's rules") { xa =>
    val u = UUID.randomUUID(); val s = sfx
    val (parent, child) = (s"rbac_p_$s", s"rbac_c_$s")
    (for {
      _ <- PermissionRepo.createRole(parent, None, t0)
      _ <- PermissionRepo.upsert(parent, "asset", None, "read", None, t0)
      _ <- PermissionRepo.createRole(child, None, t0)
      _ <- sql"update roles set parent_role = $parent where name = $child and tenant_id = $t0".update.run
      az <- Authz.forUser(u, child, t0)
    } yield az).transact(xa).map(az => expect(az.can(view)) and expect(!az.can(edit)))
  }

  test("teams: a member inherits the team's roles, including ancestor teams (nesting)") { xa =>
    val u = UUID.randomUUID(); val s = sfx
    val (base, teamRole) = (s"rbac_base_$s", s"rbac_tw_$s")
    (for {
      _ <- PermissionRepo.createRole(base, None, t0)
      _ <- PermissionRepo.createRole(teamRole, None, t0)
      _ <- PermissionRepo.upsert(teamRole, "asset", None, "write", None, t0)
      pid <- sql"insert into teams (tenant_id, name) values ($t0, ${"parent-" + s}) returning id".query[UUID].unique
      cid <- sql"insert into teams (tenant_id, name, parent_team_id) values ($t0, ${"child-" + s}, $pid) returning id"
        .query[UUID]
        .unique
      _ <- sql"insert into team_roles (tenant_id, team_id, role_name) values ($t0, $pid, $teamRole)".update.run
      _ <- sql"insert into team_members (tenant_id, team_id, user_id) values ($t0, $cid, $u)".update.run
      az <- Authz.forUser(u, base, t0)
    } yield az).transact(xa).map(az => expect(az.can(edit)))
  }

  test("permission-set grants: allow adds an action; deny wins") { xa =>
    val u = UUID.randomUUID(); val s = sfx
    val (r, rDeny) = (s"rbac_set_$s", s"rbac_deny_$s")
    (for {
      _ <- PermissionRepo.createRole(r, None, t0)
      _ <- PermissionRepo.createRole(rDeny, None, t0)
      setId <- sql"insert into permission_sets (tenant_id, name) values ($t0, ${"finance-" + s}) returning id"
        .query[UUID]
        .unique
      _ <-
        sql"insert into permission_set_grants (set_id, resource, action, effect) values ($setId, 'bill', 'approve', 'allow')".update.run
      _ <- sql"insert into role_sets (tenant_id, role_name, set_id) values ($t0, $r, $setId)".update.run
      withAllow <- Authz.forUser(u, r, t0)
      denySet <- sql"insert into permission_sets (tenant_id, name) values ($t0, ${"nodeny-" + s}) returning id"
        .query[UUID]
        .unique
      _ <-
        sql"insert into permission_set_grants (set_id, resource, action, effect) values ($denySet, 'bill', 'approve', 'deny')".update.run
      _ <- sql"insert into role_sets (tenant_id, role_name, set_id) values ($t0, $rDeny, $denySet)".update.run
      _ <- sql"insert into user_roles (tenant_id, user_id, role_name) values ($t0, $u, $rDeny)".update.run
      withDeny <- Authz.forUser(u, r, t0)
    } yield (withAllow, withDeny)).transact(xa).map { case (allow, deny) =>
      expect(allow.can(approve)) and expect(!deny.can(approve))
    }
  }

  test("field-deny survives composition: an explicit field-level deny overrides the broader resource allow") { xa =>
    val u = UUID.randomUUID(); val s = sfx
    val r = s"rbac_fd_$s"
    (for {
      _ <- PermissionRepo.createRole(r, None, t0)
      _ <- PermissionRepo.upsert(r, "asset", None, "read", None, t0)
      _ <- PermissionRepo.upsert(r, "asset", Some("market_value"), "none", None, t0)
      az <- Authz.forUser(u, r, t0)
    } yield az).transact(xa).map { az =>
      expect(az.canRead("asset")) and
        expect(!az.canRead("asset", Some("market_value"))) and
        expect(az.filterReadable("asset", Map("title" -> 1, "market_value" -> 2)) == Map("title" -> 1))
    }
  }

  test("non-breaking: with no v2 config, forUser equals the single-role authorizer for the primary") { xa =>
    val u = UUID.randomUUID(); val s = sfx
    val r = s"rbac_eq_$s"
    (for {
      _ <- PermissionRepo.createRole(r, None, t0)
      _ <- PermissionRepo.upsert(r, "asset", None, "write", None, t0)
      composed <- Authz.forUser(u, r, t0)
      single <- Authz.authorizer(r, t0)
    } yield (composed, single)).transact(xa).map { case (c, sgl) =>
      expect(c.can(edit) == sgl.can(edit)) and expect(c.can(edit)) and expect(!c.can(value))
    }
  }
}
