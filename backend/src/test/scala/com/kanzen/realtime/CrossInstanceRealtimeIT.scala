package com.kanzen.realtime

import cats.effect.{Deferred, IO, Ref}
import cats.syntax.all._
import com.kanzen.auth.Principal
import com.kanzen.authz.Authz
import com.kanzen.db.TestDb
import com.kanzen.events.{Actor, Envelope, EventRepo, Subject}
import com.kanzen.tenant.{Tenant, TenantRepo}
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.syntax._
import weaver.IOSuite

import java.util.UUID
import scala.concurrent.duration._

/** Issue #15 — Proves that an `event_outbox` event committed on Backend Instance A crosses JVM boundaries via
  * PostgreSQL `NOTIFY kanzen_outbox` / `LISTEN kanzen_outbox` + `event_outbox.seq` cursor polling and arrives live at a
  * subscriber attached to Backend Instance B's [[RealtimeHub]] — without duplicating self-published `seq`s on Instance
  * A and while preserving strict tenant & RBAC filtering on Instance B.
  */
object CrossInstanceRealtimeIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  test(
    "outbox event committed + locally published on Instance A streams live to Instance B via LISTEN/NOTIFY without self-duplicating on Instance A"
  ) { xa =>
    val slug = s"xinst-${UUID.randomUUID().toString.take(8)}"
    val targetAssetId = UUID.randomUUID()

    for {
      setup <- (for {
        tid <- TenantRepo.create(slug, "Cross Instance Estate")
        uid <- sql"""insert into users (display_name, email, role, status, tenant_id)
                     values ('Instance Principal', ${s"p@$slug.test"}, 'principal', 'active', $tid)
                     returning id""".query[UUID].unique
      } yield (tid, uid)).transact(xa)
      (tenantA, userIdA) = setup
      principalA = Principal(userIdA, s"sub-$slug", s"p@$slug.test", "principal", None, tenantA)
      otherTenantPrincipal = Principal(
        UUID.randomUUID(),
        "sub-other",
        "other@test",
        "principal",
        None,
        Tenant.DefaultId
      )

      hubA <- RealtimeHub.create
      hubB <- RealtimeHub.create

      outcomes <- (
        CrossInstanceRealtimeBridge.resource(xa, hubA, 80.millis),
        CrossInstanceRealtimeBridge.resource(xa, hubB, 80.millis),
        hubA.subscribeAwait(64),
        hubB.subscribeAwait(64)
      ).tupled.use { case (_, _, streamA, streamB) =>
        for {
          seenOnA <- Ref[IO].of(Vector.empty[RtEvent])
          receivedOnB <- Deferred[IO, RtEvent]

          collectorA <- streamA
            .filter(ev => ev.subjectId.contains(targetAssetId))
            .evalMap(ev => seenOnA.update(_ :+ ev))
            .compile
            .drain
            .start

          collectorB <- streamB
            .filter(ev => ev.subjectId.contains(targetAssetId))
            .evalTap(ev => receivedOnB.complete(ev).void)
            .head
            .compile
            .drain
            .start

          // Commit outbox row on Instance A AND simulate Instance A's local Relay immediately publishing to hubA
          committedRow <- (for {
            eid <- EventRepo.emit(
              Envelope(
                eventType = "asset.created",
                actor = Actor.user(userIdA),
                subject = Subject("asset", targetAssetId),
                ownerId = userIdA,
                propertyId = None,
                payload = Json.obj("title" -> "Cross-Instance Patek".asJson),
                tenantId = tenantA
              )
            )
            rows <- EventRepo.allRowsSince(0L, 500)
          } yield rows.find(_.id == eid).get).transact(xa)

          firstLocalPub <- hubA.publishOnce(committedRow)

          // Instance B receives the event live via PostgreSQL NOTIFY kanzen_outbox + cursor scan
          evOnB <- receivedOnB.get.timeout(5.seconds)

          // Give Instance A's bridge plenty of time to also wake up on NOTIFY kanzen_outbox and attempt publishOnce
          _ <- IO.sleep(250.millis)
          _ <- collectorA.cancel
          _ <- collectorB.cancel
          allOnA <- seenOnA.get

          authzA <- Authz.forUser(principalA.userId, principalA.role, principalA.tenantId).transact(xa)
          authzOther <- Authz
            .forUser(otherTenantPrincipal.userId, otherTenantPrincipal.role, otherTenantPrincipal.tenantId)
            .transact(xa)
          visSameTenant <- RealtimeFilter.visible(evOnB, principalA, authzA, None, xa)
          visOtherTenant <- RealtimeFilter.visible(evOnB, otherTenantPrincipal, authzOther, None, xa)
        } yield (firstLocalPub, evOnB, allOnA, committedRow.seq, visSameTenant, visOtherTenant)
      }
    } yield {
      val (firstLocalPub, evOnB, allOnA, expectedSeq, visSameTenant, visOtherTenant) = outcomes
      expect(firstLocalPub) and
        expect.eql("asset.created", evOnB.eventType) and
        expect.eql(Some(targetAssetId), evOnB.subjectId) and
        expect.eql(expectedSeq, evOnB.seq) and
        expect.eql(Some(tenantA), evOnB.tenantId) and
        // Self-published seq was NOT duplicated on Instance A even after bridgeA scanned event_outbox
        expect.eql(1, allOnA.size) and
        expect(visSameTenant) and
        expect(!visOtherTenant)
    }
  }
}
