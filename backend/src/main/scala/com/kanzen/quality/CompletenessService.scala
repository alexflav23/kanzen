package com.kanzen.quality

import io.circe.Json

import java.util.UUID

/** F23 / #29 — per-asset completeness score (0–100), schema-drift (`unknown_key`) detection, and explainable duplicate
  * + valuation/cost anomaly heuristics.
  */
object CompletenessService {
  final case class Checks(hasPhoto: Boolean, hasCategory: Boolean, hasLocation: Boolean, hasProof: Boolean)

  final case class AssetCandidate(
      id: UUID,
      title: String,
      maker: Option[String],
      categoryId: Option[UUID],
      attributes: Json
  )

  final case class DuplicateFinding(
      assetId: UUID,
      duplicateAssetId: UUID,
      duplicateAssetTitle: String,
      matchedOn: List[String],
      similarityScore: Double,
      severity: String,
      explanation: String
  )

  final case class AssetFinancialSnapshot(
      id: UUID,
      title: String,
      categoryId: Option[UUID],
      acquisitionCostMinor: Option[Long],
      acquisitionCurrency: Option[String],
      latestMarketValueMinor: Option[Long]
  )

  final case class AnomalyFinding(
      assetId: UUID,
      reasons: List[String],
      severity: String,
      explanation: String,
      categoryMedianMinor: Option[Long]
  )

  private def flags(c: Checks): List[(String, Boolean)] =
    List("photo" -> c.hasPhoto, "category" -> c.hasCategory, "location" -> c.hasLocation, "proof" -> c.hasProof)

  def score(c: Checks): Int = {
    val f = flags(c)
    (f.count(_._2) * 100) / f.size
  }

  def missing(c: Checks): List[String] = flags(c).collect { case (k, false) => k }

  def normalizeToken(s: String): String =
    s.toLowerCase.replaceAll("[^a-z0-9]+", " ").trim.replaceAll("\\s+", " ")

  private def normalizeIdCode(s: String): String =
    s.toUpperCase.replaceAll("[^A-Z0-9]+", "").trim

  /** Returns sorted list of attribute keys present in `attrs` that are not declared in `allowedKeys`. */
  def unknownKeys(attrs: Json, allowedKeys: Set[String]): List[String] =
    attrs.asObject match {
      case None => Nil
      case Some(obj) =>
        obj.keys.map(_.trim).filter(k => k.nonEmpty && !allowedKeys.contains(k)).toList.distinct.sorted
    }

  private def extractAttrString(attrs: Json, key: String): Option[String] =
    attrs.hcursor.get[String](key).toOption.map(_.trim).filter(_.nonEmpty)

  /** Deterministic, explainable duplicate detection over ordered candidates (oldest/canonical first). */
  def detectDuplicates(candidates: List[AssetCandidate]): List[DuplicateFinding] = {
    val findings = scala.collection.mutable.ListBuffer.empty[DuplicateFinding]
    val indexed = candidates.zipWithIndex
    indexed.foreach { case (cur, idx) =>
      val earlier = candidates.take(idx)
      val curSerial = extractAttrString(cur.attributes, "serial").map(normalizeIdCode).filter(_.length >= 4)
      val curVin = extractAttrString(cur.attributes, "vin").map(normalizeIdCode).filter(_.length >= 5)
      val curReg = extractAttrString(cur.attributes, "registration").map(normalizeIdCode).filter(_.length >= 4)
      val curTitle = normalizeToken(cur.title)
      val curMaker = cur.maker.map(normalizeToken).filter(_.nonEmpty)

      val idMatch = earlier.flatMap { prev =>
        val prevSerial = extractAttrString(prev.attributes, "serial").map(normalizeIdCode).filter(_.length >= 4)
        val prevVin = extractAttrString(prev.attributes, "vin").map(normalizeIdCode).filter(_.length >= 5)
        val prevReg = extractAttrString(prev.attributes, "registration").map(normalizeIdCode).filter(_.length >= 4)
        val matched = List(
          if (curSerial.isDefined && curSerial == prevSerial) Some("serial") else None,
          if (curVin.isDefined && curVin == prevVin) Some("vin") else None,
          if (curReg.isDefined && curReg == prevReg) Some("registration") else None
        ).flatten
        if (matched.nonEmpty)
          Some(
            DuplicateFinding(
              assetId = cur.id,
              duplicateAssetId = prev.id,
              duplicateAssetTitle = prev.title,
              matchedOn = matched,
              similarityScore = 0.99,
              severity = "high",
              explanation = s"Matches existing asset '${prev.title}' on unique identifier (${matched.mkString(", ")})."
            )
          )
        else None
      }.headOption

      idMatch match {
        case Some(found) => findings += found
        case None if curTitle.length >= 3 =>
          earlier
            .find { prev =>
              val prevTitle = normalizeToken(prev.title)
              val prevMaker = prev.maker.map(normalizeToken).filter(_.nonEmpty)
              prevTitle == curTitle && (curMaker == prevMaker)
            }
            .foreach { prev =>
              val matched =
                if (curMaker.isDefined) List("normalized_title", "maker")
                else List("normalized_title")
              val sim = if (curMaker.isDefined) 0.94 else 0.86
              findings += DuplicateFinding(
                assetId = cur.id,
                duplicateAssetId = prev.id,
                duplicateAssetTitle = prev.title,
                matchedOn = matched,
                similarityScore = sim,
                severity = if (curMaker.isDefined) "high" else "medium",
                explanation = curMaker match {
                  case Some(m) =>
                    s"Matches existing asset '${prev.title}' (maker '${cur.maker.getOrElse(m)}') on normalized title and maker."
                  case None =>
                    s"Matches existing asset '${prev.title}' on normalized title."
                }
              )
            }
        case _ => ()
      }
    }
    findings.toList
  }

  /** Explainable cost & valuation anomaly detection across tenant assets. */
  def detectAnomalies(assets: List[AssetFinancialSnapshot]): List[AnomalyFinding] = {
    // Compute per-(category, currency) median positive acquisition cost when >= 3 peers exist
    val medians: Map[(UUID, String), Long] = assets
      .flatMap { a =>
        for {
          cat <- a.categoryId
          cost <- a.acquisitionCostMinor if cost > 0L
          ccy <- a.acquisitionCurrency.map(_.trim.toUpperCase) if ccy.length == 3
        } yield (cat, ccy) -> cost
      }
      .groupMap(_._1)(_._2)
      .collect {
        case (k, costs) if costs.size >= 3 =>
          val sorted = costs.sorted
          val mid = sorted(sorted.size / 2)
          k -> mid
      }

    assets.flatMap { a =>
      val reasons = scala.collection.mutable.ListBuffer.empty[(String, String, String, Option[Long])]

      a.acquisitionCostMinor.foreach { cost =>
        if (cost < 0L) {
          reasons += (("negative_cost", "high", s"Acquisition cost is negative ($cost minor units).", None))
        } else if (cost > 0L && !a.acquisitionCurrency.exists(c => c.trim.length == 3)) {
          reasons += (
            (
              "missing_currency",
              "medium",
              s"Acquisition cost ($cost minor units) is missing a valid 3-letter ISO currency code.",
              None
            )
          )
        }
      }

      for {
        cat <- a.categoryId
        cost <- a.acquisitionCostMinor if cost >= 1000000L
        ccy <- a.acquisitionCurrency.map(_.trim.toUpperCase) if ccy.length == 3
        med <- medians.get((cat, ccy)) if med > 0L && cost > med * 20L
      } {
        reasons += (
          (
            "category_cost_outlier",
            "medium",
            s"Acquisition cost ($cost $ccy minor) exceeds 20x category median ($med $ccy minor).",
            Some(med)
          )
        )
      }

      a.latestMarketValueMinor.foreach { mv =>
        if (mv < 0L) {
          reasons += (("negative_valuation", "high", s"Latest market valuation is negative ($mv minor units).", None))
        } else {
          a.acquisitionCostMinor.filter(_ >= 500000L).foreach { cost =>
            if (mv > 0L && mv * 20L < cost) {
              reasons += (
                (
                  "valuation_divergence",
                  "medium",
                  s"Market valuation ($mv minor) is less than 5% of acquisition cost ($cost minor).",
                  None
                )
              )
            }
          }
        }
      }

      if (reasons.isEmpty) None
      else {
        val sev = if (reasons.exists(_._2 == "high")) "high" else "medium"
        val medOpt = reasons.flatMap(_._4).headOption
        Some(
          AnomalyFinding(
            assetId = a.id,
            reasons = reasons.map(_._1).toList,
            severity = sev,
            explanation = reasons.map(_._3).mkString(" "),
            categoryMedianMinor = medOpt
          )
        )
      }
    }
  }
}
