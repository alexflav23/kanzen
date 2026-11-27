package com.kanzen.workspace

import cats.effect.{IO, Ref}
import cats.syntax.all._
import com.kanzen.api.Workspace
import com.kanzen.auth.Principal
import com.kanzen.calendar.{CalendarSync, CalendarSyncQueueRepo, CalendarSyncWorker, WorkspaceCalendarMapRepo}
import com.kanzen.db.TestDb
import com.kanzen.inbox.{
  GmailSendQueueRepo,
  GmailSendWorker,
  GmailSender,
  HttpGmailFetch,
  HttpGmailSender,
  InboxIngestRepo
}
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.parser
import weaver.IOSuite

import java.net.{InetSocketAddress, URLDecoder}
import java.nio.charset.StandardCharsets
import java.security.{KeyPairGenerator, Signature}
import java.time.Instant
import java.util.{Base64, UUID}
import java.util.concurrent.atomic.AtomicInteger

/** Issue #12 — End-to-end integration suite verifying:
  *   1. `AES-256-GCM` credential encryption at rest (`WorkspaceCrypto` / `BackupCrypto`), tenant AAD binding, and zero
  *      plaintext key persistence. 2. Live RS256 service-account JWT assertion exchange (`HttpWorkspaceAuth`),
  *      signature verification, near-expiry token cache refresh, and credential-rotation cache invalidation. 3.
  *      Onboarding operational mailbox provisioning (`deliveries@`, `accounts@`, `house@`, `vendors@`, `concierge@`).
  *      4. Live `HttpGmailFetch` (history cursor + `404` fallback + HTML sanitization + idempotency) &
  *      `HttpGmailSender`. 5. Bounded exponential-backoff retries (`retrying` -> `dead_letter`) and operator retry
  *      (`POST /api/workspace/queues/retry`) across both `gmail_send_queue` and `calendar_sync_queue`.
  */
object WorkspaceLiveIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private val adminUserId = UUID.fromString("10000000-0000-0000-0000-000000000001")

  private def generateServiceAccountKeyJson(email: String, kid: String = "kid-1"): (String, java.security.PublicKey) = {
    val kpg = KeyPairGenerator.getInstance("RSA")
    kpg.initialize(2048)
    val kp = kpg.generateKeyPair()
    val pemBody =
      Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8)).encodeToString(kp.getPrivate.getEncoded)
    val pem = s"-----BEGIN PRIVATE KEY-----\n$pemBody\n-----END PRIVATE KEY-----\n"
    val json = io.circe.Json
      .obj(
        "type" -> io.circe.Json.fromString("service_account"),
        "client_email" -> io.circe.Json.fromString(email),
        "private_key_id" -> io.circe.Json.fromString(kid),
        "private_key" -> io.circe.Json.fromString(pem)
      )
      .noSpaces
    (json, kp.getPublic)
  }

  private def withHttpServer[A](handler: HttpExchange => Unit)(use: String => IO[A]): IO[A] =
    IO.blocking {
      val srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      srv.createContext("/", (ex: HttpExchange) => handler(ex))
      srv.start()
      srv
    }.bracket(srv => use(s"http://127.0.0.1:${srv.getAddress.getPort}"))(srv => IO.blocking(srv.stop(0)))

  private def respond(ex: HttpExchange, status: Int, body: String, retryAfter: Option[Int] = None): Unit = {
    val bytes = body.getBytes(StandardCharsets.UTF_8)
    ex.getResponseHeaders.set("Content-Type", "application/json")
    retryAfter.foreach(s => ex.getResponseHeaders.set("Retry-After", s.toString))
    ex.sendResponseHeaders(status, bytes.length.toLong)
    val os = ex.getResponseBody
    os.write(bytes)
    os.close()
  }

  test(
    "credentials are AES-256-GCM encrypted at rest, RS256 JWT assertion validates live, caches until near-expiry, and provisions 5 operational mailboxes"
  ) { xa =>
    val secret = "test-workspace-master-secret"
    val (saJson1, pubKey1) = generateServiceAccountKeyJson("kanzen-sa@estate.iam.gserviceaccount.com", "kid-v1")
    val (saJson2, pubKey2) = generateServiceAccountKeyJson("kanzen-sa@estate.iam.gserviceaccount.com", "kid-v2")
    val tokenHits = new AtomicInteger(0)
    @volatile var currentPubKey: java.security.PublicKey = pubKey1

    withHttpServer { ex =>
      val form = new String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
      val params = form
        .split('&')
        .flatMap { kv =>
          kv.split("=", 2) match {
            case Array(k, v) => Some(URLDecoder.decode(k, "UTF-8") -> URLDecoder.decode(v, "UTF-8"))
            case _ => None
          }
        }
        .toMap
      val grantOk = params.get("grant_type").contains("urn:ietf:params:oauth:grant-type:jwt-bearer")
      val assertion = params.getOrElse("assertion", "")
      val parts = assertion.split('.')
      val sigValid =
        if (parts.length == 3) {
          val sig = Signature.getInstance("SHA256withRSA")
          sig.initVerify(currentPubKey)
          sig.update(s"${parts(0)}.${parts(1)}".getBytes(StandardCharsets.UTF_8))
          sig.verify(Base64.getUrlDecoder.decode(parts(2)))
        } else false
      val claimsJson =
        if (parts.length == 3)
          new String(Base64.getUrlDecoder.decode(parts(1)), StandardCharsets.UTF_8)
        else "{}"
      val sub = parser.parse(claimsJson).toOption.flatMap(_.hcursor.get[String]("sub").toOption).getOrElse("")

      if (grantOk && sigValid && sub.nonEmpty) {
        val n = tokenHits.incrementAndGet()
        respond(ex, 200, s"""{"access_token":"live-tok-$n:$sub","expires_in":3600,"token_type":"Bearer"}""")
      } else {
        respond(ex, 401, """{"error":"invalid_grant","error_description":"JWT signature or grant invalid"}""")
      }
    } { baseUrl =>
      for {
        tid <- sql"insert into tenants (slug, name) values (${"ws-live-" + UUID.randomUUID()}, 'Estate Live') returning id"
          .query[UUID]
          .unique
          .transact(xa)
        nowRef <- Ref.of[IO, Instant](Instant.parse("2026-06-01T10:00:00Z"))
        wsAuth <- HttpWorkspaceAuth.create(
          xa = xa,
          tokenUriOverride = Some(s"$baseUrl/token"),
          cryptoSecret = secret,
          safetyMarginSeconds = 60L,
          allowDemoFallback = false,
          clock = nowRef.get
        )
        principal = Principal(adminUserId, "p-live", "principal@mayfair-office.co.uk", "principal", None, tid)

        // 1. Connect Workspace: encrypts credentials, provisions 5 mailboxes, runs live OAuth2 validation probe
        st1 <- Workspace
          .connect(
            xa,
            wsAuth,
            principal,
            Workspace.ConnectReq("mayfair-office.co.uk", "kanzen-sa@estate.iam.gserviceaccount.com", saJson1),
            cryptoSecret = secret
          )
          .map(_.toOption.get)

        rawStored <-
          sql"select encrypted_credentials, secrets_manager_ref from workspace_integrations where tenant_id = $tid"
            .query[(Option[String], String)]
            .unique
            .transact(xa)
        wrongTenantDecrypt = WorkspaceCrypto.decryptCredentials(rawStored._1.get, UUID.randomUUID(), secret)

        // 2. Request delegated token twice at t=0 -> second call hits cache (no extra HTTP call)
        tokA <- wsAuth.tokenFor(
          tid,
          "deliveries@mayfair-office.co.uk",
          List("https://www.googleapis.com/auth/gmail.readonly")
        )
        hitsAfterFirst = tokenHits.get()
        tokB <- wsAuth.tokenFor(
          tid,
          "deliveries@mayfair-office.co.uk",
          List("https://www.googleapis.com/auth/gmail.readonly")
        )
        hitsAfterCached = tokenHits.get()

        // 3. Advance clock into near-expiry safety window -> refreshes automatically
        _ <- nowRef.set(Instant.parse("2026-06-01T10:59:30Z"))
        tokC <- wsAuth.tokenFor(
          tid,
          "deliveries@mayfair-office.co.uk",
          List("https://www.googleapis.com/auth/gmail.readonly")
        )
        hitsAfterExpiry = tokenHits.get()

        // 4. Rotate credentials (key_version increments) -> cache invalidates immediately
        _ <- IO { currentPubKey = pubKey2 }
        st2 <- Workspace
          .connect(
            xa,
            wsAuth,
            principal,
            Workspace.ConnectReq("mayfair-office.co.uk", "kanzen-sa@estate.iam.gserviceaccount.com", saJson2),
            cryptoSecret = secret
          )
          .map(_.toOption.get)
        tokD <- wsAuth.tokenFor(
          tid,
          "deliveries@mayfair-office.co.uk",
          List("https://www.googleapis.com/auth/gmail.readonly")
        )
      } yield expect(st1.connected && st1.validated && st1.encryptedAtRest) and
        expect(
          st1.operationalMailboxes.toSet == Set(
            "deliveries@mayfair-office.co.uk",
            "accounts@mayfair-office.co.uk",
            "house@mayfair-office.co.uk",
            "vendors@mayfair-office.co.uk",
            "concierge@mayfair-office.co.uk"
          )
        ) and
        expect(rawStored._1.exists(enc => !enc.contains("PRIVATE KEY") && !enc.contains("kanzen-sa@"))) and
        expect(wrongTenantDecrypt.isLeft) and
        expect(tokA == tokB) and
        expect(hitsAfterCached == hitsAfterFirst) and
        expect(tokC != tokA && hitsAfterExpiry == hitsAfterCached + 1) and
        expect(st2.keyVersion.contains(2) && tokD != tokC)
    }
  }

  test("HttpGmailFetch & HttpGmailSender sync/send idempotently and sanitize HTML") { xa =>
    val b64Url = (s: String) => Base64.getUrlEncoder.withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8))
    val sendCount = new AtomicInteger(0)
    @volatile var expiredHistory = false

    withHttpServer { ex =>
      val path = ex.getRequestURI.getPath
      val query = Option(ex.getRequestURI.getRawQuery).getOrElse("")
      if (ex.getRequestMethod == "GET" && path == "/gmail/v1/users/me/history") {
        if (expiredHistory) respond(ex, 404, """{"error":{"message":"historyId expired"}}""")
        else respond(ex, 200, """{"history":[{"messagesAdded":[{"message":{"id":"gm-msg-1"}}]}],"historyId":"9002"}""")
      } else if (ex.getRequestMethod == "GET" && path == "/gmail/v1/users/me/messages") {
        respond(ex, 200, """{"messages":[{"id":"gm-msg-1"}],"historyId":"9001"}""")
      } else if (ex.getRequestMethod == "GET" && path == "/gmail/v1/users/me/messages/gm-msg-1") {
        val html = b64Url("""<p>Harrods hamper arriving</p><script>evil()</script>""")
        val plain = b64Url("Harrods hamper arriving tomorrow")
        respond(
          ex,
          200,
          s"""{
             |  "id":"gm-msg-1",
             |  "threadId":"gm-thr-1",
             |  "snippet":"Harrods hamper arriving",
             |  "payload":{
             |    "mimeType":"multipart/alternative",
             |    "headers":[
             |      {"name":"From","value":"Harrods Concierge <concierge@harrods.com>"},
             |      {"name":"Subject","value":"Hamper dispatch notice"},
             |      {"name":"Message-ID","value":"<msg-1@harrods.com>"}
             |    ],
             |    "parts":[
             |      {"mimeType":"text/plain","body":{"data":"$plain"}},
             |      {"mimeType":"text/html","body":{"data":"$html"}}
             |    ]
             |  }
             |}""".stripMargin
        )
      } else if (ex.getRequestMethod == "POST" && path == "/gmail/v1/users/me/messages/send") {
        val n = sendCount.incrementAndGet()
        respond(ex, 200, s"""{"id":"gm-out-$n","threadId":"gm-thr-1"}""")
      } else {
        respond(ex, 404, s"""{"error":{"message":"unexpected $path?$query"}}""")
      }
    } { baseUrl =>
      for {
        tid <- sql"insert into tenants (slug, name) values (${"gm-http-" + UUID.randomUUID()}, 'Gmail HTTP') returning id"
          .query[UUID]
          .unique
          .transact(xa)
        _ <- WorkspaceRepo
          .connect(tid, "estate.test", "sa@estate.test", s"dev:$tid", List("gmail"), adminUserId)
          .transact(xa)
        inboxId <- sql"""insert into mail_inboxes (tenant_id, owner_id, address, label, kind)
                         values ($tid, $adminUserId, 'deliveries@estate.test', 'Deliveries', 'shared')
                         returning id""".query[UUID].unique.transact(xa)
        wsAuth = new StubWorkspaceAuth(xa)
        fetcher = new HttpGmailFetch(xa, wsAuth, apiBaseUrl = baseUrl)
        sender = new HttpGmailSender(xa, wsAuth, apiBaseUrl = baseUrl)

        // Initial sync (messages list -> sets historyId 9001)
        batch1 <- fetcher.fetch(inboxId, "deliveries@estate.test")
        created1 <- batch1.traverse(e => InboxIngestRepo.ingestThread(inboxId, e).transact(xa)).map(_.flatten)
        // Incremental history sync (same message -> idempotent no-op)
        batch2 <- fetcher.fetch(inboxId, "deliveries@estate.test")
        created2 <- batch2.traverse(e => InboxIngestRepo.ingestThread(inboxId, e).transact(xa)).map(_.flatten)
        // Expired history 404 -> falls back cleanly to messages list
        _ <- IO { expiredHistory = true }
        batch3 <- fetcher.fetch(inboxId, "deliveries@estate.test")

        threadId = created1.head
        storedHtml <- sql"select body_html from email_messages where thread_id = $threadId and tenant_id = $tid"
          .query[Option[String]]
          .unique
          .transact(xa)

        // Outbound reply via HttpGmailSender: idempotent on repeat send
        outMsgId <- sql"""insert into email_messages
                            (tenant_id, owner_id, thread_id, direction, from_addr, to_addrs, subject, body_text, body_html)
                          values ($tid, $adminUserId, $threadId, 'outbound', 'deliveries@estate.test',
                                  'concierge@harrods.com', 'Re: Hamper dispatch notice', 'Thank you', '<p>Thank you</p>')
                          returning id""".query[UUID].unique.transact(xa)
        pid1 <- sender.send(tid, threadId, outMsgId)
        pid2 <- sender.send(tid, threadId, outMsgId) // already has provider_message_id -> idempotent!
      } yield expect(created1.size == 1) and
        expect(created2.isEmpty) and
        expect(batch3.size == 1) and
        expect(storedHtml.exists(h => h.contains("Harrods hamper") && !h.contains("<script"))) and
        expect(pid1 == "gm-out-1" && pid2 == "gm-out-1" && sendCount.get() == 1)
    }
  }

  test(
    "bounded exponential backoff transitions retrying -> dead_letter and operator retry recovers both Gmail & Calendar queues"
  ) { xa =>
    val t0 = Instant.parse("2026-07-01T12:00:00Z")
    @volatile var failUpstream = true

    val flakyGmail = new GmailSender {
      def send(tenantId: UUID, threadId: UUID, messageId: UUID): IO[String] =
        if (failUpstream) IO.raiseError(RetryableIntegrationError("gmail-send", Some(429), "Quota exceeded", Some(10L)))
        else IO.pure(s"recovered-gmail:$messageId")
    }
    val flakyCal = new CalendarSync {
      def push(tenantId: UUID, googleCalendarId: String, eventId: UUID, op: String): IO[String] =
        if (failUpstream)
          IO.raiseError(RetryableIntegrationError("calendar-push", Some(503), "Backend unavailable", None))
        else IO.pure(s"recovered-gcal:$eventId")
    }

    for {
      tid <- sql"insert into tenants (slug, name) values (${"q-retry-" + UUID.randomUUID()}, 'Queue Retry') returning id"
        .query[UUID]
        .unique
        .transact(xa)
      principal = Principal(adminUserId, "p-q", "p@retry.test", "principal", None, tid)
      _ <- WorkspaceRepo
        .connect(tid, "retry.test", "sa@retry.test", s"dev:$tid", List("gmail", "cal"), adminUserId)
        .transact(xa)
      _ <- WorkspaceCalendarMapRepo
        .connect(tid, "all", "cal@group.calendar.google.com", "two_way", adminUserId)
        .transact(xa)

      msgId = UUID.randomUUID()
      evId <- sql"""insert into calendar_event_refs (owner_id, tenant_id, title, start_on, category, source)
                      values ($adminUserId, $tid, 'Board call', current_date, 'booking', 'manual') returning id"""
        .query[UUID]
        .unique
        .transact(xa)
      _ <- sql"""insert into gmail_send_queue (tenant_id, thread_id, message_id, max_attempts, next_attempt_at)
                   values ($tid, ${UUID.randomUUID()}, $msgId, 3, $t0)""".update.run.transact(xa)
      _ <- sql"""insert into calendar_sync_queue (tenant_id, event_id, op, max_attempts, next_attempt_at)
                   values ($tid, $evId, 'create', 3, $t0)""".update.run.transact(xa)

      // Attempt 1 at t0 -> status = 'retrying', attempts = 1, next_attempt_at > t0
      _ <- GmailSendWorker.drainOnce(xa, flakyGmail, Some(t0), baseDelaySeconds = 5L)
      _ <- CalendarSyncWorker.drainOnce(xa, flakyCal, Some(t0), baseDelaySeconds = 5L)
      qAfter1 <- Workspace.queues(xa, principal).map(_.toOption.get)

      // Premature drain at t0 + 2s -> not yet eligible, attempts stay 1!
      pickedEarly <- GmailSendWorker.drainOnce(xa, flakyGmail, Some(t0.plusSeconds(2L)))
      // Attempt 2 at t0 + 15s -> still retrying, attempts = 2
      _ <- GmailSendWorker.drainOnce(xa, flakyGmail, Some(t0.plusSeconds(15L)), baseDelaySeconds = 5L)
      _ <- CalendarSyncWorker.drainOnce(xa, flakyCal, Some(t0.plusSeconds(15L)), baseDelaySeconds = 5L)
      // Attempt 3 at t0 + 60s -> reaches max_attempts (3) -> transitions to 'dead_letter'!
      _ <- GmailSendWorker.drainOnce(xa, flakyGmail, Some(t0.plusSeconds(60L)), baseDelaySeconds = 5L)
      _ <- CalendarSyncWorker.drainOnce(xa, flakyCal, Some(t0.plusSeconds(60L)), baseDelaySeconds = 5L)
      qDead <- Workspace.queues(xa, principal).map(_.toOption.get)

      // Upstream recovers; operator triggers POST /api/workspace/queues/retry
      _ <- IO { failUpstream = false }
      retried <- Workspace.retryQueues(xa, principal, Workspace.RetryQueueReq(Some("all"), None)).map(_.toOption.get)
      nowReal <- IO.realTimeInstant
      _ <- GmailSendWorker.drainOnce(xa, flakyGmail, Some(nowReal.plusSeconds(5L)))
      _ <- CalendarSyncWorker.drainOnce(xa, flakyCal, Some(nowReal.plusSeconds(5L)))
      qRecovered <- Workspace.queues(xa, principal).map(_.toOption.get)
    } yield expect(qAfter1.gmail.retrying == 1L && qAfter1.calendar.retrying == 1L) and
      expect(pickedEarly == 0) and
      expect(qDead.gmail.deadLetter == 1L && qDead.calendar.deadLetter == 1L) and
      expect(qDead.items.forall(i => i.status == "dead_letter" && i.attempts == 3 && i.lastError.isDefined)) and
      expect(retried.gmailRetried == 1 && retried.calendarRetried == 1) and
      expect(qRecovered.gmail.deadLetter == 0L && qRecovered.calendar.deadLetter == 0L && qRecovered.items.isEmpty)
  }
}
