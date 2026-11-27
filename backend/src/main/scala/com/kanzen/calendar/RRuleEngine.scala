package com.kanzen.calendar

import java.time._
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID
import scala.collection.mutable.ListBuffer
import scala.util.Try

/** Issue #34 — RFC 5545 Recurrence Engine (`RRULE`, `EXDATE`, `RECURRENCE-ID` overrides, IANA `ZoneId` DST & All-Day).
  *
  * ### Supported RFC 5545 `RRULE` parts
  *   - `FREQ`: `DAILY`, `WEEKLY`, `MONTHLY`, `YEARLY`
  *   - `INTERVAL`: positive integer (`>= 1`, default `1`)
  *   - `BYDAY`: comma-separated weekday tokens (`SU,MO,TU,WE,TH,FR,SA`), with optional ordinal prefix (`1MO`, `2TU`,
  *     `-1FR`) on `MONTHLY` and `YEARLY` rules
  *   - `BYMONTHDAY`: comma-separated non-zero day-of-month integers (`1..31` or `-31..-1`; leap-day `29` in February
  *     fires only in leap years per RFC 5545, while `-1` hits Feb 29 in leap years and Feb 28 in common years)
  *   - `BYMONTH`: comma-separated month integers (`1..12`)
  *   - `COUNT`: positive integer (`>= 1`, mutually exclusive with `UNTIL`)
  *   - `UNTIL`: UTC timestamp (`yyyyMMdd'T'HHmmss'Z'`), floating local timestamp (`yyyyMMdd'T'HHmmss`), compact date
  *     (`yyyyMMdd`), or ISO-8601 date/instant
  *   - `WKST`: week start day (`MO` default)
  *
  * ### Explicitly unsupported RFC 5545 parts (rejected with HTTP `400`)
  *   - `BYSETPOS`, `BYYEARDAY`, `BYWEEKNO`, `BYHOUR`, `BYMINUTE`, `BYSECOND`
  */
object RRuleEngine {

  val SupportedFrequencies: List[String] = List("DAILY", "WEEKLY", "MONTHLY", "YEARLY")
  val SupportedFields: List[String] =
    List("FREQ", "INTERVAL", "BYDAY", "BYMONTHDAY", "BYMONTH", "COUNT", "UNTIL", "WKST")
  val UnsupportedFields: List[String] =
    List("BYSETPOS", "BYYEARDAY", "BYWEEKNO", "BYHOUR", "BYMINUTE", "BYSECOND")

  final case class RecurrenceSpec(
      supportedFrequencies: List[String],
      supportedFields: List[String],
      unsupportedFields: List[String],
      byDaySyntax: String,
      leapDayBehavior: String,
      dstBehavior: String,
      allDayBehavior: String
  )

  val spec: RecurrenceSpec = RecurrenceSpec(
    supportedFrequencies = SupportedFrequencies,
    supportedFields = SupportedFields,
    unsupportedFields = UnsupportedFields,
    byDaySyntax = "SU,MO,TU,WE,TH,FR,SA (plus +/-ordinal e.g. 1MO, -1FR on MONTHLY and YEARLY)",
    leapDayBehavior =
      "RFC 5545 strict: Feb 29 (DTSTART on 02-29 or BYMONTH=2;BYMONTHDAY=29) recurs on leap years only; use BYMONTH=2;BYMONTHDAY=-1 for last day of February every year.",
    dstBehavior =
      "Expanded in each event's IANA ZoneId (e.g. Europe/London, Asia/Singapore): spring-forward DST gaps push non-existent local wall times forward by the transition gap for that date only without shifting subsequent occurrences; autumn-fallback overlaps select the earlier (pre-transition) offset deterministically.",
    allDayBehavior =
      "All-day events expand as pure local calendar dates (YYYY-MM-DD) without UTC midnight offset conversion, never shifting dates across timezones."
  )

  final case class ByDayToken(ordinal: Option[Int], dayOfWeek: DayOfWeek) {
    def format: String = s"${ordinal.map(_.toString).getOrElse("")}${dayToCode(dayOfWeek)}"
  }

  sealed trait UntilBound
  object UntilBound {
    final case class UtcInstant(instant: Instant) extends UntilBound
    final case class LocalDateBound(date: LocalDate) extends UntilBound
    final case class LocalDateTimeBound(dateTime: LocalDateTime) extends UntilBound
  }

  final case class ParsedRRule(
      freq: String,
      interval: Int = 1,
      byDay: List[ByDayToken] = Nil,
      byMonthDay: List[Int] = Nil,
      byMonth: List[Int] = Nil,
      count: Option[Int] = None,
      until: Option[UntilBound] = None,
      wkst: DayOfWeek = DayOfWeek.MONDAY
  )

  final case class OverrideInstance(
      id: UUID,
      originalOccurrenceAt: Instant,
      title: String,
      startOn: Option[LocalDate],
      startTime: Option[LocalTime],
      endTime: Option[LocalTime],
      allDay: Boolean,
      timeZone: String,
      category: String,
      deleted: Boolean
  )

  final case class ExpandedOccurrence(
      id: UUID,
      masterId: Option[UUID],
      occurrenceAt: Instant,
      isOverride: Boolean,
      title: String,
      startOn: LocalDate,
      startTime: Option[LocalTime],
      endTime: Option[LocalTime],
      allDay: Boolean,
      timeZone: String,
      category: String,
      rrule: Option[String],
      wasDstGapAdjusted: Boolean = false
  )

  private val DayCodeMap: Map[String, DayOfWeek] = Map(
    "MO" -> DayOfWeek.MONDAY,
    "TU" -> DayOfWeek.TUESDAY,
    "WE" -> DayOfWeek.WEDNESDAY,
    "TH" -> DayOfWeek.THURSDAY,
    "FR" -> DayOfWeek.FRIDAY,
    "SA" -> DayOfWeek.SATURDAY,
    "SU" -> DayOfWeek.SUNDAY
  )

  def dayToCode(d: DayOfWeek): String = d match {
    case DayOfWeek.MONDAY => "MO"
    case DayOfWeek.TUESDAY => "TU"
    case DayOfWeek.WEDNESDAY => "WE"
    case DayOfWeek.THURSDAY => "TH"
    case DayOfWeek.FRIDAY => "FR"
    case DayOfWeek.SATURDAY => "SA"
    case DayOfWeek.SUNDAY => "SU"
  }

  private val CompactUtcFmt = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
  private val CompactLocalDtFmt = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
  private val CompactDateFmt = DateTimeFormatter.ofPattern("yyyyMMdd")
  private val ByDayRegex = """^([+-]?\d+)?(MO|TU|WE|TH|FR|SA|SU)$""".r

  private def parseUntil(raw: String): Either[String, UntilBound] = {
    val v = raw.trim
    if (v.isEmpty) Left("UNTIL must not be empty")
    else if (v.matches("""^\d{8}T\d{6}Z$"""))
      Try(LocalDateTime.parse(v.dropRight(1), CompactLocalDtFmt).toInstant(ZoneOffset.UTC)).toEither.left
        .map(_ => s"Invalid UNTIL UTC timestamp '$v'")
        .map(UntilBound.UtcInstant)
    else if (v.matches("""^\d{8}T\d{6}$"""))
      Try(LocalDateTime.parse(v, CompactLocalDtFmt)).toEither.left
        .map(_ => s"Invalid UNTIL local timestamp '$v'")
        .map(UntilBound.LocalDateTimeBound)
    else if (v.matches("""^\d{8}$"""))
      Try(LocalDate.parse(v, CompactDateFmt)).toEither.left
        .map(_ => s"Invalid UNTIL date '$v'")
        .map(UntilBound.LocalDateBound)
    else
      Try(Instant.parse(v)).toOption match {
        case Some(inst) => Right(UntilBound.UtcInstant(inst))
        case None =>
          Try(LocalDate.parse(v)).toOption match {
            case Some(ld) => Right(UntilBound.LocalDateBound(ld))
            case None =>
              Try(LocalDateTime.parse(v)).toEither.left
                .map(_ => s"Invalid UNTIL value '$v' (expected RFC 5545 YYYYMMDD[THHMMSSZ] or ISO-8601)")
                .map(UntilBound.LocalDateTimeBound)
          }
      }
  }

  private def parseByDay(raw: String, freq: String): Either[String, List[ByDayToken]] = {
    val parts = raw.split(",").map(_.trim.toUpperCase).filter(_.nonEmpty).toList
    if (parts.isEmpty) Left("BYDAY must contain at least one weekday token")
    else {
      parts.foldLeft[Either[String, List[ByDayToken]]](Right(Nil)) {
        case (Left(err), _) => Left(err)
        case (Right(acc), tok) =>
          tok match {
            case ByDayRegex(ordNull, dayCode) =>
              val ordOpt = Option(ordNull).filter(_.nonEmpty)
              ordOpt match {
                case None => Right(acc :+ ByDayToken(None, DayCodeMap(dayCode)))
                case Some(ordStr) =>
                  if (freq != "MONTHLY" && freq != "YEARLY")
                    Left(s"Ordinal BYDAY '$tok' is only supported with FREQ=MONTHLY or FREQ=YEARLY")
                  else
                    Try(ordStr.toInt).toOption match {
                      case Some(n) if n != 0 && n >= -53 && n <= 53 =>
                        Right(acc :+ ByDayToken(Some(n), DayCodeMap(dayCode)))
                      case _ =>
                        Left(s"Invalid BYDAY ordinal in '$tok'")
                    }
              }
            case _ =>
              Left(s"Invalid BYDAY token '$tok' (supported: ${spec.byDaySyntax})")
          }
      }
    }
  }

  private def parseIntList(raw: String, field: String)(valid: Int => Boolean): Either[String, List[Int]] = {
    val parts = raw.split(",").map(_.trim).filter(_.nonEmpty).toList
    if (parts.isEmpty) Left(s"$field must not be empty")
    else
      parts.foldLeft[Either[String, List[Int]]](Right(Nil)) {
        case (Left(e), _) => Left(e)
        case (Right(acc), s) =>
          Try(s.toInt).toOption match {
            case Some(n) if valid(n) => Right(acc :+ n)
            case _ => Left(s"Invalid $field value '$s'")
          }
      }
  }

  /** Parse and validate an RFC 5545 `RRULE` string. */
  def parse(rawRule: String): Either[String, ParsedRRule] = {
    val body = Option(rawRule)
      .map(_.trim)
      .getOrElse("")
      .replaceFirst("(?i)^RRULE:", "")
      .trim
    if (body.isEmpty) Left("RRULE must not be empty")
    else {
      val kvPairs = body.split(";").map(_.trim).filter(_.nonEmpty).toList
      val parsedPairs: Either[String, Map[String, String]] =
        kvPairs.foldLeft[Either[String, Map[String, String]]](Right(Map.empty)) {
          case (Left(e), _) => Left(e)
          case (Right(m), part) =>
            part.split("=", 2) match {
              case Array(kRaw, vRaw) =>
                val k = kRaw.trim.toUpperCase
                val v = vRaw.trim
                if (UnsupportedFields.contains(k))
                  Left(
                    s"Unsupported RRULE field '$k'. Supported fields: ${SupportedFields
                        .mkString(", ")}; explicitly unsupported: ${UnsupportedFields.mkString(", ")}."
                  )
                else if (!SupportedFields.contains(k))
                  Left(
                    s"Unknown RRULE field '$k'. Supported fields: ${SupportedFields.mkString(", ")}."
                  )
                else if (m.contains(k))
                  Left(s"Duplicate RRULE field '$k'")
                else
                  Right(m.updated(k, v))
              case _ =>
                Left(s"Malformed RRULE segment '$part' (expected KEY=VALUE)")
            }
        }

      parsedPairs.flatMap { m =>
        val freqEither: Either[String, String] = m.get("FREQ").map(_.toUpperCase) match {
          case Some(f) if SupportedFrequencies.contains(f) => Right(f)
          case Some(other) =>
            Left(s"Unsupported FREQ '$other'. Supported frequencies: ${SupportedFrequencies.mkString(", ")}.")
          case None =>
            Left("RRULE requires FREQ (DAILY, WEEKLY, MONTHLY, or YEARLY)")
        }

        freqEither.flatMap { freq =>
          val intervalEither: Either[String, Int] = m.get("INTERVAL") match {
            case None => Right(1)
            case Some(s) =>
              Try(s.toInt).toOption.filter(_ >= 1).toRight(s"INTERVAL must be an integer >= 1 (got '$s')")
          }
          val countEither: Either[String, Option[Int]] = m.get("COUNT") match {
            case None => Right(None)
            case Some(s) =>
              Try(s.toInt).toOption.filter(_ >= 1).map(Some(_)).toRight(s"COUNT must be an integer >= 1 (got '$s')")
          }
          val untilEither: Either[String, Option[UntilBound]] = m.get("UNTIL") match {
            case None => Right(None)
            case Some(s) => parseUntil(s).map(Some(_))
          }
          val byDayEither: Either[String, List[ByDayToken]] = m.get("BYDAY") match {
            case None => Right(Nil)
            case Some(s) => parseByDay(s, freq)
          }
          val byMonthDayEither: Either[String, List[Int]] = m.get("BYMONTHDAY") match {
            case None => Right(Nil)
            case Some(s) =>
              if (freq == "WEEKLY") Left("BYMONTHDAY is not valid with FREQ=WEEKLY per RFC 5545")
              else parseIntList(s, "BYMONTHDAY")(n => n != 0 && n >= -31 && n <= 31)
          }
          val byMonthEither: Either[String, List[Int]] = m.get("BYMONTH") match {
            case None => Right(Nil)
            case Some(s) => parseIntList(s, "BYMONTH")(n => n >= 1 && n <= 12)
          }
          val wkstEither: Either[String, DayOfWeek] = m.get("WKST") match {
            case None => Right(DayOfWeek.MONDAY)
            case Some(s) => DayCodeMap.get(s.toUpperCase).toRight(s"Invalid WKST '$s'")
          }

          for {
            interval <- intervalEither
            countOpt <- countEither
            untilOpt <- untilEither
            _ <-
              if (countOpt.isDefined && untilOpt.isDefined)
                Left("COUNT and UNTIL cannot both be specified in RRULE")
              else Right(())
            byDay <- byDayEither
            byMonthDay <- byMonthDayEither
            byMonth <- byMonthEither
            wkst <- wkstEither
          } yield ParsedRRule(
            freq = freq,
            interval = interval,
            byDay = byDay,
            byMonthDay = byMonthDay,
            byMonth = byMonth,
            count = countOpt,
            until = untilOpt,
            wkst = wkst
          )
        }
      }
    }
  }

  /** Parse either legacy task frequency (`daily`, `weekly`, `fortnightly`, `monthly`, `quarterly`) or RFC 5545 `RRULE`.
    */
  def fromLegacyOrRRule(raw: String): Either[String, ParsedRRule] =
    raw.trim.toLowerCase match {
      case "daily" => Right(ParsedRRule("DAILY"))
      case "weekly" => Right(ParsedRRule("WEEKLY"))
      case "fortnightly" => Right(ParsedRRule("WEEKLY", interval = 2))
      case "monthly" => Right(ParsedRRule("MONTHLY"))
      case "quarterly" => Right(ParsedRRule("MONTHLY", interval = 3))
      case "yearly" | "annual" | "annually" => Right(ParsedRRule("YEARLY"))
      case _ => parse(raw)
    }

  /** Canonical RFC 5545 string (without leading `RRULE:`). */
  def format(r: ParsedRRule): String = {
    val parts = ListBuffer[String](s"FREQ=${r.freq}")
    if (r.interval > 1) parts += s"INTERVAL=${r.interval}"
    if (r.byMonth.nonEmpty) parts += s"BYMONTH=${r.byMonth.mkString(",")}"
    if (r.byMonthDay.nonEmpty) parts += s"BYMONTHDAY=${r.byMonthDay.mkString(",")}"
    if (r.byDay.nonEmpty) parts += s"BYDAY=${r.byDay.map(_.format).mkString(",")}"
    r.count.foreach(c => parts += s"COUNT=$c")
    r.until.foreach {
      case UntilBound.UtcInstant(inst) => parts += s"UNTIL=${CompactUtcFmt.format(inst)}"
      case UntilBound.LocalDateBound(ld) => parts += s"UNTIL=${CompactDateFmt.format(ld)}"
      case UntilBound.LocalDateTimeBound(ldt) => parts += s"UNTIL=${CompactLocalDtFmt.format(ldt)}"
    }
    if (r.wkst != DayOfWeek.MONDAY) parts += s"WKST=${dayToCode(r.wkst)}"
    parts.mkString(";")
  }

  /** Truncate a master `RRULE` so it ends strictly before `cutoffInstant` (used by `scope = "future"` split/delete). */
  def truncateBefore(rawRule: String, cutoffInstant: Instant, allDay: Boolean, zone: ZoneId): Either[String, String] =
    fromLegacyOrRRule(rawRule).map { parsed =>
      val newUntil =
        if (allDay) {
          val cutoffDate = cutoffInstant.atZone(ZoneOffset.UTC).toLocalDate.minusDays(1)
          UntilBound.LocalDateBound(cutoffDate)
        } else {
          UntilBound.UtcInstant(cutoffInstant.minusSeconds(1))
        }
      format(parsed.copy(count = None, until = Some(newUntil)))
    }

  /** Compute the canonical occurrence `Instant` for a `(date, startTimeOpt, allDay, zone)`. */
  def occurrenceInstantFor(
      date: LocalDate,
      startTimeOpt: Option[LocalTime],
      allDay: Boolean,
      zone: ZoneId
  ): (Instant, LocalTime, Boolean) =
    if (allDay || startTimeOpt.isEmpty) {
      (date.atStartOfDay(ZoneOffset.UTC).toInstant, LocalTime.MIDNIGHT, false)
    } else {
      val requested = startTimeOpt.get
      val ldt = LocalDateTime.of(date, requested)
      val trans = zone.getRules.getTransition(ldt)
      val zdt = ZonedDateTime.of(ldt, zone)
      val wasGap = trans != null && trans.isGap
      (zdt.toInstant, zdt.toLocalTime, wasGap)
    }

  /** Parse an `occurrenceAt` query/body parameter (either ISO-8601 `Instant`, `OffsetDateTime`, `YYYY-MM-DD`, or
    * `YYYYMMDDTHHMMSS`).
    */
  def parseOccurrenceKey(
      raw: String,
      defaultStartTime: Option[LocalTime],
      allDay: Boolean,
      zone: ZoneId
  ): Option[Instant] = {
    val s = raw.trim
    if (s.isEmpty) None
    else
      Try(Instant.parse(s)).toOption
        .orElse(Try(OffsetDateTime.parse(s).toInstant).toOption)
        .orElse(
          Try(LocalDate.parse(s)).toOption.map(ld => occurrenceInstantFor(ld, defaultStartTime, allDay, zone)._1)
        )
        .orElse(
          Try(LocalDate.parse(s, CompactDateFmt)).toOption.map(ld =>
            occurrenceInstantFor(ld, defaultStartTime, allDay, zone)._1
          )
        )
        .orElse(
          Try(LocalDateTime.parse(s, CompactLocalDtFmt)).toOption.map(ldt =>
            if (allDay) ldt.toLocalDate.atStartOfDay(ZoneOffset.UTC).toInstant
            else ZonedDateTime.of(ldt, zone).toInstant
          )
        )
  }

  private def candidateDatesInYearMonth(
      ym: YearMonth,
      byMonthDay: List[Int],
      byDay: List[ByDayToken],
      defaultDayOfMonth: Option[Int]
  ): List[LocalDate] = {
    val len = ym.lengthOfMonth()

    val monthDaySet: Option[Set[LocalDate]] =
      if (byMonthDay.nonEmpty) {
        Some(
          byMonthDay.flatMap {
            case d if d > 0 && d <= len => Some(ym.atDay(d))
            case d if d < 0 && (len + 1 + d) >= 1 => Some(ym.atDay(len + 1 + d))
            case _ => None
          }.toSet
        )
      } else None

    val byDaySet: Option[Set[LocalDate]] =
      if (byDay.nonEmpty) {
        val allDaysInMonth = (1 to len).map(ym.atDay).toList
        Some(
          byDay.flatMap { tok =>
            val matching = allDaysInMonth.filter(_.getDayOfWeek == tok.dayOfWeek)
            tok.ordinal match {
              case None => matching
              case Some(pos) if pos > 0 => matching.lift(pos - 1).toList
              case Some(neg) => matching.lift(matching.size + neg).toList
            }
          }.toSet
        )
      } else None

    (monthDaySet, byDaySet) match {
      case (Some(mds), Some(bds)) => (mds & bds).toList.sorted
      case (Some(mds), None) => mds.toList.sorted
      case (None, Some(bds)) => bds.toList.sorted
      case (None, None) =>
        defaultDayOfMonth match {
          case Some(dom) if dom >= 1 && dom <= len => List(ym.atDay(dom))
          case _ => Nil
        }
    }
  }

  private def candidateDatesInYear(
      year: Int,
      rule: ParsedRRule,
      startDate: LocalDate
  ): List[LocalDate] = {
    val months: List[Int] =
      if (rule.byMonth.nonEmpty) rule.byMonth.distinct.sorted
      else if (rule.byDay.nonEmpty && rule.byMonthDay.isEmpty) (1 to 12).toList
      else List(startDate.getMonthValue)

    if (rule.byMonth.isEmpty && rule.byMonthDay.isEmpty && rule.byDay.nonEmpty) {
      // Ordinal/plain BYDAY across the whole year (e.g. FREQ=YEARLY;BYDAY=1MO or -1FR)
      val jan1 = LocalDate.of(year, 1, 1)
      val dec31 = LocalDate.of(year, 12, 31)
      val daysInYear = ChronoUnit.DAYS.between(jan1, dec31).toInt + 1
      val allDays = (0 until daysInYear).map(i => jan1.plusDays(i.toLong)).toList
      rule.byDay
        .flatMap { tok =>
          val matching = allDays.filter(_.getDayOfWeek == tok.dayOfWeek)
          tok.ordinal match {
            case None => matching
            case Some(pos) if pos > 0 => matching.lift(pos - 1).toList
            case Some(neg) => matching.lift(matching.size + neg).toList
          }
        }
        .distinct
        .sorted
    } else {
      val defaultDom =
        if (rule.byMonthDay.isEmpty && rule.byDay.isEmpty) Some(startDate.getDayOfMonth) else None
      months
        .flatMap { m =>
          candidateDatesInYearMonth(YearMonth.of(year, m), rule.byMonthDay, rule.byDay, defaultDom)
        }
        .distinct
        .sorted
    }
  }

  private def startOfWeek(d: LocalDate, wkst: DayOfWeek): LocalDate = {
    val diff = (d.getDayOfWeek.getValue - wkst.getValue + 7) % 7
    d.minusDays(diff.toLong)
  }

  /** Generate candidate `LocalDate`s for `rule` starting at `startDate`, up to `hardEndDate` (inclusive) and
    * `maxCount`.
    */
  def generateDates(
      startDate: LocalDate,
      rule: ParsedRRule,
      hardEndDate: LocalDate,
      maxGenerated: Int = 5000
  ): List[LocalDate] = {
    if (hardEndDate.isBefore(startDate)) return Nil
    val out = ListBuffer.empty[LocalDate]
    val maxCount = rule.count.getOrElse(maxGenerated).min(maxGenerated)

    def withinDateUntil(d: LocalDate): Boolean = rule.until match {
      case Some(UntilBound.LocalDateBound(u)) => !d.isAfter(u)
      case Some(UntilBound.LocalDateTimeBound(ldt)) => !d.isAfter(ldt.toLocalDate)
      case Some(UntilBound.UtcInstant(inst)) =>
        // Conservative date upper bound (+1 day for UTC+14 timezones); exact instant check runs in expandOccurrences
        !d.isAfter(inst.atOffset(ZoneOffset.UTC).toLocalDate.plusDays(1))
      case None => true
    }

    def push(d: LocalDate): Boolean = {
      if (d.isBefore(startDate)) true
      else if (d.isAfter(hardEndDate) || !withinDateUntil(d)) false
      else if (rule.byMonth.nonEmpty && !rule.byMonth.contains(d.getMonthValue)) true
      else {
        out += d
        out.size < maxCount
      }
    }

    rule.freq match {
      case "DAILY" =>
        var cur = startDate
        var keepGoing = true
        var safety = 0
        while (keepGoing && safety < maxGenerated * 8 && !cur.isAfter(hardEndDate)) {
          safety += 1
          val dayOk =
            (rule.byMonth.isEmpty || rule.byMonth.contains(cur.getMonthValue)) &&
              (rule.byMonthDay.isEmpty || {
                val len = YearMonth.from(cur).lengthOfMonth()
                rule.byMonthDay.exists(md =>
                  (md > 0 && cur.getDayOfMonth == md) || (md < 0 && cur.getDayOfMonth == len + 1 + md)
                )
              }) &&
              (rule.byDay.isEmpty || rule.byDay.exists(_.dayOfWeek == cur.getDayOfWeek))
          if (dayOk) {
            keepGoing = push(cur)
          } else if (!withinDateUntil(cur)) {
            keepGoing = false
          }
          cur = cur.plusDays(rule.interval.toLong)
        }

      case "WEEKLY" =>
        val targetDays =
          if (rule.byDay.nonEmpty) rule.byDay.map(_.dayOfWeek).distinct
          else List(startDate.getDayOfWeek)
        var weekStart = startOfWeek(startDate, rule.wkst)
        var keepGoing = true
        var safety = 0
        while (keepGoing && safety < maxGenerated * 4 && !weekStart.isAfter(hardEndDate)) {
          safety += 1
          val weekDays = (0 until 7)
            .map(i => weekStart.plusDays(i.toLong))
            .filter(d => targetDays.contains(d.getDayOfWeek))
            .toList
          var i = 0
          while (keepGoing && i < weekDays.size) {
            val d = weekDays(i)
            if (!d.isBefore(startDate)) {
              keepGoing = push(d)
            }
            i += 1
          }
          weekStart = weekStart.plusWeeks(rule.interval.toLong)
        }

      case "MONTHLY" =>
        var ym = YearMonth.from(startDate)
        val hardEndYm = YearMonth.from(hardEndDate)
        val defaultDom =
          if (rule.byMonthDay.isEmpty && rule.byDay.isEmpty) Some(startDate.getDayOfMonth) else None
        var keepGoing = true
        var safety = 0
        while (keepGoing && safety < maxGenerated * 4 && !ym.isAfter(hardEndYm)) {
          safety += 1
          if (rule.byMonth.isEmpty || rule.byMonth.contains(ym.getMonthValue)) {
            val cands = candidateDatesInYearMonth(ym, rule.byMonthDay, rule.byDay, defaultDom)
            var i = 0
            while (keepGoing && i < cands.size) {
              val d = cands(i)
              if (!d.isBefore(startDate)) {
                keepGoing = push(d)
              }
              i += 1
            }
          }
          ym = ym.plusMonths(rule.interval.toLong)
        }

      case "YEARLY" =>
        var year = startDate.getYear
        val hardEndYear = hardEndDate.getYear
        var keepGoing = true
        var safety = 0
        while (keepGoing && safety < maxGenerated * 2 && year <= hardEndYear) {
          safety += 1
          val cands = candidateDatesInYear(year, rule, startDate)
          var i = 0
          while (keepGoing && i < cands.size) {
            val d = cands(i)
            if (!d.isBefore(startDate)) {
              keepGoing = push(d)
            }
            i += 1
          }
          year += rule.interval
        }

      case _ => ()
    }

    out.toList
  }

  /** Expand a recurring master event across `[windowFrom, windowTo]` in its explicit IANA `timeZone`, applying
    * `exdates`, `overrides` (`recurrence_master_id` + `original_occurrence_at`), DST gap/overlap rules, and `allDay`
    * date-only semantics.
    */
  def expandEventSeries(
      masterId: UUID,
      title: String,
      masterStartOn: LocalDate,
      masterStartTime: Option[LocalTime],
      masterEndTime: Option[LocalTime],
      allDay: Boolean,
      timeZone: String,
      category: String,
      rawRRule: String,
      exdates: List[String],
      overrides: List[OverrideInstance],
      windowFrom: LocalDate,
      windowTo: LocalDate
  ): List[ExpandedOccurrence] = {
    val zone = CalendarTimezone.validZone(timeZone)
    val effectiveAllDay = allDay || masterStartTime.isEmpty

    val parsed = fromLegacyOrRRule(rawRRule) match {
      case Right(r) => r
      case Left(_) => return Nil
    }

    val nominalDurationMins: Long = (masterStartTime, masterEndTime) match {
      case (Some(st), Some(et)) =>
        val raw = Duration.between(st, et).toMinutes
        if (raw > 0) raw else raw + 24L * 60L
      case (Some(_), None) => 60L
      case _ => 0L
    }

    val exInstantSet: Set[Instant] = exdates.flatMap { ex =>
      parseOccurrenceKey(ex, masterStartTime, effectiveAllDay, zone)
    }.toSet
    val exDateSet: Set[LocalDate] = exdates.flatMap(ex => Try(LocalDate.parse(ex.trim.take(10))).toOption).toSet

    val overridesByOrig: Map[Instant, OverrideInstance] =
      overrides.map(o => o.originalOccurrenceAt -> o).toMap

    val rawDates = generateDates(masterStartOn, parsed, windowTo)

    val generated = rawDates.flatMap { d =>
      val (occInst, adjustedStartLocal, wasGap) =
        occurrenceInstantFor(d, masterStartTime, effectiveAllDay, zone)

      val withinExactUntil = parsed.until match {
        case None => true
        case Some(UntilBound.UtcInstant(uInst)) => !occInst.isAfter(uInst)
        case Some(UntilBound.LocalDateBound(uDate)) => !d.isAfter(uDate)
        case Some(UntilBound.LocalDateTimeBound(uLdt)) =>
          if (effectiveAllDay) !d.isAfter(uLdt.toLocalDate)
          else !occInst.isAfter(ZonedDateTime.of(uLdt, zone).toInstant)
      }

      if (!withinExactUntil) None
      else if (exInstantSet.contains(occInst) || (effectiveAllDay && exDateSet.contains(d))) None
      else if (overridesByOrig.contains(occInst)) None // handled by override emission below
      else if (d.isBefore(windowFrom) || d.isAfter(windowTo)) None
      else {
        val (stOpt, etOpt) =
          if (effectiveAllDay) (None, None)
          else {
            val startZdt = occInst.atZone(zone)
            val endZdt = startZdt.plusMinutes(nominalDurationMins)
            (Some(adjustedStartLocal), Some(endZdt.toLocalTime))
          }
        Some(
          ExpandedOccurrence(
            id = masterId,
            masterId = Some(masterId),
            occurrenceAt = occInst,
            isOverride = false,
            title = title,
            startOn = d,
            startTime = stOpt,
            endTime = etOpt,
            allDay = effectiveAllDay,
            timeZone = zone.getId,
            category = category,
            rrule = Some(format(parsed)),
            wasDstGapAdjusted = wasGap
          )
        )
      }
    }

    val overrideOccurrences = overrides.flatMap { ov =>
      if (ov.deleted || exInstantSet.contains(ov.originalOccurrenceAt)) None
      else
        ov.startOn.filter(d => !d.isBefore(windowFrom) && !d.isAfter(windowTo)).map { d =>
          val ovAllDay = ov.allDay || ov.startTime.isEmpty
          ExpandedOccurrence(
            id = ov.id,
            masterId = Some(masterId),
            occurrenceAt = ov.originalOccurrenceAt,
            isOverride = true,
            title = ov.title,
            startOn = d,
            startTime = if (ovAllDay) None else ov.startTime,
            endTime = if (ovAllDay) None else ov.endTime,
            allDay = ovAllDay,
            timeZone = CalendarTimezone.validZone(ov.timeZone).getId,
            category = ov.category,
            rrule = Some(format(parsed)),
            wasDstGapAdjusted = false
          )
        }
    }

    (generated ++ overrideOccurrences).sortBy(o =>
      (o.startOn.toEpochDay, o.startTime.map(_.toSecondOfDay).getOrElse(-1))
    )
  }

  /** Compute the next valid occurrence `LocalDate` strictly after `currentDate` for recurring tasks (respecting
    * `COUNT`, `UNTIL`, and `exdates`).
    */
  def nextDateAfter(
      currentDate: LocalDate,
      rawRule: String,
      exdates: List[String] = Nil
  ): Option[LocalDate] =
    fromLegacyOrRRule(rawRule).toOption.flatMap { parsed =>
      // If COUNT=1, completing the first occurrence ends the series.
      if (parsed.count.contains(1)) None
      else {
        val exSet = exdates.flatMap(s => Try(LocalDate.parse(s.trim.take(10))).toOption).toSet
        val searchHorizon = currentDate.plusYears(8)
        val candidates = generateDates(
          currentDate,
          parsed.copy(count = parsed.count.map(_ + exSet.size + 1)),
          searchHorizon,
          maxGenerated = 500
        )
        candidates.find(d => d.isAfter(currentDate) && !exSet.contains(d))
      }
    }
}
