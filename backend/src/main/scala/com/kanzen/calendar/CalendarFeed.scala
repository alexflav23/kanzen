package com.kanzen.calendar

import com.kanzen.s3.BlobToken

import java.time.format.DateTimeFormatter
import java.time._
import java.util.UUID
import scala.collection.mutable.ListBuffer
import scala.util.Try

/** F07 / Issue #34 — Signed read-only iCal subscription feed + lossless RFC 5545 `.ics` serializer & parser (`RRULE`,
  * `EXDATE`, `RECURRENCE-ID`, `DTSTART;TZID=...`, and `DTSTART;VALUE=DATE:...`).
  */
object CalendarFeed {
  private val prefix = "calfeed"
  private val ttlSeconds = 365L * 24 * 3600

  /** Mint a year-long capability token for (tenant, user). */
  def tokenFor(tenantId: UUID, userId: UUID, secret: String, nowEpochSec: Long): String =
    BlobToken.sign(s"$prefix:$tenantId:$userId", nowEpochSec + ttlSeconds, secret)

  /** (tenantId, userId) iff the token is valid + unexpired. */
  def parse(token: String, secret: String, nowEpochSec: Long): Option[(UUID, UUID)] =
    BlobToken.verify(token, secret, nowEpochSec).flatMap { key =>
      key.split(":", 3) match {
        case Array(`prefix`, t, u) => Try((UUID.fromString(t), UUID.fromString(u))).toOption
        case _ => None
      }
    }

  // ---- ICS rendering & lossless round-trip parsing ------------------------------------------------------------------

  /** One VEVENT entry to render. When `timezone` is `None`, timed events render floating local
    * `DTSTART:yyyyMMddTHHmmss` (preserving legacy 6-arg callers); when `timezone` is `Some(tzId)`, timed events render
    * `DTSTART;TZID=<tzId>:yyyyMMddTHHmmss`.
    */
  final case class Entry(
      id: UUID,
      title: String,
      startOn: LocalDate,
      startTime: Option[LocalTime],
      endTime: Option[LocalTime],
      category: String,
      timezone: Option[String] = None,
      allDay: Boolean = false,
      rrule: Option[String] = None,
      exdates: List[String] = Nil,
      recurrenceId: Option[Instant] = None,
      uidOverride: Option[String] = None
  )

  final case class ParsedIcsEvent(
      uid: String,
      summary: String,
      category: String,
      startOn: LocalDate,
      startTime: Option[LocalTime],
      endTime: Option[LocalTime],
      allDay: Boolean,
      timeZone: Option[String],
      rrule: Option[String],
      exdates: List[String],
      recurrenceId: Option[Instant]
  )

  private val dateFmt = DateTimeFormatter.ofPattern("yyyyMMdd")
  private val timeFmt = DateTimeFormatter.ofPattern("HHmmss")
  private val localDtFmt = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
  private val stampFmt = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

  private def esc(s: String): String =
    s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\n", "\\n")

  private def unesc(s: String): String =
    s.replace("\\n", "\n")
      .replace("\\N", "\n")
      .replace("\\,", ",")
      .replace("\\;", ";")
      .replace("\\\\", "\\")

  private def fold(line: String): String = {
    val bytes = line.getBytes(java.nio.charset.StandardCharsets.UTF_8)
    if (bytes.length <= 75) line
    else {
      val sb = new StringBuilder
      var i = 0
      var first = true
      while (i < line.length) {
        val chunk = if (first) 75 else 74
        val end = math.min(i + chunk, line.length)
        if (!first) sb.append("\r\n ")
        sb.append(line.substring(i, end))
        i = end
        first = false
      }
      sb.toString
    }
  }

  private def formatExdateLine(rawEx: String, isAllDay: Boolean, tzOpt: Option[String]): Option[String] = {
    val s = rawEx.trim
    if (s.isEmpty) None
    else if (isAllDay) {
      Try(LocalDate.parse(s.take(10))).toOption
        .orElse(Try(Instant.parse(s).atZone(ZoneOffset.UTC).toLocalDate).toOption)
        .map(ld => s"EXDATE;VALUE=DATE:${ld.format(dateFmt)}")
    } else {
      val zone = tzOpt.map(CalendarTimezone.validZone).getOrElse(ZoneOffset.UTC)
      Try(Instant.parse(s)).toOption match {
        case Some(inst) =>
          tzOpt match {
            case Some(tz) =>
              val zdt = inst.atZone(CalendarTimezone.validZone(tz))
              Some(s"EXDATE;TZID=${zdt.getZone.getId}:${zdt.format(localDtFmt)}")
            case None =>
              Some(s"EXDATE:${stampFmt.format(inst)}")
          }
        case None =>
          Try(LocalDate.parse(s)).toOption.map { ld =>
            tzOpt match {
              case Some(tz) => s"EXDATE;TZID=${zone.getId}:${ld.format(dateFmt)}T000000"
              case None => s"EXDATE;VALUE=DATE:${ld.format(dateFmt)}"
            }
          }
      }
    }
  }

  private def vevent(e: Entry, stamp: String): List[String] = {
    val isAllDay = e.allDay || e.startTime.isEmpty
    val dtLines =
      if (isAllDay) {
        List(
          s"DTSTART;VALUE=DATE:${e.startOn.format(dateFmt)}",
          s"DTEND;VALUE=DATE:${e.startOn.plusDays(1).format(dateFmt)}"
        )
      } else {
        val t = e.startTime.get
        val (endDate, endTime) = e.endTime match {
          case Some(et) if !et.isBefore(t) => (e.startOn, et)
          case Some(et) => (e.startOn.plusDays(1), et)
          case None =>
            val zdt = LocalDateTime.of(e.startOn, t).plusHours(1)
            (zdt.toLocalDate, zdt.toLocalTime)
        }
        e.timezone.map(_.trim).filter(_.nonEmpty) match {
          case Some(tz) =>
            val zoneId = CalendarTimezone.validZone(tz).getId
            List(
              s"DTSTART;TZID=$zoneId:${e.startOn.format(dateFmt)}T${t.format(timeFmt)}",
              s"DTEND;TZID=$zoneId:${endDate.format(dateFmt)}T${endTime.format(timeFmt)}"
            )
          case None =>
            List(
              s"DTSTART:${e.startOn.format(dateFmt)}T${t.format(timeFmt)}",
              s"DTEND:${endDate.format(dateFmt)}T${endTime.format(timeFmt)}"
            )
        }
      }

    val recIdLine: List[String] = e.recurrenceId.toList.map { origInst =>
      if (isAllDay) {
        val ld = origInst.atZone(ZoneOffset.UTC).toLocalDate
        s"RECURRENCE-ID;VALUE=DATE:${ld.format(dateFmt)}"
      } else {
        e.timezone.map(_.trim).filter(_.nonEmpty) match {
          case Some(tz) =>
            val zdt = origInst.atZone(CalendarTimezone.validZone(tz))
            s"RECURRENCE-ID;TZID=${zdt.getZone.getId}:${zdt.format(localDtFmt)}"
          case None =>
            s"RECURRENCE-ID:${stampFmt.format(origInst)}"
        }
      }
    }

    val rruleLine: List[String] =
      e.rrule.map(_.trim.replaceFirst("(?i)^RRULE:", "")).filter(_.nonEmpty).map(r => s"RRULE:$r").toList

    val exdateLines: List[String] =
      e.exdates.flatMap(ex => formatExdateLine(ex, isAllDay, e.timezone))

    val uid = e.uidOverride.getOrElse(s"${e.id}@kanzen")

    List("BEGIN:VEVENT", s"UID:$uid", s"DTSTAMP:$stamp") ++
      recIdLine ++
      dtLines ++
      rruleLine ++
      exdateLines ++
      List(
        s"SUMMARY:${esc(e.title)}",
        s"CATEGORIES:${esc(e.category.toUpperCase)}",
        "STATUS:CONFIRMED",
        "END:VEVENT"
      )
  }

  /** Render a full VCALENDAR document (CRLF-terminated, folded) for the given entries. */
  def ics(calName: String, entries: List[Entry], now: Instant): String = {
    val stamp = stampFmt.format(now)
    val header = List(
      "BEGIN:VCALENDAR",
      "VERSION:2.0",
      "PRODID:-//Kanzen//Household Calendar//EN",
      "CALSCALE:GREGORIAN",
      "METHOD:PUBLISH",
      s"X-WR-CALNAME:${esc(calName)}"
    )
    val body = entries.flatMap(e => vevent(e, stamp))
    (header ++ body ++ List("END:VCALENDAR")).map(fold).mkString("\r\n") + "\r\n"
  }

  /** Unfold RFC 5545 folded lines and parse VEVENT blocks back into domain records (#34 AC5 round-trip). */
  def parseIcs(icsText: String): List[ParsedIcsEvent] = {
    val unfolded = icsText
      .replace("\r\n ", "")
      .replace("\r\n\t", "")
      .replace("\n ", "")
      .replace("\n\t", "")
    val lines = unfolded.split("\r?\n").map(_.trim).filter(_.nonEmpty).toList

    val events = ListBuffer.empty[ParsedIcsEvent]
    var inEvent = false
    var props = ListBuffer.empty[(String, Map[String, String], String)]

    def parseProp(line: String): Option[(String, Map[String, String], String)] = {
      val colon = line.indexOf(':')
      if (colon <= 0) None
      else {
        val left = line.substring(0, colon)
        val value = line.substring(colon + 1)
        val segments = left.split(";").toList
        val name = segments.head.trim.toUpperCase
        val params = segments.tail.flatMap { seg =>
          seg.split("=", 2) match {
            case Array(k, v) => Some(k.trim.toUpperCase -> v.trim.stripPrefix("\"").stripSuffix("\""))
            case _ => None
          }
        }.toMap
        Some((name, params, value))
      }
    }

    def parseDtValue(
        params: Map[String, String],
        value: String
    ): Option[(LocalDate, Option[LocalTime], Boolean, Option[String])] = {
      val tzOpt = params.get("TZID").filter(CalendarTimezone.isValidZoneId)
      val isDateOnly = params.get("VALUE").exists(_.equalsIgnoreCase("DATE")) || value.matches("""^\d{8}$""")
      if (isDateOnly) {
        Try(LocalDate.parse(value.take(8), dateFmt)).toOption.map(ld => (ld, None, true, tzOpt))
      } else if (value.endsWith("Z")) {
        Try(LocalDateTime.parse(value.dropRight(1), localDtFmt).toInstant(ZoneOffset.UTC)).toOption.map { inst =>
          val zone = tzOpt.map(CalendarTimezone.validZone).getOrElse(ZoneOffset.UTC)
          val zdt = inst.atZone(zone)
          (zdt.toLocalDate, Some(zdt.toLocalTime), false, tzOpt)
        }
      } else {
        Try(LocalDateTime.parse(value, localDtFmt)).toOption.map { ldt =>
          (ldt.toLocalDate, Some(ldt.toLocalTime), false, tzOpt)
        }
      }
    }

    def parseInstantProp(params: Map[String, String], value: String, fallbackTz: Option[String]): Option[Instant] = {
      val tzOpt = params.get("TZID").filter(CalendarTimezone.isValidZoneId).orElse(fallbackTz)
      val isDateOnly = params.get("VALUE").exists(_.equalsIgnoreCase("DATE")) || value.matches("""^\d{8}$""")
      if (isDateOnly) {
        Try(LocalDate.parse(value.take(8), dateFmt).atStartOfDay(ZoneOffset.UTC).toInstant).toOption
      } else if (value.endsWith("Z")) {
        Try(LocalDateTime.parse(value.dropRight(1), localDtFmt).toInstant(ZoneOffset.UTC)).toOption
      } else {
        Try(LocalDateTime.parse(value, localDtFmt)).toOption.map { ldt =>
          val zone = tzOpt.map(CalendarTimezone.validZone).getOrElse(ZoneOffset.UTC)
          ZonedDateTime.of(ldt, zone).toInstant
        }
      }
    }

    lines.foreach {
      case "BEGIN:VEVENT" =>
        inEvent = true
        props = ListBuffer.empty
      case "END:VEVENT" if inEvent =>
        inEvent = false
        val uid = props.collectFirst { case ("UID", _, v) => v }.getOrElse("")
        val summary = props.collectFirst { case ("SUMMARY", _, v) => unesc(v) }.getOrElse("")
        val category = props.collectFirst { case ("CATEGORIES", _, v) => unesc(v).toLowerCase }.getOrElse("manual")
        val dtStartOpt = props.collectFirst { case ("DTSTART", p, v) => parseDtValue(p, v) }.flatten
        val dtEndOpt = props.collectFirst { case ("DTEND", p, v) => parseDtValue(p, v) }.flatten
        val rruleOpt = props.collectFirst { case ("RRULE", _, v) => v.trim }.filter(_.nonEmpty)

        dtStartOpt.foreach { case (startOn, startTimeOpt, allDay, tzOpt) =>
          val exdates = props
            .collect { case ("EXDATE", p, v) =>
              v.split(",").toList.flatMap { item =>
                if (allDay) {
                  Try(LocalDate.parse(item.trim.take(8), dateFmt).toString).toOption
                } else {
                  parseInstantProp(p, item.trim, tzOpt).map(_.toString)
                }
              }
            }
            .flatten
            .toList

          val recIdOpt = props.collectFirst { case ("RECURRENCE-ID", p, v) =>
            parseInstantProp(p, v.trim, tzOpt)
          }.flatten

          events += ParsedIcsEvent(
            uid = uid,
            summary = summary,
            category = category,
            startOn = startOn,
            startTime = startTimeOpt,
            endTime = if (allDay) None else dtEndOpt.flatMap(_._2),
            allDay = allDay,
            timeZone = tzOpt,
            rrule = rruleOpt,
            exdates = exdates,
            recurrenceId = recIdOpt
          )
        }
      case other if inEvent =>
        parseProp(other).foreach(props += _)
      case _ => ()
    }

    events.toList
  }
}
