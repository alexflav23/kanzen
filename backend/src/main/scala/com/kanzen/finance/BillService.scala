package com.kanzen.finance

import java.time.{Instant, LocalDate, ZoneId, ZonedDateTime}
import scala.util.Try

/** F15 / Issue #31 — variance detection, schedule roll-forward, baseline recalibration after intentional edits, and
  * property-timezone date resolution.
  */
object BillService {
  val defaultThreshold: Double = 0.15

  val ValidCadences: Set[String] = Set("weekly", "monthly", "quarterly", "semi_annually", "annually")
  val ValidStatuses: Set[String] = Set("active", "paused", "cancelled")
  val ValidApplyScopes: Set[String] = Set("future_only", "include_pending")

  def variancePct(prevMinor: Long, currentMinor: Long): Double =
    if (prevMinor == 0L) 0.0 else (currentMinor - prevMinor).toDouble / prevMinor.toDouble

  def isVariance(prevMinor: Long, currentMinor: Long, threshold: Double = defaultThreshold): Boolean =
    math.abs(variancePct(prevMinor, currentMinor)) >= threshold

  /** Advance a recurring due date by `cycles` occurrences of `cadence` (clamping month-ends predictably). */
  def advanceDueDate(current: LocalDate, cadence: Option[String], cycles: Int = 1): LocalDate = {
    val n = math.max(1, cycles).toLong
    cadence.map(_.trim.toLowerCase).getOrElse("monthly") match {
      case "weekly" => current.plusWeeks(n)
      case "quarterly" => current.plusMonths(n * 3L)
      case "semi_annually" => current.plusMonths(n * 6L)
      case "annually" | "yearly" => current.plusYears(n)
      case _ => current.plusMonths(n)
    }
  }

  /** Recalibrate variance tracking baseline when a user intentionally edits `expected_amount_minor`.
    *
    * When the expected amount changes, `last_seen_minor` resets to `newAmountMinor` and `variance_flag` clears so the
    * next expected invoice at the updated price does NOT trigger a false-positive variance alarm, while a subsequent >=
    * threshold jump from `newAmountMinor` still triggers normally.
    */
  def recalibrateBaseline(
      oldAmountMinor: Long,
      newAmountMinor: Long,
      oldLastSeenMinor: Option[Long],
      oldPrevSeenMinor: Option[Long],
      oldVarianceFlag: Boolean
  ): (Option[Long], Option[Long], Boolean) =
    if (oldAmountMinor != newAmountMinor) {
      val prev = oldLastSeenMinor.orElse(Some(oldAmountMinor))
      (prev, Some(newAmountMinor), false)
    } else {
      (oldPrevSeenMinor, oldLastSeenMinor, oldVarianceFlag)
    }

  def resolveTimezoneForJurisdiction(jurisdiction: Option[String]): String =
    jurisdiction.map(_.trim.toLowerCase).getOrElse("") match {
      case "sg" | "singapore" => "Asia/Singapore"
      case "us" | "usa" | "united states" => "America/New_York"
      case "ch" | "switzerland" => "Europe/Zurich"
      case "ae" | "uae" | "dubai" => "Asia/Dubai"
      case _ => "Europe/London"
    }

  /** Compute the local calendar date at `instant` in the property's IANA timezone (`Europe/London` vs
    * `Asia/Singapore`).
    */
  def propertyLocalDate(instant: Instant, timezone: String): LocalDate = {
    val zone = Try(ZoneId.of(timezone.trim)).getOrElse(ZoneId.of("Europe/London"))
    ZonedDateTime.ofInstant(instant, zone).toLocalDate
  }
}
