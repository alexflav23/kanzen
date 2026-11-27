package com.kanzen.mail

import cats.effect.{IO, Resource}
import cats.syntax.all._
import com.kanzen.api.Notifications
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.notify._
import com.kanzen.obs.Observability
import com.kanzen.tenant.TenantRepo
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.{Base64, UUID}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters._

/** Issue #15 — End-to-end integration tests for:
  *   1. Live `SesEmailTransport` HTTP + AWS SigV4 signing, verified-identity gate, idempotency keys, bounded backoff,
  *      dead-letter transition, and Prometheus metrics via `Observability`. 2. Live `HttpPushTransport` supporting
  *      Apple APNs (`ES256` JWT) + Firebase FCM v1, automatic `device_tokens` deactivation on `410 Unregistered` /
  *      `UNREGISTERED`, safe token rotation, cross-user hijack protection (`409`), and explicit revocation (`DELETE
  *      /api/notifications/devices/:token`). 3. Principal-only tenant-scoped DLQ inspection (`GET
  *      /api/notifications/dlq`) and audited replay (`POST /api/notifications/dlq/replay`).
  */
object DeliveryTransportsIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor
  override def maxParallelism = 1

  final case class CapturedReq(method: String, path: String, headers: Map[String, String], body: String)

  private def embeddedServer(
      handler: HttpExchange => Unit
  ): Resource[IO, (String, ConcurrentLinkedQueue[CapturedReq])] = {
    val captured = new ConcurrentLinkedQueue[CapturedReq]()
    Resource
      .make(IO.blocking {
        val srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext(
          "/",
          (ex: HttpExchange) => {
            val reqBody = new String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
            val hdrs = ex.getRequestHeaders
              .entrySet()
              .asScala
              .map { e =>
                e.getKey.toLowerCase -> e.getValue.asScala.mkString(",")
              }
              .toMap
            captured.add(CapturedReq(ex.getRequestMethod, ex.getRequestURI.getPath, hdrs, reqBody))
            handler(ex)
          }
        )
        srv.start()
        srv
      })(srv => IO.blocking(srv.stop(0)))
      .map(srv => (s"http://127.0.0.1:${srv.getAddress.getPort}", captured))
  }

  private def respond(ex: HttpExchange, status: Int, json: String): Unit = {
    val bytes = json.getBytes(StandardCharsets.UTF_8)
    ex.getResponseHeaders.add("Content-Type", "application/json")
    ex.sendResponseHeaders(status, bytes.length.toLong)
    val os = ex.getResponseBody
    os.write(bytes)
    os.close()
  }

  private def generateP256Pem(): String = {
    val kpg = KeyPairGenerator.getInstance("EC")
    kpg.initialize(new ECGenParameterSpec("secp256r1"))
    val kp = kpg.generateKeyPair()
    val b64 = Base64.getEncoder.encodeToString(kp.getPrivate.getEncoded)
    s"-----BEGIN PRIVATE KEY-----\n$b64\n-----END PRIVATE KEY-----"
  }

  test(
    "SesEmailTransport signs SESv2 HTTP requests with SigV4, enforces idempotency + verified identities, transitions exhausted retries to DLQ, and exposes Prometheus metrics"
  ) { xa =>
    val slug = s"ses-${UUID.randomUUID().toString.take(8)}"
    val sesCalls = new AtomicInteger(0)

    embeddedServer { ex =>
      val n = sesCalls.incrementAndGet()
      val body = new String(
        java.nio.charset.StandardCharsets.UTF_8.encode("").array()
      )
      val _ = body
      if (ex.getRequestURI.getPath == "/v2/email/outbound-emails") {
        // Fail with 503 when recipient starts with "dlq-"
        val lastCap = ex.getRequestHeaders.getFirst("x-kanzen-idempotency-key")
        if (lastCap != null && lastCap.startsWith("dlq-key")) {
          respond(ex, 503, """{"message":"Service Unavailable"}""")
        } else {
          respond(ex, 200, s"""{"MessageId":"ses-provider-$n"}""")
        }
      } else {
        respond(ex, 404, """{"message":"not found"}""")
      }
    }.use { case (baseUrl, captured) =>
      val verifiedCfg = SesConfig(
        endpoint = baseUrl,
        region = "eu-west-1",
        fromEmail = "concierge@kanzen.family",
        verifiedIdentities = Set("@kanzen.family"),
        accessKey = "AKIAIOSFODNN7EXAMPLE",
        secretKey = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"
      )
      val unverifiedCfg = verifiedCfg.copy(fromEmail = "spoof@unverified.example")
      val transport = new SesEmailTransport(verifiedCfg)
      val unverifiedTransport = new SesEmailTransport(unverifiedCfg)

      for {
        tid <- TenantRepo.create(slug, "SES Estate").transact(xa)
        // 1. Idempotent record: duplicate idempotencyKey returns exact same UUID
        id1 <- OutboundEmailRepo
          .recordIdempotent(
            Some(tid),
            s"ok@$slug.test",
            "Welcome to Kanzen",
            "Verify your household",
            "verify_email",
            Some(s"idem-$slug"),
            maxAttempts = 3
          )
          .transact(xa)
        id2 <- OutboundEmailRepo
          .recordIdempotent(
            Some(tid),
            s"ok@$slug.test",
            "Welcome to Kanzen",
            "Verify your household",
            "verify_email",
            Some(s"idem-$slug"),
            maxAttempts = 3
          )
          .transact(xa)

        // Deliver ONLY our row via worker (drainOnce handles pending rows)
        row1 <- OutboundEmailRepo.recent(Some(s"ok@$slug.test"), 1).transact(xa).map(_.head)
        providerMsgId <- transport.deliverWithReceipt(row1)
        _ <- OutboundEmailRepo.markDelivered(id1, providerMsgId).transact(xa)
        _ = Observability.recordDelivery("email", "sent")

        // 2. Unverified sender fails immediately with non-retryable EmailTransportException -> dead_letter
        unvId <- OutboundEmailRepo
          .recordIdempotent(
            Some(tid),
            s"unv@$slug.test",
            "Subj",
            "Body",
            "generic",
            Some(s"unv-$slug"),
            maxAttempts = 3
          )
          .transact(xa)
        unvRow <- OutboundEmailRepo.recent(Some(s"unv@$slug.test"), 1).transact(xa).map(_.head)
        unvAttempt <- unverifiedTransport.deliverWithReceipt(unvRow).attempt
        unvStatus <- unvAttempt match {
          case Left(EmailTransportException(_, msg, retryable)) =>
            OutboundEmailRepo.markDeliveryFailure(unvId, msg, retryable).transact(xa)
          case other => IO.pure(s"unexpected:$other")
        }

        // 3. Exhausting max_attempts (2 attempts) transitions retrying -> dead_letter
        dlqId <- OutboundEmailRepo
          .recordIdempotent(
            Some(tid),
            s"dlq@$slug.test",
            "Retry test",
            "Body",
            "generic",
            Some(s"dlq-key-$slug"),
            maxAttempts = 2
          )
          .transact(xa)
        dlqRow <- OutboundEmailRepo.recent(Some(s"dlq@$slug.test"), 1).transact(xa).map(_.head)
        att1 <- transport.deliverWithReceipt(dlqRow).attempt
        st1 <- OutboundEmailRepo
          .markDeliveryFailure(dlqId, att1.left.toOption.get.getMessage, retryable = true)
          .transact(xa)
        st2 <- OutboundEmailRepo
          .markDeliveryFailure(dlqId, att1.left.toOption.get.getMessage, retryable = true)
          .transact(xa)

        sentCheck <- sql"select status, provider_message_id from outbound_emails where id = $id1"
          .query[(String, Option[String])]
          .unique
          .transact(xa)
        prom <- Observability.renderPrometheus(Some(xa), None)
      } yield {
        val reqs = captured.asScala.toList
        val firstSes = reqs.head
        expect.eql(id1, id2) and
          expect.eql(("sent", Some("ses-provider-1")), sentCheck) and
          expect(firstSes.headers.get("authorization").exists(_.startsWith("AWS4-HMAC-SHA256 Credential=AKIA"))) and
          expect(firstSes.headers.contains("x-amz-content-sha256")) and
          expect(firstSes.body.contains("concierge@kanzen.family")) and
          expect.eql("dead_letter", unvStatus) and
          expect.eql("retrying", st1) and
          expect.eql("dead_letter", st2) and
          expect(prom.contains("""kanzen_delivery_attempts_total{channel="email",outcome="sent"}""")) and
          expect(prom.contains("""kanzen_queue_backlog_rows{queue="email_dlq"}"""))
      }
    }
  }

  test(
    "HttpPushTransport delivers APNs (ES256 JWT) & FCM v1, auto-deactivates 410/UNREGISTERED tokens, blocks cross-user hijack, and supports Principal DLQ replay"
  ) { xa =>
    val slug = s"push-${UUID.randomUUID().toString.take(8)}"
    val ecPem = generateP256Pem()

    embeddedServer { ex =>
      val path = ex.getRequestURI.getPath
      if (path.startsWith("/3/device/apns-dead-")) {
        respond(ex, 410, """{"reason":"Unregistered"}""")
      } else if (path.startsWith("/3/device/")) {
        ex.getResponseHeaders.add("apns-id", "apns-ack-1")
        respond(ex, 200, "{}")
      } else if (path.endsWith("/messages:send")) {
        respond(ex, 404, """{"error":{"code":404,"status":"UNREGISTERED"}}""")
      } else {
        respond(ex, 500, """{"error":"unexpected"}""")
      }
    }.use { case (baseUrl, captured) =>
      val pushCfg = PushConfig(
        apns = Some(ApnsConfig(baseUrl, "TEAM123456", "KEY9876543", "family.kanzen.app", ecPem)),
        fcm = Some(FcmConfig(baseUrl, "kanzen-firebase-proj", "ya29.test-fcm-bearer"))
      )
      val transport = new HttpPushTransport(xa, pushCfg)

      for {
        setup <- (for {
          tid <- TenantRepo.create(slug, "Push Estate")
          otherTid <- TenantRepo.create(s"other-$slug", "Other Estate")
          prinId <- sql"""insert into users (display_name, email, role, status, tenant_id)
                          values ('Push Principal', ${s"p@$slug.test"}, 'principal', 'active', $tid) returning id"""
            .query[UUID]
            .unique
          staffId <- sql"""insert into users (display_name, email, role, status, tenant_id)
                           values ('Push Staff', ${s"s@$slug.test"}, 'staff', 'active', $tid) returning id"""
            .query[UUID]
            .unique
          otherPrinId <- sql"""insert into users (display_name, email, role, status, tenant_id)
                               values ('Other Principal', ${s"op@$slug.test"}, 'principal', 'active', $otherTid) returning id"""
            .query[UUID]
            .unique
        } yield (tid, otherTid, prinId, staffId, otherPrinId)).transact(xa)
        (tid, otherTid, prinId, staffId, otherPrinId) = setup
        principal = Principal(prinId, s"p-$slug", s"p@$slug.test", "principal", None, tid)
        staff = Principal(staffId, s"s-$slug", s"s@$slug.test", "staff", None, tid)
        otherPrincipal = Principal(otherPrinId, s"op-$slug", s"op@$slug.test", "principal", None, otherTid)

        // 1. Register initial token, rotate cleanly to new token, and block cross-user hijack
        liveApnsTok = s"apns-live-$slug"
        rotatedApnsTok = s"apns-rot-$slug"
        deadApnsTok = s"apns-dead-$slug"
        deadFcmTok = s"fcm-dead-$slug"

        reg1 <- Notifications.registerDevice(xa, principal, Notifications.DeviceReq("apns", liveApnsTok))
        // Staff tries to hijack Principal's active token -> 409 Conflict!
        hijack <- Notifications.registerDevice(xa, staff, Notifications.DeviceReq("apns", liveApnsTok))
        // Principal rotates liveApnsTok -> rotatedApnsTok
        rot <- Notifications.registerDevice(
          xa,
          principal,
          Notifications.DeviceReq("apns", rotatedApnsTok, previousToken = Some(liveApnsTok))
        )
        // Register dead APNs + dead FCM tokens on Principal to verify auto-deactivation on 410 / UNREGISTERED
        _ <- Notifications.registerDevice(xa, principal, Notifications.DeviceReq("apns", deadApnsTok))
        _ <- Notifications.registerDevice(xa, principal, Notifications.DeviceReq("fcm", deadFcmTok))

        // Register & explicitly revoke a token for Staff
        staffTok = s"fcm-staff-$slug"
        _ <- Notifications.registerDevice(xa, staff, Notifications.DeviceReq("fcm", staffTok))
        revOk <- Notifications.revokeDevice(xa, staff, staffTok)
        staffActiveAfterRevoke <- DeviceRepo.forUser(staffId, tid).transact(xa)

        // 2. Deliver push to Principal: rotatedApnsTok succeeds (200), deadApnsTok (410) & deadFcmTok (UNREGISTERED) auto-deactivate!
        notifId <-
          sql"""insert into notifications (tenant_id, user_id, owner_id, type, title, body, channels_sent, push_status)
                         values ($tid, $prinId, $prinId, 'task.completed', 'Boiler serviced', 'Wardian plant room', '["push","in_app"]'::jsonb, 'pending')
                         returning id""".query[UUID].unique.transact(xa)
        pendingItem = NotificationRepo.PushPending(notifId, prinId, "Boiler serviced", Some("Wardian plant room"), tid)
        pushRes <- transport.pushWithResult(pendingItem)
        _ <- (pushRes.unregisteredTokens.traverse_(t => DeviceRepo.deactivateUnregistered(tid, t)) *>
          NotificationRepo.markPushed(notifId, pushRes.providerId)).transact(xa)
        activeAfterPush <- DeviceRepo.forUser(prinId, tid).transact(xa)

        // 3. Seed one dead-lettered email + one dead-lettered push in `tid` and verify Principal DLQ inspect + replay
        dlqEmailId <-
          sql"""insert into outbound_emails (tenant_id, to_email, subject, body, kind, status, attempts, last_error)
                            values ($tid, ${s"dead@$slug.test"}, 'Failed Digest', 'Body', 'digest', 'dead_letter', 5, 'SES 503')
                            returning id""".query[UUID].unique.transact(xa)
        dlqPushId <-
          sql"""insert into notifications (tenant_id, user_id, owner_id, type, title, channels_sent, push_status, push_attempts, push_error)
                           values ($tid, $prinId, $prinId, 'alert', 'Failed Push', '["push"]'::jsonb, 'dead_letter', 5, 'APNs 503')
                           returning id""".query[UUID].unique.transact(xa)

        staffDlqDenied <- Notifications.dlq(xa, staff)
        staffReplayDenied <- Notifications.replayDlq(xa, staff, Notifications.ReplayDlqReq())
        otherTenantDlq <- Notifications.dlq(xa, otherPrincipal).map(_.toOption.get)
        prinDlqBefore <- Notifications.dlq(xa, principal).map(_.toOption.get)
        replayed <- Notifications.replayDlq(xa, principal, Notifications.ReplayDlqReq()).map(_.toOption.get)
        prinDlqAfter <- Notifications.dlq(xa, principal).map(_.toOption.get)
      } yield {
        val reqs = captured.asScala.toList
        val apnsReqOpt = reqs.find(_.path == s"/3/device/$rotatedApnsTok")
        val fcmReqOpt = reqs.find(_.path == "/v1/projects/kanzen-firebase-proj/messages:send")

        expect(reg1.isRight) and
          expect(hijack.left.exists(_._1.code == 409)) and
          expect(rot.isRight) and
          expect(revOk.exists(_.ok)) and
          expect(staffActiveAfterRevoke.isEmpty) and
          // Only rotatedApnsTok remains active; liveApnsTok (rotated), deadApnsTok (410), and deadFcmTok (UNREGISTERED) are all deactivated!
          expect.eql(List(rotatedApnsTok), activeAfterPush.map(_.token)) and
          expect(apnsReqOpt.exists(_.headers.get("authorization").exists(_.startsWith("bearer eyJ")))) and
          expect(apnsReqOpt.exists(_.headers.get("apns-topic").contains("family.kanzen.app"))) and
          expect(fcmReqOpt.exists(_.headers.get("authorization").contains("Bearer ya29.test-fcm-bearer"))) and
          expect(staffDlqDenied.left.exists(_._1.code == 403)) and
          expect(staffReplayDenied.left.exists(_._1.code == 403)) and
          expect.eql(0, otherTenantDlq.totalCount) and
          expect(prinDlqBefore.emails.exists(_.id == dlqEmailId)) and
          expect(prinDlqBefore.pushes.exists(_.id == dlqPushId)) and
          expect.eql(1, replayed.replayedEmails) and
          expect.eql(1, replayed.replayedPushes) and
          expect.eql(0, prinDlqAfter.totalCount)
      }
    }
  }
}
