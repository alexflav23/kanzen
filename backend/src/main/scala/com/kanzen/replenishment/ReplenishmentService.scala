package com.kanzen.replenishment

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Persisted purchase/restock observation within a single tenant (Issue #18). */
final case class PurchaseObservation(
    id: Option[UUID],
    purchasedOn: LocalDate,
    quantity: Double,
    excluded: Boolean = false,
    sourceType: String = "manual"
)

/** Structured, explainable evidence attached to every replenishment prediction (Issue #18 AC3). */
final case class ForecastEvidence(
    regime: String,
    sampleSize: Int,
    excludedCount: Int,
    observedIntervalsDays: List[Double],
    outlierIntervalsDays: List[Double],
    medianIntervalDays: Option[Double],
    weightedIntervalDays: Option[Double],
    lastPurchasedOn: Option[LocalDate],
    seasonalMonths: List[Int],
    seasonalNote: Option[String],
    outlierNote: Option[String],
    dismissalCount: Int,
    dismissalFactor: Double,
    explanation: String
)

/** Full cadence analysis result derived from a tenant's persisted history + feedback (Issue #18). */
final case class CadenceAnalysis(
    cadenceDays: Option[Double],
    predictedDueOn: Option[LocalDate],
    dueSoon: Boolean,
    confidence: Double,
    evidence: ForecastEvidence
)

/** F36 / Issue #18 — Consumption-rate analytics: learn explainable product purchase cadence from persisted tenant
  * history across sparse, irregular/outlier, seasonal, and user-corrected/dismissed regimes.
  */
object ReplenishmentService {

  /** Legacy helper preserved for caller-supplied date forecast compatibility. */
  def avgIntervalDays(sortedDates: List[LocalDate]): Option[Double] =
    if (sortedDates.size < 2) None
    else {
      val gaps = sortedDates.sliding(2).collect { case List(a, b) => ChronoUnit.DAYS.between(a, b).toDouble }.toList
      Some(gaps.sum / gaps.size)
    }

  def predictedNext(last: LocalDate, avgDays: Double): LocalDate =
    last.plusDays(math.max(1L, math.round(avgDays)))

  def dueSoon(predicted: LocalDate, asOf: LocalDate, leadDays: Int): Boolean =
    !predicted.isAfter(asOf.plusDays(leadDays.toLong))

  private def round2(d: Double): Double =
    BigDecimal(d).setScale(2, BigDecimal.RoundingMode.HALF_UP).toDouble

  def median(xs: List[Double]): Option[Double] =
    if (xs.isEmpty) None
    else {
      val s = xs.sorted
      val mid = s.size / 2
      if (s.size % 2 == 1) Some(s(mid))
      else Some((s(mid - 1) + s(mid)) / 2.0)
    }

  /** Trim extreme vacation/stockpile gaps via Median + MAD (Median Absolute Deviation) fence so a single 6-month gap
    * does not distort weekly/bi-weekly cadence even on 3-interval household histories.
    */
  def partitionOutliers(intervals: List[Double]): (List[Double], List[Double]) =
    if (intervals.size < 3) {
      if (intervals.size == 2) {
        val lo = intervals.min
        val hi = intervals.max
        if (lo > 0 && hi / lo >= 4.0) (List(lo), List(hi))
        else (intervals, Nil)
      } else (intervals, Nil)
    } else {
      val s = intervals.sorted
      val med = median(s).getOrElse(s.head)
      val absDevs = s.map(v => math.abs(v - med)).sorted
      val mad = median(absDevs).getOrElse(0.0)
      val robustSpread = math.max(1.0, 1.4826 * mad)
      val upperFence = math.max(med * 2.5, med + 3.5 * robustSpread)
      val lowerFence = math.max(1.0, math.min(med * 0.35, med - 3.5 * robustSpread))
      val (inliers, outliers) = intervals.partition(d => d >= lowerFence && d <= upperFence)
      if (inliers.nonEmpty) (inliers, outliers) else (intervals, Nil)
    }

  /** Detect concentrated seasonal purchasing (e.g. >= 80% of purchases across >= 180 days falling inside a contiguous
    * 3-month calendar window).
    */
  def detectSeasonalCluster(dates: List[LocalDate]): Option[(Int, Set[Int])] =
    if (dates.size < 4) None
    else {
      val spanDays = ChronoUnit.DAYS.between(dates.head, dates.last)
      if (spanDays < 180L) None
      else {
        val months = dates.map(_.getMonthValue)
        val windows = (1 to 12).map { start =>
          val w = Set(start, (start % 12) + 1, ((start + 1) % 12) + 1)
          val hits = months.count(w.contains)
          (start, w, hits)
        }
        val (bestStart, bestWindow, bestHits) = windows.maxBy(_._3)
        if (bestHits.toDouble / dates.size.toDouble >= 0.80) {
          val observedInWindow = months.filter(bestWindow.contains).toSet
          Some((bestStart, observedInWindow))
        } else None
      }
    }

  private def nextSeasonStart(after: LocalDate, startMonth: Int): LocalDate = {
    val thisYearStart = LocalDate.of(after.getYear, startMonth, 1)
    if (!thisYearStart.isBefore(after)) thisYearStart
    else LocalDate.of(after.getYear + 1, startMonth, 1)
  }

  private def recencyWeightedMean(xs: List[Double]): Double = {
    val indexed = xs.zipWithIndex
    val weightedSum = indexed.map { case (v, idx) => v * (1.0 + 0.15 * idx) }.sum
    val weightTotal = indexed.map { case (_, idx) => 1.0 + 0.15 * idx }.sum
    weightedSum / weightTotal
  }

  private def coefficientOfVariation(xs: List[Double]): Double =
    if (xs.size < 2) 0.0
    else {
      val mean = xs.sum / xs.size
      if (mean <= 0.0) 0.0
      else {
        val variance = xs.map(x => math.pow(x - mean, 2)).sum / xs.size
        math.sqrt(variance) / mean
      }
    }

  /** Compute explainable cadence, next due date, confidence (`0.0`–`1.0`), and structured evidence from persisted
    * tenant history.
    */
  def analyze(
      observations: List[PurchaseObservation],
      asOf: LocalDate,
      leadDays: Int = 7,
      manualCadenceDays: Option[Double] = None,
      overrideCadenceDays: Option[Double] = None,
      dismissalCount: Int = 0
  ): CadenceAnalysis = {
    val excludedCount = observations.count(_.excluded)
    val activeDates = observations
      .filterNot(_.excluded)
      .map(_.purchasedOn)
      .distinct
      .sorted

    val rawIntervals =
      if (activeDates.size < 2) Nil
      else
        activeDates
          .sliding(2)
          .collect { case List(a, b) => ChronoUnit.DAYS.between(a, b).toDouble }
          .filter(_ > 0.0)
          .toList

    val lastOpt = activeDates.lastOption
    val validOverride = overrideCadenceDays.filter(_ > 0.0)
    val validManual = manualCadenceDays.filter(_ > 0.0)
    val safeDismissals = math.max(0, dismissalCount)
    val dismissalFactor =
      if (safeDismissals == 0 || validOverride.isDefined) 1.0
      else round2(math.min(1.60, 1.0 + 0.15 * safeDismissals))

    // 1. Explicit user-corrected cadence takes top priority (deterministic tenant feedback)
    validOverride match {
      case Some(ov) =>
        val rawMed = median(rawIntervals).map(round2)
        val dueDate = lastOpt.map(l => predictedNext(l, ov)).orElse(Some(predictedNext(asOf, ov)))
        val due = dueDate.exists(d => dueSoon(d, asOf, leadDays))
        val ev = ForecastEvidence(
          regime = "user_corrected",
          sampleSize = activeDates.size,
          excludedCount = excludedCount,
          observedIntervalsDays = rawIntervals.map(round2),
          outlierIntervalsDays = Nil,
          medianIntervalDays = rawMed,
          weightedIntervalDays = Some(round2(ov)),
          lastPurchasedOn = lastOpt,
          seasonalMonths = Nil,
          seasonalNote = None,
          outlierNote = if (excludedCount > 0) Some(s"$excludedCount outlier purchase(s) excluded by user.") else None,
          dismissalCount = safeDismissals,
          dismissalFactor = 1.0,
          explanation = s"Using user-corrected cadence of ${round2(ov)} days (${activeDates.size} recorded purchases)."
        )
        CadenceAnalysis(Some(round2(ov)), dueDate, due, 0.90, ev)

      case None if rawIntervals.isEmpty =>
        // 2. Sparse history (< 2 distinct purchase dates): fall back to manual cadence or report insufficient_history
        validManual match {
          case Some(mc) =>
            val adjusted = round2(mc * dismissalFactor)
            val dueDate = lastOpt.map(l => predictedNext(l, adjusted))
            val due = dueDate.exists(d => dueSoon(d, asOf, leadDays))
            val conf = round2(math.max(0.15, (if (activeDates.size == 1) 0.35 else 0.20) - 0.05 * safeDismissals))
            val ev = ForecastEvidence(
              regime = "sparse_manual_fallback",
              sampleSize = activeDates.size,
              excludedCount = excludedCount,
              observedIntervalsDays = Nil,
              outlierIntervalsDays = Nil,
              medianIntervalDays = None,
              weightedIntervalDays = Some(adjusted),
              lastPurchasedOn = lastOpt,
              seasonalMonths = Nil,
              seasonalNote = None,
              outlierNote = None,
              dismissalCount = safeDismissals,
              dismissalFactor = dismissalFactor,
              explanation =
                s"Sparse purchase history (${activeDates.size} purchase); falling back to manual ${round2(mc)}-day cadence."
            )
            CadenceAnalysis(Some(adjusted), dueDate, due, conf, ev)

          case None =>
            val ev = ForecastEvidence(
              regime = "insufficient_history",
              sampleSize = activeDates.size,
              excludedCount = excludedCount,
              observedIntervalsDays = Nil,
              outlierIntervalsDays = Nil,
              medianIntervalDays = None,
              weightedIntervalDays = None,
              lastPurchasedOn = lastOpt,
              seasonalMonths = Nil,
              seasonalNote = None,
              outlierNote = None,
              dismissalCount = safeDismissals,
              dismissalFactor = dismissalFactor,
              explanation =
                s"Insufficient purchase history (${activeDates.size} persisted purchase(s); at least 2 needed to learn cadence)."
            )
            CadenceAnalysis(None, None, dueSoon = false, 0.0, ev)
        }

      case None =>
        // 3. Empirical history (>= 2 purchases): check seasonal clustering + trim irregular outliers
        val (inliers, outliers) = partitionOutliers(rawIntervals)
        val seasonalOpt = detectSeasonalCluster(activeDates)
        val trimmedMed = median(inliers).getOrElse(inliers.head)
        val recencyMean = recencyWeightedMean(inliers)
        val baseCadence = 0.60 * trimmedMed + 0.40 * recencyMean
        val effectiveCadence = round2(baseCadence * dismissalFactor)

        val lastDate = activeDates.last
        val rawPredicted = predictedNext(lastDate, effectiveCadence)

        val (finalPredicted, seasonalMonths, seasonalNote) = seasonalOpt match {
          case Some((startMonth, clusterMonths)) =>
            val windowMonths = Set(startMonth, (startMonth % 12) + 1, ((startMonth + 1) % 12) + 1)
            val monthNames = clusterMonths.toList.sorted.map(m => java.time.Month.of(m).name.take(3).capitalize)
            val predictedInWindow = windowMonths.contains(rawPredicted.getMonthValue)
            val finalDate =
              if (predictedInWindow) rawPredicted
              else nextSeasonStart(rawPredicted, startMonth)
            val note =
              s"Seasonal clustering detected in ${monthNames.mkString(", ")}; off-season intervals trimmed."
            (finalDate, clusterMonths.toList.sorted, Some(note))
          case None =>
            (rawPredicted, Nil, None)
        }

        val outlierNote =
          if (outliers.nonEmpty)
            Some(
              s"Trimmed ${outliers.size} irregular gap(s) (${outliers.map(d => s"${math.round(d)}d").mkString(", ")}) from cadence."
            )
          else if (excludedCount > 0)
            Some(s"Excluded $excludedCount user-flagged purchase event(s).")
          else None

        val regime =
          if (seasonalOpt.isDefined) "seasonal"
          else if (outliers.nonEmpty) "outlier_trimmed"
          else "regular"

        val cv = coefficientOfVariation(inliers)
        val sampleBase = math.min(0.85, 0.45 + 0.10 * inliers.size)
        val cvPenalty = math.min(0.35, cv * 0.40)
        val outlierPenalty = if (outliers.nonEmpty) 0.05 else 0.0
        val dismissalPenalty = 0.10 * safeDismissals
        val stabilityBonus = if (inliers.size >= 4 && cv < 0.15) 0.10 else 0.0
        val rawConf = sampleBase - cvPenalty - outlierPenalty - dismissalPenalty + stabilityBonus
        val confidence = round2(math.max(0.15, math.min(0.98, rawConf)))

        val due = dueSoon(finalPredicted, asOf, leadDays)
        val explanationParts = List(
          Some(
            s"Learned ${effectiveCadence}d cadence from ${activeDates.size} purchases (median ${round2(trimmedMed)}d)."
          ),
          outlierNote,
          seasonalNote,
          if (safeDismissals > 0)
            Some(s"Adapted by ${math.round((dismissalFactor - 1.0) * 100)}% after $safeDismissals prior dismissal(s).")
          else None
        ).flatten

        val ev = ForecastEvidence(
          regime = regime,
          sampleSize = activeDates.size,
          excludedCount = excludedCount,
          observedIntervalsDays = rawIntervals.map(round2),
          outlierIntervalsDays = outliers.map(round2),
          medianIntervalDays = Some(round2(trimmedMed)),
          weightedIntervalDays = Some(effectiveCadence),
          lastPurchasedOn = Some(lastDate),
          seasonalMonths = seasonalMonths,
          seasonalNote = seasonalNote,
          outlierNote = outlierNote,
          dismissalCount = safeDismissals,
          dismissalFactor = dismissalFactor,
          explanation = explanationParts.mkString(" ")
        )
        CadenceAnalysis(Some(effectiveCadence), Some(finalPredicted), due, confidence, ev)
    }
  }
}
