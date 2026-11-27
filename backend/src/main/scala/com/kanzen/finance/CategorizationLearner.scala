package com.kanzen.finance

import cats.syntax.all._
import com.kanzen.receipt.{MerchantCategoryHint, ReceiptRepo, ReceiptService}
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.Instant
import java.util.UUID

final case class CategoryRule(
    id: UUID,
    tenantId: UUID,
    patternKind: String,
    normalizedPattern: String,
    displayPattern: String,
    categoryId: Option[UUID],
    categoryLabel: String,
    confirmationCount: Int,
    correctionCount: Int,
    lastTxId: Option[UUID],
    updatedBy: Option[UUID],
    updatedAt: Instant
)

final case class CategorySuggestion(
    categoryId: Option[UUID],
    categoryLabel: String,
    confidence: Int,
    ruleKind: String,
    matchedPattern: String,
    confirmationCount: Int,
    explanation: String
)

final case class CategorizeOutcome(
    txId: UUID,
    rule: CategoryRule,
    wasCorrection: Boolean,
    previousCategory: Option[String]
)

/** Issue #19 — Explainable, strictly tenant-scoped categorization learning (`category_rules` +
  * `merchant_category_hints`).
  *
  * Confirmed or corrected categorizations update ONLY `tenantId`'s rules and never leak across workspaces.
  */
object CategorizationLearner {

  val ValidPatternKinds: Set[String] = Set("merchant", "description_prefix", "exact_description")

  private val ruleCols =
    fr"""id, tenant_id, pattern_kind, normalized_pattern, display_pattern, category_id, category_label,
         confirmation_count, correction_count, last_tx_id, updated_by, updated_at"""

  def normalizePattern(raw: String): String =
    ReceiptService.normalizeMerchant(raw)

  /** Extract a canonical merchant display stem from raw bank statement text when `merchant` column is absent. */
  def extractMerchantDisplayFromDescription(description: String): String = {
    val cleaned = description.trim
      .replaceAll("(?i)^(card payment to|faster payment to|direct debit to|pos)\\s+", "")
      .takeWhile(c => !c.isDigit)
      .trim
    val tokens = cleaned.split("\\s+").filter(_.nonEmpty)
    if (tokens.length >= 3 && (tokens(1) == "&" || tokens(1).equalsIgnoreCase("and")))
      tokens.take(3).mkString(" ")
    else if (tokens.nonEmpty && tokens(0).replaceAll("[^A-Za-z0-9]", "").length >= 4)
      tokens(0)
    else if (tokens.length >= 2)
      tokens.take(2).mkString(" ")
    else cleaned
  }

  /** Extract a stable leading merchant/counterparty prefix from raw statement text (stripping trailing digits, refs,
    * dates).
    */
  def extractDescriptionPrefix(description: String): String = {
    val cleaned = description.trim
      .replaceAll("(?i)\\b(card payment to|faster payment to|direct debit to|pos|ref[:\\s].*)$", "")
      .takeWhile(c => !c.isDigit)
      .trim
    val candidate = if (cleaned.length >= 3) cleaned else description.trim
    normalizePattern(candidate).split("\\s+").take(3).mkString(" ").trim
  }

  def formatRuleExplanation(rule: CategoryRule): String = {
    val label = rule.displayPattern.trim.toUpperCase
    val n = rule.confirmationCount
    val noun = if (n == 1) "categorization" else "categorizations"
    rule.patternKind match {
      case "merchant" =>
        s"Matched $n prior confirmed $noun of '$label' -> ${rule.categoryLabel} in this workspace"
      case "description_prefix" =>
        s"Matched description prefix '$label' -> ${rule.categoryLabel} ($n prior confirmed $noun in this workspace)"
      case _ =>
        s"Matched exact description '$label' -> ${rule.categoryLabel} ($n prior confirmed $noun in this workspace)"
    }
  }

  def formatHintExplanation(hint: MerchantCategoryHint): String = {
    val label = hint.displayMerchant.getOrElse(hint.normalizedMerchant).trim.toUpperCase
    val n = hint.confirmationCount
    val noun = if (n == 1) "confirmation" else "confirmations"
    s"Matched $n prior receipt/merchant $noun of '$label' -> ${hint.category} in this workspace"
  }

  /** Pure ranker over a single tenant's pre-loaded `category_rules` and `merchant_category_hints`. */
  def suggestFromTenantRules(
      merchant: Option[String],
      description: Option[String],
      rules: List[CategoryRule],
      hints: List[MerchantCategoryHint]
  ): Option[CategorySuggestion] = {
    val normMerchant = merchant.map(normalizePattern).filter(_.nonEmpty)
    val normDesc = description.map(normalizePattern).filter(_.nonEmpty)
    val normPrefix = description.map(extractDescriptionPrefix).filter(_.nonEmpty)

    val exactDescMatch = normDesc.flatMap { nd =>
      rules.find(r => r.patternKind == "exact_description" && r.normalizedPattern == nd)
    }

    val merchantRuleMatch = normMerchant
      .orElse(normPrefix)
      .flatMap { nm =>
        rules
          .filter(r =>
            r.patternKind == "merchant" &&
              (r.normalizedPattern == nm ||
                (r.normalizedPattern.length >= 4 && nm.contains(r.normalizedPattern)) ||
                (nm.length >= 4 && r.normalizedPattern.contains(nm)))
          )
          .sortBy(r => (-r.confirmationCount, -r.normalizedPattern.length))
          .headOption
      }
      .orElse {
        normDesc.flatMap { nd =>
          rules
            .filter(r =>
              r.patternKind == "merchant" && r.normalizedPattern.length >= 4 && nd.contains(r.normalizedPattern)
            )
            .sortBy(r => (-r.confirmationCount, -r.normalizedPattern.length))
            .headOption
        }
      }

    val prefixRuleMatch = normPrefix.orElse(normDesc).flatMap { np =>
      rules
        .filter(r =>
          r.patternKind == "description_prefix" && r.normalizedPattern.nonEmpty && np.startsWith(r.normalizedPattern)
        )
        .sortBy(r => (-r.confirmationCount, -r.normalizedPattern.length))
        .headOption
    }

    val chosenRule = exactDescMatch.orElse(merchantRuleMatch).orElse(prefixRuleMatch)

    chosenRule match {
      case Some(rule) =>
        val conf = math.min(98, 70 + math.min(rule.confirmationCount, 7) * 4)
        Some(
          CategorySuggestion(
            categoryId = rule.categoryId,
            categoryLabel = rule.categoryLabel,
            confidence = conf,
            ruleKind = s"learned_${rule.patternKind}_rule",
            matchedPattern = rule.displayPattern,
            confirmationCount = rule.confirmationCount,
            explanation = formatRuleExplanation(rule)
          )
        )
      case None =>
        val hintMatch = normMerchant
          .orElse(normPrefix)
          .orElse(normDesc)
          .flatMap { probe =>
            hints
              .filter(h =>
                h.normalizedMerchant == probe ||
                  (h.normalizedMerchant.length >= 4 && probe.contains(h.normalizedMerchant))
              )
              .sortBy(h => (-h.confirmationCount, -h.normalizedMerchant.length))
              .headOption
          }
        hintMatch.map { h =>
          val conf = math.min(90, 65 + math.min(h.confirmationCount, 5) * 5)
          CategorySuggestion(
            categoryId = None,
            categoryLabel = h.category,
            confidence = conf,
            ruleKind = "merchant_ocr_hint",
            matchedPattern = h.displayMerchant.getOrElse(h.normalizedMerchant),
            confirmationCount = h.confirmationCount,
            explanation = formatHintExplanation(h)
          )
        }
    }
  }

  def listRules(tenantId: UUID): ConnectionIO[List[CategoryRule]] =
    (fr"select" ++ ruleCols ++ fr"from category_rules where tenant_id = $tenantId order by confirmation_count desc, updated_at desc")
      .query[CategoryRule]
      .to[List]

  /** Confirm or correct a transaction's categorization and update ONLY `tenantId`'s learned rules.
    *
    * Returns `Left("not_found")` when the transaction or category does not exist in `tenantId`, or
    * `Left("bad_request:...")` on invalid inputs.
    */
  def confirmOrCorrect(
      tenantId: UUID,
      txId: UUID,
      categoryId: Option[UUID],
      categoryLabel: String,
      patternKindOpt: Option[String],
      actorId: UUID
  ): ConnectionIO[Either[String, CategorizeOutcome]] = {
    val cleanLabel = categoryLabel.trim
    val patternKind = patternKindOpt.map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("merchant")
    if (cleanLabel.isEmpty) {
      ("bad_request:categoryLabel is required": String).asLeft[CategorizeOutcome].pure[ConnectionIO]
    } else if (!ValidPatternKinds.contains(patternKind)) {
      (s"bad_request:patternKind must be one of ${ValidPatternKinds.mkString(", ")}": String)
        .asLeft[CategorizeOutcome]
        .pure[ConnectionIO]
    } else {
      for {
        txOpt <-
          sql"""select merchant, description, category_label
                from bank_transactions
                where id = $txId and tenant_id = $tenantId"""
            .query[(Option[String], Option[String], Option[String])]
            .option
        catValid <- categoryId.fold(true.pure[ConnectionIO]) { cid =>
          sql"select exists(select 1 from categories where id = $cid and tenant_id = $tenantId and deleted_at is null)"
            .query[Boolean]
            .unique
        }
        res <- (txOpt, catValid) match {
          case (None, _) => ("not_found": String).asLeft[CategorizeOutcome].pure[ConnectionIO]
          case (_, false) => ("not_found": String).asLeft[CategorizeOutcome].pure[ConnectionIO]
          case (Some((merchantOpt, descOpt, prevTxCat)), true) =>
            val rawDisplay = patternKind match {
              case "merchant" =>
                merchantOpt
                  .map(_.trim)
                  .filter(_.nonEmpty)
                  .orElse(descOpt.map(extractMerchantDisplayFromDescription).filter(_.nonEmpty))
                  .orElse(descOpt.map(_.trim).filter(_.nonEmpty))
                  .getOrElse("unknown")
              case "description_prefix" =>
                descOpt
                  .orElse(merchantOpt)
                  .map(d => d.trim.split("\\s+").take(3).mkString(" "))
                  .filter(_.nonEmpty)
                  .getOrElse("unknown")
              case _ =>
                descOpt.orElse(merchantOpt).map(_.trim).filter(_.nonEmpty).getOrElse("unknown")
            }
            val normPattern = patternKind match {
              case "description_prefix" => extractDescriptionPrefix(rawDisplay)
              case _ => normalizePattern(rawDisplay)
            }
            if (normPattern.isEmpty) {
              ("bad_request:Transaction has no merchant or description text to learn from": String)
                .asLeft[CategorizeOutcome]
                .pure[ConnectionIO]
            } else {
              for {
                existingRule <- (fr"select" ++ ruleCols ++ fr"""from category_rules
                                  where tenant_id = $tenantId
                                    and pattern_kind = $patternKind
                                    and normalized_pattern = $normPattern""")
                  .query[CategoryRule]
                  .option
                wasCorrection = existingRule.exists(!_.categoryLabel.equalsIgnoreCase(cleanLabel)) ||
                  prevTxCat.exists(prev => prev.trim.nonEmpty && !prev.equalsIgnoreCase(cleanLabel))
                previousCat = existingRule.map(_.categoryLabel).orElse(prevTxCat)
                rule <- existingRule match {
                  case None =>
                    (fr"""insert into category_rules (
                            tenant_id, pattern_kind, normalized_pattern, display_pattern,
                            category_id, category_label, confirmation_count, correction_count,
                            last_tx_id, updated_by, updated_at
                          )
                          values (
                            $tenantId, $patternKind, $normPattern, $rawDisplay,
                            $categoryId, $cleanLabel, 1, ${if (wasCorrection) 1 else 0},
                            $txId, $actorId, now()
                          )
                          returning""" ++ ruleCols).query[CategoryRule].unique
                  case Some(er) if er.categoryLabel.equalsIgnoreCase(cleanLabel) =>
                    (fr"""update category_rules
                          set display_pattern = $rawDisplay,
                              category_id = coalesce($categoryId, category_id),
                              category_label = $cleanLabel,
                              confirmation_count = confirmation_count + 1,
                              last_tx_id = $txId,
                              updated_by = $actorId,
                              updated_at = now()
                          where id = ${er.id} and tenant_id = $tenantId
                          returning""" ++ ruleCols).query[CategoryRule].unique
                  case Some(er) =>
                    (fr"""update category_rules
                          set display_pattern = $rawDisplay,
                              category_id = $categoryId,
                              category_label = $cleanLabel,
                              confirmation_count = 1,
                              correction_count = correction_count + 1,
                              last_tx_id = $txId,
                              updated_by = $actorId,
                              updated_at = now()
                          where id = ${er.id} and tenant_id = $tenantId
                          returning""" ++ ruleCols).query[CategoryRule].unique
                }
                _ <-
                  sql"""update bank_transactions
                        set category_id = $categoryId,
                            category_label = $cleanLabel,
                            updated_at = now()
                        where id = $txId and tenant_id = $tenantId""".update.run
                _ <-
                  if (wasCorrection)
                    sql"""insert into merchant_category_hints (
                            tenant_id, normalized_merchant, display_merchant, category, confirmation_count, updated_by, updated_at
                          )
                          values ($tenantId, $normPattern, ${Some(rawDisplay)}, $cleanLabel, 1, $actorId, now())
                          on conflict (tenant_id, normalized_merchant) do update set
                            display_merchant = excluded.display_merchant,
                            category = excluded.category,
                            confirmation_count = 1,
                            updated_by = excluded.updated_by,
                            updated_at = now()""".update.run.void
                  else
                    ReceiptRepo.upsertMerchantHint(tenantId, rawDisplay, cleanLabel, actorId).void
              } yield CategorizeOutcome(txId, rule, wasCorrection, previousCat).asRight[String]
            }
        }
      } yield res
    }
  }
}
