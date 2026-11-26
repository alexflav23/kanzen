package com.kanzen.api

import cats.effect.IO
import com.kanzen.tenant.Tenant
import com.kanzen.auth.Principal
import com.kanzen.authz.PermissionRepo
import com.kanzen.lists.ListRepo
import com.kanzen.db.TestDb
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.util.UUID

/** F02 v2 S3 — verb-level granularity through the migrated Lists endpoints. */
object ListsActionScopeIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private def sfx = UUID.randomUUID().toString.take(8)
  private val t0 = Tenant.DefaultId

  test("deny list:order: a list-writer with a deny grant on order can edit but not place the order") { xa =>
    val u = UUID.randomUUID(); val s = sfx
    val role = s"rbac_lo_$s"
    val prog = for {
      _ <- PermissionRepo.createRole(role, None, t0).transact(xa)
      _ <- PermissionRepo.upsert(role, "list", None, "write", None, t0).transact(xa)
      setId <-
        sql"insert into permission_sets (tenant_id, name) values ($t0, ${"noorder-" + s}) returning id"
          .query[UUID]
          .unique
          .transact(xa)
      _ <-
        sql"insert into permission_set_grants (set_id, resource, action, effect) values ($setId, 'list', 'order', 'deny')".update.run
          .transact(xa)
      _ <- sql"insert into role_sets (tenant_id, role_name, set_id) values ($t0, $role, $setId)".update.run.transact(xa)
      listId <- ListRepo.createList(t0, None, s"RBAC list $s", None).transact(xa)
      p = Principal(u, "u", "u@k.local", role)
      edited <- Lists.update(
        xa,
        p,
        listId,
        Lists.EditListReq(s"Renamed $s", None, None, None, None, "grocery")
      )
      ordered <- Lists.placeOrder(xa, p, listId)
    } yield (edited, ordered)
    prog.map { case (edited, ordered) =>
      expect(edited.isRight) and
        expect(ordered.left.exists(_._1.code == 403))
    }
  }

  test("grant list:order only: a role with no list rule, granted just order, can place orders but not edit") { xa =>
    val u = UUID.randomUUID(); val s = sfx
    val role = s"rbac_oo_$s"
    val prog = for {
      _ <- PermissionRepo.createRole(role, None, t0).transact(xa)
      setId <-
        sql"insert into permission_sets (tenant_id, name) values ($t0, ${"orderonly-" + s}) returning id"
          .query[UUID]
          .unique
          .transact(xa)
      _ <-
        sql"insert into permission_set_grants (set_id, resource, action, effect) values ($setId, 'list', 'order', 'allow')".update.run
          .transact(xa)
      _ <- sql"insert into role_sets (tenant_id, role_name, set_id) values ($t0, $role, $setId)".update.run.transact(xa)
      listId <- ListRepo.createList(t0, None, s"RBAC list2 $s", None).transact(xa)
      p = Principal(u, "u", "u@k.local", role)
      ordered <- Lists.placeOrder(xa, p, listId)
      edited <- Lists.update(
        xa,
        p,
        listId,
        Lists.EditListReq(s"Nope $s", None, None, None, None, "grocery")
      )
    } yield (ordered, edited)
    prog.map { case (ordered, edited) =>
      expect(ordered.isRight) and
        expect(edited.left.exists(_._1.code == 403))
    }
  }
}
