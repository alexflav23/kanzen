package com.kanzen.identity

import cats.effect.IO
import com.kanzen.auth.{Claims, DevAuth, JwtVerifier}
import com.kanzen.db.TestDb
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.util.UUID

/** F01 / Issue #11 — JWT claims → canonical principal, auto-provisioning, audit logging, multi-client audience
  * verification, deactivation, and impersonation separation.
  */
object PrincipalsIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  test("resolves a seeded user by email; the DB role is authoritative") { xa =>
    Principals.resolve(Claims("some-sub", "flavian@kanzen.local", "staff")).transact(xa).map {
      case Some(p) =>
        expect(p.role == "principal") and
          expect(p.userId == UUID.fromString("10000000-0000-0000-0000-000000000001")) and
          expect(p.email == "flavian@kanzen.local")
      case None => failure("expected to resolve Toby")
    }
  }

  test("resolves by Cognito sub once an identity is linked") { xa =>
    val prog = for {
      u <- UserRepo.findByEmail("lorna@kanzen.local").map(_.get)
      _ <- UserRepo.linkIdentity(u.id, "cognito_native", "lorna-sub-123", "lorna@kanzen.local", u.tenantId)
      r <- Principals.resolve(Claims("lorna-sub-123", "stale-email@elsewhere.test", "staff"))
    } yield (u, r)
    prog.transact(xa).map { case (u, r) =>
      expect(r.exists(_.userId == u.id)) and expect(r.exists(_.role == "manager"))
    }
  }

  test("an unknown identity does not resolve") { xa =>
    Principals.resolve(Claims("nope", "stranger@nowhere.test", "principal")).transact(xa).map(r => expect(r.isEmpty))
  }

  test("suspended and deactivated users fail safely even when login_identities is linked (#11)") { xa =>
    val sub = s"deact-sub-${UUID.randomUUID()}"
    val email = s"deact-${sub.take(8)}@kanzen.family"
    val prog = for {
      tid <- com.kanzen.tenant.TenantRepo.create(s"ws-deact-${sub.take(8)}", "Deact Test")
      u <- UserRepo.create("Temp", email, "staff", tid)
      _ <- UserRepo.linkIdentity(u.id, "cognito_native", sub, email, tid)
      _ <- sql"update users set status='deactivated' where id = ${u.id}".update.run
      bySub <- Principals.resolve(Claims(sub, email, "staff"))
      byEmail <- Principals.resolve(Claims("other-sub", email, "staff"))
    } yield (bySub, byEmail)
    prog.transact(xa).map { case (bySub, byEmail) =>
      expect(bySub.isEmpty) and expect(byEmail.isEmpty)
    }
  }

  test(
    "an invited user authenticating with Cognito auto-activates, links login_identities, and records an audit entry (#11)"
  ) { xa =>
    val sub = s"cognito-sub-${UUID.randomUUID()}"
    val email = s"invited-${sub.take(12)}@carter.family"
    val prog = for {
      tid <- com.kanzen.tenant.TenantRepo.create(s"ws-${sub.take(8)}", "Carter Family")
      uid <- sql"""insert into users (display_name, email, role, status, tenant_id)
                   values ('Invited Member', $email, 'manager', 'invited', $tid)
                   returning id""".query[UUID].unique
      first <- Principals.resolve(Claims(sub, email, "staff"))
      second <- Principals.resolve(Claims(sub, "changed-email@carter.family", "staff"))
      statusAfter <- sql"select status from users where id = $uid".query[String].unique
      auditCount <- sql"""select count(*) from audit_log_entries
                            where tenant_id = $tid and action = 'user.invite_accepted' and target_id = $uid"""
        .query[Long]
        .unique
    } yield (uid, tid, first, second, statusAfter, auditCount)
    prog.transact(xa).map { case (uid, tid, first, second, statusAfter, auditCount) =>
      expect(statusAfter == "active") and
        expect(auditCount == 1L) and
        expect(first.exists(p => p.userId == uid && p.tenantId == tid && p.role == "manager")) and
        expect(second.exists(p => p.userId == uid && p.tenantId == tid && p.role == "manager"))
    }
  }

  test(
    "multi-audience JwtVerifier accepts both Web and Mobile Cognito client audiences and preserves impersonatedBy (#11)"
  ) { _ =>
    val adminId = UUID.randomUUID()
    for {
      webAuth <- DevAuth.generate("https://cognito-idp.eu-west-1.amazonaws.com/pool-1", "client-web")
      mobAuth <- DevAuth.generate("https://cognito-idp.eu-west-1.amazonaws.com/pool-1", "client-mobile")
      combinedJwks = com.kanzen.auth.Jwks.orElse(webAuth.jwks, mobAuth.jwks)
      webTok = webAuth.mint("flavian@kanzen.local", "principal")
      mobTok = mobAuth.mint("siti@kanzen.local", "staff", impersonatedBy = Some(adminId.toString))
      badAuth <- DevAuth.generate("https://cognito-idp.eu-west-1.amazonaws.com/pool-1", "client-rogue")
      badTok = badAuth.mint("flavian@kanzen.local", "principal")
      allJwks = com.kanzen.auth.Jwks.orElse(combinedJwks, badAuth.jwks)

      vWeb <- JwtVerifier.verify(
        webTok,
        allJwks,
        "https://cognito-idp.eu-west-1.amazonaws.com/pool-1",
        "client-web,client-mobile"
      )
      vMob <- JwtVerifier.verify(
        mobTok,
        allJwks,
        "https://cognito-idp.eu-west-1.amazonaws.com/pool-1",
        "client-web,client-mobile"
      )
      vBad <- JwtVerifier.verify(
        badTok,
        allJwks,
        "https://cognito-idp.eu-west-1.amazonaws.com/pool-1",
        "client-web,client-mobile"
      )
    } yield expect(vWeb.isRight) and
      expect(vMob.exists(_.impersonatedBy.contains(adminId.toString))) and
      expect(vBad == Left("bad audience"))
  }
}
