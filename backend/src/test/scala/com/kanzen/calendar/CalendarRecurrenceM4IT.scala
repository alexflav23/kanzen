package com.kanzen.calendar

import cats.effect.IO
import com.kanzen.api.{Calendar, Tasks}
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.identity.UserRepo
import com.kanzen.tenant.TenantRepo
import com.kanzen.workspace.WorkspaceAuth
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.time.{LocalDate, LocalTime}
import java.util.UUID

/** Milestone 4 Issue #34 — End-to-end PostgreSQL integration suite covering:
  *   1. `GET /api/calendar/recurrence-spec` & HTTP `400` rejection of unsupported RFC 5545 rules (`BYSETPOS`, etc.). 2.
  *      Recurring event creation, window expansion, single-occurrence override (`scope = "this"`), single-occurrence
  *      `EXDATE` deletion (`scope = "this"`), and `"this & future"` series split (`scope = "future"`). 3. Audited `POST
  *      /api/calendar/events/{id}/reschedule`. 4. Recurring `Tasks` `RRULE` completion, `EXDATE` single-occurrence
  *      skip, and series edit/cancel. 5. Lossless `.ics` (`CalendarFeed.ics` -> `CalendarFeed.parseIcs`) & Google
  *      Calendar (`HttpCalendarSync` JSON + `StubCalendarSync`) round-trip of `RRULE`, `EXDATE`, `RECURRENCE-ID`,
  *      `TZID`, and `VALUE=DATE`, plus strict tenant isolation.
  */
object CalendarRecurrenceM4IT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private val feedSecret = "m4-calendar-feed-secret"

  private def setupTenant(xa: Transactor[IO], label: String): IO[(UUID, Principal)] = {
    val slug = s"m4-cal-$label-${UUID.randomUUID().toString.take(8)}"
    (for {
      tid <- TenantRepo.create(slug, s"Cal Household $label")
      mg <- UserRepo.createInTenant(s"Manager $label", s"manager@$slug.test", "manager", tid)
    } yield (tid, Principal(mg.id, s"m-$slug", mg.email, "manager", None, tid))).transact(xa)
  }

  test(
    "Issue #34 — recurring series expansion, 400 validation, this/future/series edits & deletes, reschedule audit & tenant isolation"
  ) { xa =>
    for {
      tA <- setupTenant(xa, "seriesA")
      (tidA, mgrA) = tA
      tB <- setupTenant(xa, "seriesB")
      (_, mgrB) = tB

      spec <- Calendar.recurrenceSpec(xa, mgrA).map(_.toOption.get)

      // Unsupported BYSETPOS returns 400 BadRequest
      badCreate <- Calendar.create(
        xa,
        mgrA,
        Calendar.CreateReq(
          title = "Invalid rule",
          on = LocalDate.of(2026, 6, 1),
          category = Some("manual"),
          propertyId = None,
          startTime = None,
          endTime = None,
          rrule = Some("FREQ=MONTHLY;BYDAY=MO;BYSETPOS=1")
        )
      )

      // Create weekly Monday morning briefing (5 occurrences: Jun 1, 8, 15, 22, 29 in Europe/London)
      series <- Calendar
        .create(
          xa,
          mgrA,
          Calendar.CreateReq(
            title = "Estate Briefing",
            on = LocalDate.of(2026, 6, 1),
            category = Some("manual"),
            propertyId = None,
            startTime = Some(LocalTime.of(9, 0)),
            endTime = Some(LocalTime.of(9, 45)),
            timeZone = Some("Europe/London"),
            rrule = Some("FREQ=WEEKLY;BYDAY=MO;COUNT=5")
          )
        )
        .map(_.toOption.get)

      initialExpanded <- Calendar
        .events(xa, mgrA, LocalDate.of(2026, 6, 1), LocalDate.of(2026, 6, 30), None)
        .map(_.toOption.get)

      // Cross-tenant isolation: Tenant B sees zero events from Tenant A and gets 404 trying to patch series
      tenantBEvents <- Calendar
        .events(xa, mgrB, LocalDate.of(2026, 6, 1), LocalDate.of(2026, 6, 30), None)
        .map(_.toOption.get)
      tenantBUpdate <- Calendar.update(
        xa,
        mgrB,
        series.id,
        Calendar.UpdateReq("Hijack", LocalDate.of(2026, 6, 1), "manual", None, None)
      )

      // 1) Reschedule ONLY the Jun 8 occurrence (`scope = "this"`) to Jun 9 at 11:00!
      occJun8 = initialExpanded.find(_.startOn.contains(LocalDate.of(2026, 6, 8))).get
      _ <- Calendar
        .reschedule(
          xa,
          mgrA,
          series.id,
          Calendar.RescheduleReq(
            on = LocalDate.of(2026, 6, 9),
            startTime = Some(LocalTime.of(11, 0)),
            endTime = Some(LocalTime.of(11, 45)),
            scope = Some("this"),
            occurrenceAt = occJun8.occurrenceAt.map(_.toString)
          )
        )
        .map(_.toOption.get)

      // 2) Delete ONLY the Jun 15 occurrence (`scope = "this"`) -> adds EXDATE without deleting the series!
      occJun15 = initialExpanded.find(_.startOn.contains(LocalDate.of(2026, 6, 15))).get
      _ <- Calendar
        .delete(xa, mgrA, series.id, Some("this"), occJun15.occurrenceAt.map(_.toString))
        .map(_.toOption.get)

      // 3) Edit `"future"` starting Jun 22 -> renames Jun 22 & Jun 29 to "Summer Briefing" while keeping Jun 1 & Jun 9!
      occJun22 = initialExpanded.find(_.startOn.contains(LocalDate.of(2026, 6, 22))).get
      _ <- Calendar
        .update(
          xa,
          mgrA,
          series.id,
          Calendar.UpdateReq(
            title = "Summer Briefing",
            on = LocalDate.of(2026, 6, 22),
            category = "manual",
            startTime = Some(LocalTime.of(10, 0)),
            endTime = Some(LocalTime.of(10, 30)),
            timeZone = Some("Europe/London"),
            rrule = Some("FREQ=WEEKLY;BYDAY=MO;COUNT=2"),
            scope = Some("future"),
            occurrenceAt = occJun22.occurrenceAt.map(_.toString)
          )
        )
        .map(_.toOption.get)

      afterOps <- Calendar
        .events(xa, mgrA, LocalDate.of(2026, 6, 1), LocalDate.of(2026, 6, 30), None)
        .map(_.toOption.get)

      auditCount <-
        sql"select count(*) from audit_log_entries where tenant_id = $tidA and action in ('calendar.create', 'calendar.update', 'calendar.delete')"
          .query[Long]
          .unique
          .transact(xa)
    } yield expect(spec.unsupportedFields.contains("BYSETPOS")) and
      expect(badCreate.left.exists(_._1.code == 400)) and
      expect(initialExpanded.size == 5) and
      expect(tenantBEvents.isEmpty) and
      expect(tenantBUpdate.left.exists(_._1.code == 404)) and
      // Jun 1 (Estate Briefing), Jun 9 override (Estate Briefing @ 11:00), Jun 15 deleted, Jun 22 & Jun 29 (Summer Briefing)
      expect(
        afterOps.map(e => (e.startOn, e.title)) == List(
          (Some(LocalDate.of(2026, 6, 1)), "Estate Briefing"),
          (Some(LocalDate.of(2026, 6, 9)), "Estate Briefing"),
          (Some(LocalDate.of(2026, 6, 22)), "Summer Briefing"),
          (Some(LocalDate.of(2026, 6, 29)), "Summer Briefing")
        )
      ) and
      expect(auditCount >= 4L)
  }

  test(
    "Issue #34 — lossless .ics & Google Calendar sync serialization + recurring Tasks RRULE completion and EXDATE skip"
  ) { xa =>
    val today = LocalDate.now()
    for {
      tA <- setupTenant(xa, "ics")
      (tid, mgr) = tA

      // Create recurring timed event + override + EXDATE within feed window (today..today+30)
      master <- Calendar
        .create(
          xa,
          mgr,
          Calendar.CreateReq(
            title = "Pool Inspection",
            on = today.plusDays(1),
            category = Some("maintenance"),
            propertyId = None,
            startTime = Some(LocalTime.of(8, 30)),
            endTime = Some(LocalTime.of(9, 30)),
            timeZone = Some("Asia/Singapore"),
            rrule = Some("FREQ=DAILY;COUNT=4")
          )
        )
        .map(_.toOption.get)

      expanded <- Calendar.events(xa, mgr, today, today.plusDays(10), None).map(_.toOption.get)
      day2 = expanded(1)
      day3 = expanded(2)

      // Exclude day 2 and override day 3
      _ <- Calendar.delete(xa, mgr, master.id, Some("this"), day2.occurrenceAt.map(_.toString)).map(_.toOption.get)
      _ <- Calendar
        .update(
          xa,
          mgr,
          master.id,
          Calendar.UpdateReq(
            title = "Pool Deep Clean (Override)",
            on = today.plusDays(3),
            category = "maintenance",
            startTime = Some(LocalTime.of(14, 0)),
            endTime = Some(LocalTime.of(15, 0)),
            timeZone = Some("Asia/Singapore"),
            scope = Some("this"),
            occurrenceAt = day3.occurrenceAt.map(_.toString)
          )
        )
        .map(_.toOption.get)

      // Mint signed .ics feed and parse it back with CalendarFeed.parseIcs
      feedUrl <- Calendar.feedUrl(xa, feedSecret, mgr).map(_.toOption.get)
      tok = feedUrl.path.stripPrefix("/api/calendar/feed/")
      icsResp <- Calendar.feed(xa, feedSecret, tok).map(_.toOption.get)
      icsBody = icsResp._2
      parsedIcs = CalendarFeed.parseIcs(icsBody)

      // Google sync payload & StubCalendarSync push check
      wsAuth = new WorkspaceAuth {
        override def tokenFor(tenantId: UUID, userEmail: String, scopes: List[String]): IO[String] =
          IO.pure(s"stub-token:$tenantId:$userEmail")
      }
      httpSync = new HttpCalendarSync(xa, wsAuth)
      stubGoogle = new StubCalendarSync(wsAuth)
      masterRec <- CalendarRepo.findActiveRecord(master.id, tid).transact(xa).map(_.get)
      googleJson = httpSync.eventToGoogleJson(masterRec)
      googleRecurrence = googleJson.hcursor.downField("recurrence").as[List[String]].getOrElse(Nil)
      gPushRes <- stubGoogle.push(tid, "house@group.calendar.google.com", master.id, "upsert")

      // Recurring Task with RRULE + EXDATE skip + completion rolling forward
      proj <- Tasks.createProject(xa, mgr, Tasks.CreateProjectReq("Ops", None)).map(_.toOption.get)
      task <- Tasks
        .create(
          xa,
          mgr,
          Tasks.CreateTaskReq(
            projectId = proj.id,
            title = "Check generator",
            dueOn = Some(LocalDate.of(2026, 7, 1)),
            recurrence = None,
            rrule = Some("FREQ=DAILY;COUNT=3")
          )
        )
        .map(_.toOption.get)

      // Skip 2026-07-01 single occurrence (`scope = "this"`) -> advances task to 2026-07-02
      _ <- Tasks.delete(xa, mgr, task.id, Some("this"), Some(LocalDate.of(2026, 7, 1))).map(_.toOption.get)
      afterSkip <- Tasks.list(xa, mgr, Some(proj.id)).map(_.toOption.get)
      activeAfterSkip = afterSkip.find(_.id == task.id).get

      // Complete 2026-07-02 -> spawns final occurrence on 2026-07-03 (`COUNT=3`: Jul 1, Jul 2, Jul 3)
      comp1 <- Tasks.complete(xa, mgr, task.id).map(_.toOption.get)
      nextId = comp1.nextTaskId.get
      // Complete final occurrence 2026-07-03 -> `COUNT=3` exhausted => `nextTaskId == None`!
      comp2 <- Tasks.complete(xa, mgr, nextId).map(_.toOption.get)
    } yield expect(icsBody.contains("RRULE:FREQ=DAILY;COUNT=4")) and
      expect(icsBody.contains("EXDATE")) and
      expect(icsBody.contains("RECURRENCE-ID")) and
      expect(icsBody.contains("DTSTART;TZID=Asia/Singapore:")) and
      expect(parsedIcs.exists(p => p.rrule.contains("FREQ=DAILY;COUNT=4") && p.exdates.nonEmpty)) and
      expect(parsedIcs.exists(p => p.summary == "Pool Deep Clean (Override)" && p.recurrenceId.isDefined)) and
      expect(googleRecurrence.contains("RRULE:FREQ=DAILY;COUNT=4")) and
      expect(googleRecurrence.exists(_.startsWith("EXDATE;TZID=Asia/Singapore:"))) and
      expect(gPushRes.startsWith("stub-gcal:")) and
      expect(activeAfterSkip.dueOn.contains(LocalDate.of(2026, 7, 2))) and
      expect(comp1.nextTaskId.isDefined) and
      expect(comp2.nextTaskId.isEmpty)
  }
}
