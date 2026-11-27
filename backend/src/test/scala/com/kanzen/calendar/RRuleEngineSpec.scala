package com.kanzen.calendar

import weaver.SimpleIOSuite

import java.time.{Instant, LocalDate, LocalTime, ZoneOffset}
import java.util.UUID

/** Issue #34 — Unit specification for RFC 5545 `RRuleEngine`:
  *   - `FREQ=DAILY|WEEKLY|MONTHLY|YEARLY`, `INTERVAL`, `BYDAY` (`MO,WE,FR`, `1MO`, `-1FR`), `BYMONTHDAY`, `BYMONTH`,
  *     `COUNT`, `UNTIL`, and `EXDATE` exclusions.
  *   - Explicit HTTP `400`-mapped rejection of unsupported RFC 5545 parts (`BYSETPOS`, `BYYEARDAY`, `BYWEEKNO`,
  *     `BYHOUR`, `BYMINUTE`, `BYSECOND`).
  *   - Feb 29 leap-day strict behavior (`BYMONTH=2;BYMONTHDAY=29` vs `BYMONTH=2;BYMONTHDAY=-1`).
  *   - IANA timezone (`Europe/London`, `Asia/Singapore`) DST spring-forward gap & autumn-fallback overlap semantics.
  *   - Pure `LocalDate` `allDay = true` non-shifting semantics across timezones.
  */
object RRuleEngineSpec extends SimpleIOSuite {

  private val london = "Europe/London"
  private val singapore = "Asia/Singapore"

  private def expand(
      rawRRule: String,
      startOn: LocalDate,
      startTime: Option[LocalTime],
      endTime: Option[LocalTime],
      allDay: Boolean,
      tz: String,
      exdates: List[String],
      windowFrom: LocalDate,
      windowTo: LocalDate
  ): List[RRuleEngine.ExpandedOccurrence] =
    RRuleEngine.expandEventSeries(
      masterId = UUID.randomUUID(),
      title = "Spec Series",
      masterStartOn = startOn,
      masterStartTime = startTime,
      masterEndTime = endTime,
      allDay = allDay,
      timeZone = tz,
      category = "manual",
      rawRRule = rawRRule,
      exdates = exdates,
      overrides = Nil,
      windowFrom = windowFrom,
      windowTo = windowTo
    )

  pureTest("rejects unsupported RFC 5545 parts (BYSETPOS, BYYEARDAY, BYWEEKNO, BYHOUR, BYMINUTE, BYSECOND)") {
    val badRules = List(
      "FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-1",
      "FREQ=YEARLY;BYYEARDAY=100",
      "FREQ=YEARLY;BYWEEKNO=20",
      "FREQ=DAILY;BYHOUR=9",
      "FREQ=DAILY;BYMINUTE=30",
      "FREQ=DAILY;BYSECOND=0",
      "FREQ=HOURLY;INTERVAL=2"
    )
    expect(badRules.forall(r => RRuleEngine.parse(r).isLeft))
  }

  pureTest("expands WEEKLY BYDAY, MONTHLY ordinal BYDAY (1MO, -1FR), COUNT, UNTIL, and EXDATE exclusions") {
    val weeklyDates = expand(
      rawRRule = "FREQ=WEEKLY;INTERVAL=1;BYDAY=MO,WE,FR;COUNT=5",
      startOn = LocalDate.of(2026, 6, 1), // Monday
      startTime = Some(LocalTime.of(10, 0)),
      endTime = Some(LocalTime.of(11, 0)),
      allDay = false,
      tz = london,
      exdates = List("2026-06-03"), // exclude Wednesday
      windowFrom = LocalDate.of(2026, 6, 1),
      windowTo = LocalDate.of(2026, 6, 30)
    ).map(_.startOn)

    val monthlyDates = expand(
      rawRRule = "FREQ=MONTHLY;BYDAY=1MO,-1FR;UNTIL=20260731T235959Z",
      startOn = LocalDate.of(2026, 6, 1),
      startTime = Some(LocalTime.of(14, 0)),
      endTime = None,
      allDay = false,
      tz = london,
      exdates = Nil,
      windowFrom = LocalDate.of(2026, 6, 1),
      windowTo = LocalDate.of(2026, 8, 31)
    ).map(_.startOn)

    // 5 generated occurrences (Jun 1, 3, 5, 8, 10) minus excluded Jun 3 => 4 occurrences
    expect(
      weeklyDates == List(
        LocalDate.of(2026, 6, 1),
        LocalDate.of(2026, 6, 5),
        LocalDate.of(2026, 6, 8),
        LocalDate.of(2026, 6, 10)
      )
    ) and
      // June 2026: 1st Mon = Jun 1, last Fri = Jun 26; July 2026: 1st Mon = Jul 6, last Fri = Jul 31
      expect(
        monthlyDates == List(
          LocalDate.of(2026, 6, 1),
          LocalDate.of(2026, 6, 26),
          LocalDate.of(2026, 7, 6),
          LocalDate.of(2026, 7, 31)
        )
      )
  }

  pureTest("leap-day recurrence: strict Feb 29 skips non-leap years, while BYMONTH=2;BYMONTHDAY=-1 hits Feb 28/29") {
    val strictLeap = expand(
      rawRRule = "FREQ=YEARLY;BYMONTH=2;BYMONTHDAY=29",
      startOn = LocalDate.of(2024, 2, 29),
      startTime = None,
      endTime = None,
      allDay = true,
      tz = london,
      exdates = Nil,
      windowFrom = LocalDate.of(2024, 1, 1),
      windowTo = LocalDate.of(2028, 12, 31)
    ).map(_.startOn)

    val lastDayFeb = expand(
      rawRRule = "FREQ=YEARLY;BYMONTH=2;BYMONTHDAY=-1",
      startOn = LocalDate.of(2024, 2, 29),
      startTime = None,
      endTime = None,
      allDay = true,
      tz = london,
      exdates = Nil,
      windowFrom = LocalDate.of(2024, 1, 1),
      windowTo = LocalDate.of(2028, 12, 31)
    ).map(_.startOn)

    expect(strictLeap == List(LocalDate.of(2024, 2, 29), LocalDate.of(2028, 2, 29))) and
      expect(
        lastDayFeb == List(
          LocalDate.of(2024, 2, 29),
          LocalDate.of(2025, 2, 28),
          LocalDate.of(2026, 2, 28),
          LocalDate.of(2027, 2, 28),
          LocalDate.of(2028, 2, 29)
        )
      )
  }

  pureTest("Europe/London DST spring-forward gap (2026-03-29) and autumn-fallback overlap (2026-10-25)") {
    // UK clocks spring forward on 2026-03-29 at 01:00 GMT -> 02:00 BST: 01:30 local does not exist on Mar 29!
    val springGap = expand(
      rawRRule = "FREQ=DAILY;COUNT=3",
      startOn = LocalDate.of(2026, 3, 28),
      startTime = Some(LocalTime.of(1, 30)),
      endTime = Some(LocalTime.of(2, 0)),
      allDay = false,
      tz = london,
      exdates = Nil,
      windowFrom = LocalDate.of(2026, 3, 28),
      windowTo = LocalDate.of(2026, 3, 30)
    )

    // 09:00 Europe/London stays 09:00 local wall-clock before and after BST transition (09:00Z -> 08:00Z)
    val morningNine = expand(
      rawRRule = "FREQ=DAILY;COUNT=3",
      startOn = LocalDate.of(2026, 3, 28),
      startTime = Some(LocalTime.of(9, 0)),
      endTime = Some(LocalTime.of(10, 0)),
      allDay = false,
      tz = london,
      exdates = Nil,
      windowFrom = LocalDate.of(2026, 3, 28),
      windowTo = LocalDate.of(2026, 3, 30)
    )

    // UK clocks fall back on 2026-10-25 at 02:00 BST -> 01:00 GMT: 01:30 occurs twice; picks earlier (BST +01:00 = 00:30Z) once
    val autumnOverlap = expand(
      rawRRule = "FREQ=DAILY;COUNT=3",
      startOn = LocalDate.of(2026, 10, 24),
      startTime = Some(LocalTime.of(1, 30)),
      endTime = Some(LocalTime.of(2, 0)),
      allDay = false,
      tz = london,
      exdates = Nil,
      windowFrom = LocalDate.of(2026, 10, 24),
      windowTo = LocalDate.of(2026, 10, 26)
    )

    expect(springGap.map(_.wasDstGapAdjusted) == List(false, true, false)) and
      expect(
        springGap.flatMap(_.startTime) == List(LocalTime.of(1, 30), LocalTime.of(2, 30), LocalTime.of(1, 30))
      ) and
      expect(
        springGap.map(_.occurrenceAt) == List(
          Instant.parse("2026-03-28T01:30:00Z"),
          Instant.parse("2026-03-29T01:30:00Z"), // 02:30+01:00 BST
          Instant.parse("2026-03-30T00:30:00Z") // 01:30+01:00 BST
        )
      ) and
      expect(
        morningNine.map(_.occurrenceAt) == List(
          Instant.parse("2026-03-28T09:00:00Z"),
          Instant.parse("2026-03-29T08:00:00Z"),
          Instant.parse("2026-03-30T08:00:00Z")
        )
      ) and
      expect(autumnOverlap.size == 3) and
      expect(
        autumnOverlap.map(_.occurrenceAt) == List(
          Instant.parse("2026-10-24T00:30:00Z"), // 01:30 BST
          Instant.parse("2026-10-25T00:30:00Z"), // first 01:30 (BST)
          Instant.parse("2026-10-26T01:30:00Z") // 01:30 GMT
        )
      )
  }

  pureTest("all-day occurrences preserve pure LocalDate without shifting across Asia/Singapore or UTC") {
    val sgAllDay = expand(
      rawRRule = "FREQ=WEEKLY;COUNT=2",
      startOn = LocalDate.of(2026, 8, 10),
      startTime = None,
      endTime = None,
      allDay = true,
      tz = singapore,
      exdates = Nil,
      windowFrom = LocalDate.of(2026, 8, 1),
      windowTo = LocalDate.of(2026, 8, 31)
    )

    expect(sgAllDay.map(_.startOn) == List(LocalDate.of(2026, 8, 10), LocalDate.of(2026, 8, 17))) and
      expect(sgAllDay.forall(_.startTime.isEmpty)) and
      expect(
        sgAllDay.map(_.occurrenceAt) == List(
          LocalDate.of(2026, 8, 10).atStartOfDay(ZoneOffset.UTC).toInstant,
          LocalDate.of(2026, 8, 17).atStartOfDay(ZoneOffset.UTC).toInstant
        )
      )
  }
}
