package com.kanzen.calendar

import cats.effect.IO
import com.kanzen.api.Calendar
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.workspace.{StubWorkspaceAuth, WorkspaceRepo}
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.parser
import weaver.IOSuite

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.{Instant, LocalDate, LocalTime}
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Issue #12 — Bidirectional Google Calendar sync, cursor/watch renewal, deterministic `412` etag conflict resolution,
  * and `Europe/London` (GMT/BST DST) vs `Asia/Singapore` (`UTC+8`, no DST) timezone proofs.
  */
object CalendarBidirectionalIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private val adminUserId = UUID.fromString("10000000-0000-0000-0000-000000000001")

  private def withHttpServer[A](handler: HttpExchange => Unit)(use: String => IO[A]): IO[A] =
    IO.blocking {
      val srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      srv.createContext("/", (ex: HttpExchange) => handler(ex))
      srv.start()
      srv
    }.bracket(srv => use(s"http://127.0.0.1:${srv.getAddress.getPort}"))(srv => IO.blocking(srv.stop(0)))

  private def respond(ex: HttpExchange, status: Int, body: String): Unit = {
    val bytes = body.getBytes(StandardCharsets.UTF_8)
    ex.getResponseHeaders.set("Content-Type", "application/json")
    ex.sendResponseHeaders(status, bytes.length.toLong)
    val os = ex.getResponseBody
    os.write(bytes)
    os.close()
  }

  pureTest(
    "Europe/London shifts between +00:00 (GMT) and +01:00 (BST) while Asia/Singapore stays fixed at +08:00 year-round"
  ) {
    val winterDate = LocalDate.of(2026, 1, 15)
    val summerDate = LocalDate.of(2026, 7, 15)
    val bstGapDate = LocalDate.of(2026, 3, 29) // UK clocks spring forward 01:00 -> 02:00

    val (ukWinterStart, _) =
      CalendarTimezone.toGoogleStartEnd(
        winterDate,
        Some(LocalTime.of(9, 30)),
        Some(LocalTime.of(10, 30)),
        "Europe/London"
      )
    val (ukSummerStart, _) =
      CalendarTimezone.toGoogleStartEnd(
        summerDate,
        Some(LocalTime.of(9, 30)),
        Some(LocalTime.of(10, 30)),
        "Europe/London"
      )
    val (ukGapStart, _) =
      CalendarTimezone.toGoogleStartEnd(
        bstGapDate,
        Some(LocalTime.of(1, 30)),
        Some(LocalTime.of(2, 30)),
        "Europe/London"
      )

    val (sgWinterStart, _) =
      CalendarTimezone.toGoogleStartEnd(
        winterDate,
        Some(LocalTime.of(9, 30)),
        Some(LocalTime.of(10, 30)),
        "Asia/Singapore"
      )
    val (sgSummerStart, _) =
      CalendarTimezone.toGoogleStartEnd(
        summerDate,
        Some(LocalTime.of(9, 30)),
        Some(LocalTime.of(10, 30)),
        "Asia/Singapore"
      )

    val ukW = ukWinterStart.hcursor.get[String]("dateTime").toOption.getOrElse("")
    val ukS = ukSummerStart.hcursor.get[String]("dateTime").toOption.getOrElse("")
    val ukGap = ukGapStart.hcursor.get[String]("dateTime").toOption.getOrElse("")
    val sgW = sgWinterStart.hcursor.get[String]("dateTime").toOption.getOrElse("")
    val sgS = sgSummerStart.hcursor.get[String]("dateTime").toOption.getOrElse("")

    // Round-trip a UTC timestamp back into Europe/London (BST) vs Asia/Singapore
    val gStart = parser.parse("""{"dateTime":"2026-07-15T08:30:00Z","timeZone":"Europe/London"}""").toOption.get
    val gEnd = parser.parse("""{"dateTime":"2026-07-15T09:30:00Z","timeZone":"Europe/London"}""").toOption.get
    val parsedUk = CalendarTimezone.fromGoogleStartEnd(gStart.hcursor, gEnd.hcursor)

    val gStartSg = parser.parse("""{"dateTime":"2026-07-15T08:30:00Z","timeZone":"Asia/Singapore"}""").toOption.get
    val gEndSg = parser.parse("""{"dateTime":"2026-07-15T09:30:00Z","timeZone":"Asia/Singapore"}""").toOption.get
    val parsedSg = CalendarTimezone.fromGoogleStartEnd(gStartSg.hcursor, gEndSg.hcursor)

    expect(ukW == "2026-01-15T09:30:00Z") and
      expect(ukS == "2026-07-15T09:30:00+01:00") and
      expect(ukGap == "2026-03-29T02:30:00+01:00") and
      expect(sgW == "2026-01-15T09:30:00+08:00") and
      expect(sgS == "2026-07-15T09:30:00+08:00") and
      expect(
        parsedUk.contains((summerDate, Some(LocalTime.of(9, 30)), Some(LocalTime.of(10, 30)), "Europe/London"))
      ) and
      expect(parsedSg.contains((summerDate, Some(LocalTime.of(16, 30)), Some(LocalTime.of(17, 30)), "Asia/Singapore")))
  }

  test(
    "bidirectional Calendar sync: push + etag 412 conflict resolution + incremental syncToken pull (with 410 recovery) + watch renewal"
  ) { xa =>
    val watchCalls = new AtomicInteger(0)
    @volatile var trigger412Once = true
    @volatile var remoteUpdatedIso = "2099-01-01T00:00:00Z" // Remote newer than local on conflict

    withHttpServer { ex =>
      val method = ex.getRequestMethod
      val path = ex.getRequestURI.getPath
      val query = Option(ex.getRequestURI.getRawQuery).getOrElse("")

      if (method == "POST" && path.endsWith("/events/watch")) {
        val n = watchCalls.incrementAndGet()
        val expMs = Instant.parse("2026-08-15T00:00:00Z").toEpochMilli
        respond(ex, 200, s"""{"id":"watch-chan-$n","resourceId":"res-$n","expiration":"$expMs"}""")
      } else if (method == "POST" && path.endsWith("/events")) {
        respond(ex, 200, """{"id":"gcal-ev-1","etag":"\"etag-v1\"","updated":"2026-06-01T10:00:00Z"}""")
      } else if (method == "PUT" && path.endsWith("/events/gcal-ev-1")) {
        if (trigger412Once) {
          trigger412Once = false
          respond(ex, 412, """{"error":{"message":"Precondition Failed"}}""")
        } else {
          respond(ex, 200, """{"id":"gcal-ev-1","etag":"\"etag-v3\"","updated":"2026-06-01T12:00:00Z"}""")
        }
      } else if (method == "GET" && path.endsWith("/events/gcal-ev-1")) {
        respond(
          ex,
          200,
          s"""{
               |  "id":"gcal-ev-1",
               |  "etag":"\\"etag-v2\\"",
               |  "summary":"Remote Principal Override",
               |  "updated":"$remoteUpdatedIso",
               |  "start":{"dateTime":"2026-07-20T16:00:00+08:00","timeZone":"Asia/Singapore"},
               |  "end":{"dateTime":"2026-07-20T17:00:00+08:00","timeZone":"Asia/Singapore"}
               |}""".stripMargin
        )
      } else if (method == "GET" && path.endsWith("/events") && query.contains("syncToken=stale-tok")) {
        respond(ex, 410, """{"error":{"message":"Sync token is no longer valid"}}""")
      } else if (method == "GET" && path.endsWith("/events") && query.contains("syncToken=sync-tok-1")) {
        respond(
          ex,
          200,
          """{
              |  "items":[{"id":"gcal-pulled-sg","status":"cancelled"}],
              |  "nextSyncToken":"sync-tok-2"
              |}""".stripMargin
        )
      } else if (method == "GET" && path.endsWith("/events")) {
        respond(
          ex,
          200,
          """{
              |  "timeZone":"Asia/Singapore",
              |  "items":[
              |    {
              |      "id":"gcal-pulled-sg",
              |      "status":"confirmed",
              |      "etag":"\"etag-p1\"",
              |      "summary":"Sentosa Yacht Inspection",
              |      "updated":"2026-06-02T08:00:00Z",
              |      "start":{"dateTime":"2026-08-10T10:00:00+08:00","timeZone":"Asia/Singapore"},
              |      "end":{"dateTime":"2026-08-10T11:30:00+08:00","timeZone":"Asia/Singapore"}
              |    }
              |  ],
              |  "nextSyncToken":"sync-tok-1"
              |}""".stripMargin
        )
      } else {
        respond(ex, 404, """{"error":{"message":"not found"}}""")
      }
    } { baseUrl =>
      for {
        tid <- sql"insert into tenants (slug, name) values (${"cal-bi-" + UUID.randomUUID()}, 'BiCal') returning id"
          .query[UUID]
          .unique
          .transact(xa)
        sgPropId <- sql"""insert into properties (owner_id, tenant_id, name, jurisdiction, default_currency, status)
                            values ($adminUserId, $tid, 'Sentosa Villa', 'sg', 'SGD', 'active') returning id"""
          .query[UUID]
          .unique
          .transact(xa)
        _ <- WorkspaceRepo
          .connect(tid, "bical.test", "sa@bical.test", s"dev:$tid", List("cal"), adminUserId)
          .transact(xa)
        _ <- WorkspaceCalendarMapRepo
          .connect(tid, "all", "family@group.calendar.google.com", "two_way", adminUserId)
          .transact(xa)
        principal = Principal(adminUserId, "p-cal", "p@bical.test", "principal", None, tid)
        sync = new HttpCalendarSync(xa, new StubWorkspaceAuth(xa), apiBaseUrl = baseUrl)

        // 1. Create event on Singapore property -> automatically defaults timezone to Asia/Singapore
        created <- Calendar
          .create(
            xa,
            principal,
            Calendar.CreateReq(
              "Pool Contractor",
              LocalDate.of(2026, 7, 20),
              Some("maintenance"),
              Some(sgPropId),
              Some(LocalTime.of(9, 0)),
              Some(LocalTime.of(10, 0)),
              None
            )
          )
          .map(_.toOption.get)

        // 2. Push create -> persists gcal-ev-1 + etag-v1
        gid1 <- sync.push(tid, "family@group.calendar.google.com", created.id, "create")
        // 3. Push update hitting 412 where remote is newer (2099) -> remote wins & updates local title + slot!
        _ <- sync.push(tid, "family@group.calendar.google.com", created.id, "update")
        afterConflict <- CalendarRepo.findRecord(created.id, tid).transact(xa)

        // 4. Incremental pull starting from expired stale-tok -> 410 auto-recovers to full sync -> sync-tok-1
        _ <- WorkspaceCalendarMapRepo.updateSyncToken(tid, "all", Some("stale-tok")).transact(xa)
        pull1 <- sync.pull(tid)
        pulledRec <- CalendarRepo.findByGoogleEventId("gcal-pulled-sg", tid).transact(xa)

        // 5. Incremental pull using sync-tok-1 -> receives cancelled status -> soft-deletes local event!
        pull2 <- sync.pull(tid)
        afterCancel <- CalendarRepo.findByGoogleEventId("gcal-pulled-sg", tid).transact(xa)

        // 6. Watch renewal: first call creates watch; second call while fresh (>24h remaining) reuses it!
        now = Instant.parse("2026-08-10T00:00:00Z")
        w1 <- sync.ensureWatch(tid, "https://api.kanzen.family/webhooks/gcal", "all", now)
        w2 <- sync.ensureWatch(tid, "https://api.kanzen.family/webhooks/gcal", "all", now)
      } yield expect(created.timezone == "Asia/Singapore") and
        expect(gid1 == "gcal-ev-1") and
        expect(
          afterConflict.exists(r => r.title == "Remote Principal Override" && r.startTime.contains(LocalTime.of(16, 0)))
        ) and
        expect(pull1.upserted == 1 && pull1.nextSyncToken.contains("sync-tok-1")) and
        expect(
          pulledRec.exists(r =>
            r.title == "Sentosa Yacht Inspection" && r.timezone == "Asia/Singapore" && r.deletedAt.isEmpty
          )
        ) and
        expect(pull2.deleted == 1 && pull2.nextSyncToken.contains("sync-tok-2")) and
        expect(afterCancel.exists(_.deletedAt.isDefined)) and
        expect(w1.exists(_.renewed) && w2.exists(!_.renewed) && watchCalls.get() == 1)
    }
  }
}
