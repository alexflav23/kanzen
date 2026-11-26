package com.kanzen.fx

import java.time.{DayOfWeek, LocalDate, Month}

/** Issue #16 — UK/EU/US market-calendar awareness (weekends + major TARGET/LSE/NYSE closures) for classifying FX rate
  * and security quote observations into explicit freshness states: `fresh | weekend_carry | stale | unavailable`.
  */
object MarketCalendar {
  val Fresh = "fresh"
  val WeekendCarry = "weekend_carry"
  val Stale = "stale"
  val Unavailable = "unavailable"

  /** Anonymous Gregorian Easter Sunday computation (exact for modern Gregorian years). */
  def easterSunday(year: Int): LocalDate = {
    val a = year % 19
    val b = year / 100
    val c = year % 100
    val d = b / 4
    val e = b % 4
    val f = (b + 8) / 25
    val g = (b - f + 1) / 3
    val h = (19 * a + b - d - g + 15) % 30
    val i = c / 4
    val k = c % 4
    val l = (32 + 2 * e + 2 * i - h - k) % 7
    val m = (a + 11 * h + 22 * l) / 451
    val month = (h + l - 7 * m + 114) / 31
    val day = ((h + l - 7 * m + 114) % 31) + 1
    LocalDate.of(year, month, day)
  }

  def isMarketHoliday(d: LocalDate): Boolean = {
    val fixed =
      (d.getMonth == Month.JANUARY && d.getDayOfMonth == 1) ||
        (d.getMonth == Month.DECEMBER && (d.getDayOfMonth == 25 || d.getDayOfMonth == 26))
    if (fixed) true
    else {
      val easter = easterSunday(d.getYear)
      val goodFriday = easter.minusDays(2)
      val easterMonday = easter.plusDays(1)
      d == goodFriday || d == easterMonday
    }
  }

  def isWeekend(d: LocalDate): Boolean =
    d.getDayOfWeek == DayOfWeek.SATURDAY || d.getDayOfWeek == DayOfWeek.SUNDAY

  def isMarketBusinessDay(d: LocalDate): Boolean =
    !isWeekend(d) && !isMarketHoliday(d)

  def latestMarketBusinessDayOnOrBefore(d: LocalDate): LocalDate = {
    var cur = d
    while (!isMarketBusinessDay(cur)) {
      cur = cur.minusDays(1)
    }
    cur
  }

  /** Classify an observation's `effectiveDate` relative to `asOf`:
    *   - `None` -> `unavailable` (never fabricated)
    *   - `effectiveDate >= asOf` -> `fresh`
    *   - `asOf` is a weekend/holiday and `effectiveDate == latestMarketBusinessDayOnOrBefore(asOf)` -> `weekend_carry`
    *   - older observation -> `stale`
    */
  def freshness(effectiveDateOpt: Option[LocalDate], asOf: LocalDate): String =
    effectiveDateOpt match {
      case None => Unavailable
      case Some(eff) if !eff.isBefore(asOf) => Fresh
      case Some(eff) if !isMarketBusinessDay(asOf) && eff == latestMarketBusinessDayOnOrBefore(asOf) =>
        WeekendCarry
      case Some(_) => Stale
    }

  private def rank(state: String): Int = state match {
    case Fresh => 0
    case WeekendCarry => 1
    case Stale => 2
    case _ => 3
  }

  def combineFreshness(a: String, b: String): String =
    if (rank(a) >= rank(b)) a else b
}
