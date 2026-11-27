package com.kanzen.nl

import java.time.{DayOfWeek, LocalDate}
import java.time.temporal.TemporalAdjusters
import scala.util.Try

/** F32 / Issue #17 — Natural-language intent translation + deterministic guarded mutation validation.
  *
  * Security invariants:
  *   - Never emits raw SQL.
  *   - Financial/payment/ledger/asset-deletion mutations are categorically refused (`ForbiddenMutationIntent`).
  *   - Operational mutation intents (`ProposeTaskIntent`, `ProposeListItemIntent`) never auto-execute on query; they
  *     produce validated `nl_action_proposals` requiring explicit human confirmation (`POST
  *     /api/nl/proposals/:id/confirm`).
  */
object NlQueryService {
  private val mutationKeywords = Set("insert", "update", "delete", "drop", "alter", "truncate", "create")

  def isReadOnly(sql: String): Boolean = {
    val lower = sql.toLowerCase
    mutationKeywords.forall(k => !lower.contains(k))
  }

  sealed trait Intent extends Product with Serializable
  final case class CountIntent(entity: String, filter: Option[String]) extends Intent
  final case class ListIntent(category: Option[String]) extends Intent
  final case class LastPurchaseIntent(category: String) extends Intent
  final case class WhereIsIntent(keyword: String) extends Intent
  final case class CategoryValueIntent(category: String) extends Intent
  final case class ValueByCategoryIntent() extends Intent
  final case class SpendIntent(category: Option[String], months: Int) extends Intent
  final case class DueSoonIntent(days: Int) extends Intent
  final case class ServiceDueIntent(keyword: String) extends Intent
  final case class InsuranceAmountIntent(keyword: String) extends Intent
  final case class LastActivityIntent(keyword: String) extends Intent

  // Issue #17 — Guarded natural-language action proposal intents (never execute during /api/nl/query)
  final case class ProposeTaskIntent(
      title: String,
      dueOn: Option[LocalDate],
      priority: String
  ) extends Intent

  final case class ProposeListItemIntent(
      itemName: String,
      qty: Int,
      listHint: String
  ) extends Intent

  final case class ForbiddenMutationIntent(reason: String) extends Intent
  final case class Unknown(prompt: String) extends Intent

  trait IntentParser {
    def parse(prompt: String): cats.effect.IO[Intent]
  }

  object DeterministicIntentParser extends IntentParser {
    def parse(prompt: String): cats.effect.IO[Intent] = cats.effect.IO.pure(translate(prompt))
  }

  private val assetCats = List("guitar", "watch", "shoe", "painting", "art", "vehicle", "car", "wine")
  private val spendCats =
    List("maintenance", "cleaning", "household", "utilities", "insurance", "groceries", "travel", "staff")

  private def firstIn(p: String, words: List[String]): Option[String] = words.find(p.contains)

  private def months(p: String): Int =
    if (p.contains("this month") || p.contains("last month")) 1 else if (p.contains("quarter")) 3 else 12

  private def days(p: String): Int =
    if (p.contains("today")) 1 else if (p.contains("week")) 7 else 30

  private val dayMap: List[(String, DayOfWeek)] = List(
    "monday" -> DayOfWeek.MONDAY,
    "tuesday" -> DayOfWeek.TUESDAY,
    "wednesday" -> DayOfWeek.WEDNESDAY,
    "thursday" -> DayOfWeek.THURSDAY,
    "friday" -> DayOfWeek.FRIDAY,
    "saturday" -> DayOfWeek.SATURDAY,
    "sunday" -> DayOfWeek.SUNDAY
  )

  def parseDueDate(raw: String, today: LocalDate = LocalDate.now()): (String, Option[LocalDate]) = {
    val lower = raw.toLowerCase
    val isoRegex = "\\b(\\d{4}-\\d{2}-\\d{2})\\b".r
    isoRegex.findFirstMatchIn(lower) match {
      case Some(m) =>
        val parsed = Try(LocalDate.parse(m.group(1))).toOption
        val cleaned = (raw.substring(0, m.start) + raw.substring(m.end)).replaceAll("(?i)\\b(on|by|due)\\s*$", "").trim
        return (cleaned, parsed)
      case None => ()
    }

    val inDaysRegex = "(?i)\\bin\\s+(\\d{1,3})\\s+days?\\b".r
    inDaysRegex.findFirstMatchIn(raw) match {
      case Some(m) =>
        val n = m.group(1).toInt
        val cleaned = (raw.substring(0, m.start) + raw.substring(m.end)).trim
        return (cleaned, Some(today.plusDays(n.toLong)))
      case None => ()
    }

    if (lower.contains("tomorrow")) {
      val cleaned = raw.replaceAll("(?i)\\b(by\\s+|on\\s+|due\\s+)?tomorrow\\b", "").trim
      return (cleaned, Some(today.plusDays(1)))
    }
    if (lower.contains("today")) {
      val cleaned = raw.replaceAll("(?i)\\b(by\\s+|on\\s+|due\\s+)?today\\b", "").trim
      return (cleaned, Some(today))
    }

    dayMap
      .collectFirst {
        case (dName, dow) if lower.contains(s"next $dName") || lower.endsWith(s"on $dName") || lower.endsWith(dName) =>
          val pattern = s"(?i)\\b(on\\s+|by\\s+|due\\s+)?(next\\s+|this\\s+)?$dName\\b"
          val cleaned = raw.replaceAll(pattern, "").trim
          val target = today.`with`(TemporalAdjusters.next(dow))
          (cleaned, Some(target))
      }
      .getOrElse((raw.trim, None))
  }

  private def inferPriority(title: String): String = {
    val l = title.toLowerCase
    if (l.contains("urgent") || l.contains("emergency") || l.contains("gas leak")) "urgent"
    else if (
      l.contains("boiler") || l.contains("leak") || l.contains("repair") || l.contains("fix") || l.contains("safety")
    ) "high"
    else "normal"
  }

  private val createTaskPattern =
    "(?i)^(?:please\\s+)?(?:create|add|schedule|open|make)\\s+(?:a\\s+|an\\s+|new\\s+)?(?:urgent\\s+|high-priority\\s+)?task\\s*(?:to|for|:|-)?\\s+(.+)$".r
  private val remindTaskPattern =
    "(?i)^(?:please\\s+)?remind\\s+me\\s+to\\s+(.+)$".r
  private val addToListPattern =
    "(?i)^(?:please\\s+)?(?:add|put)\\s+(.+?)\\s+(?:to|on|onto|into)\\s+(?:the\\s+|my\\s+|our\\s+)?(.+?)\\s*(?:shopping\\s+)?list[.?!]*$".r

  private def parseActionIntent(prompt: String): Option[Intent] = {
    val trimmed = prompt.trim.stripSuffix(".").stripSuffix("!").trim
    val lower = trimmed.toLowerCase

    // Hard house-rule guard: Kanzen never moves money or executes bank/wire/trade commands
    if (
      (lower.startsWith("transfer ") || lower.startsWith("wire ") || lower.startsWith("pay ") ||
        lower.startsWith("send £") || lower.startsWith("buy shares") || lower.startsWith("sell shares")) &&
      !lower.contains("?")
    ) {
      return Some(
        ForbiddenMutationIntent(
          "Kanzen never moves money, executes payments, or places trades. Financial records are read-only or recorded manually."
        )
      )
    }

    trimmed match {
      case addToListPattern(rawItem, rawList) =>
        val qtyRegex = "^(\\d{1,3})\\s+(?:x\\s+|cases?\\s+of\\s+|bottles?\\s+of\\s+|packs?\\s+of\\s+)?(.+)$".r
        val (qty, itemName) = rawItem.trim match {
          case qtyRegex(n, rest) => (math.max(1, n.toInt), rest.trim)
          case other => (1, other.stripPrefix("some ").trim)
        }
        val listHint = rawList.trim.replaceAll("(?i)\\s*shopping$", "").trim
        if (itemName.nonEmpty && listHint.nonEmpty) Some(ProposeListItemIntent(itemName, qty, listHint))
        else None

      case createTaskPattern(rest) =>
        val (cleanTitle, dueOpt) = parseDueDate(rest)
        val finalTitle = cleanTitle.stripSuffix(".").trim
        if (finalTitle.length >= 2)
          Some(ProposeTaskIntent(finalTitle.capitalize, dueOpt, inferPriority(prompt)))
        else None

      case remindTaskPattern(rest) =>
        val (cleanTitle, dueOpt) = parseDueDate(rest)
        val finalTitle = cleanTitle.stripSuffix(".").trim
        if (finalTitle.length >= 2)
          Some(ProposeTaskIntent(finalTitle.capitalize, dueOpt, inferPriority(prompt)))
        else None

      case _ => None
    }
  }

  def translate(prompt: String): Intent = {
    parseActionIntent(prompt) match {
      case Some(act) => return act
      case None => ()
    }

    val p = prompt.toLowerCase
    if (p.contains("how many")) CountIntent("asset", firstIn(p, assetCats))
    else if (p.contains("when did i last buy") || p.contains("last buy") || p.contains("last purchase"))
      LastPurchaseIntent(firstIn(p, assetCats).getOrElse("asset"))
    else if (
      p.contains("do i own") || p.contains("do i have") || p.contains("list my") || p.contains("show my") ||
      ((p.startsWith("what") || p.startsWith("which")) && (p.contains("own") || p.contains("have")))
    )
      ListIntent(firstIn(p, assetCats))
    else if (p.contains("service") && !p.contains("spend") && !p.contains("spent"))
      ServiceDueIntent(subject(p))
    else if (
      (p.contains("insurance") || p.contains("insured") || p.contains("policy")) &&
      !p.contains("spend") && !p.contains("spent")
    )
      InsuranceAmountIntent(subject(p))
    else if (isLastActivity(p)) LastActivityIntent(subject(p))
    else if (p.contains("where is") || p.contains("where are") || p.contains("where's"))
      WhereIsIntent(firstIn(p, assetCats).orElse(keywordAfterWhere(p)).getOrElse(""))
    else if (p.contains("worth") || p.contains("value"))
      firstIn(p, assetCats) match {
        case Some(cat) => CategoryValueIntent(cat)
        case None => ValueByCategoryIntent()
      }
    else if (p.contains("spend") || p.contains("spent") || p.contains("how much"))
      SpendIntent(firstIn(p, spendCats), months(p))
    else if (p.contains("due") || p.contains("coming up") || p.contains("upcoming"))
      DueSoonIntent(days(p))
    else Unknown(prompt)
  }

  private def isLastActivity(p: String): Boolean =
    p.contains("last in") || p.contains("last here") || p.contains("last visit") || p.contains("last on site") ||
      (p.contains("last") && (p.contains("come") || p.contains("came"))) ||
      ((p.contains("when was") || p.contains("when did")) && p.contains("last") &&
        !p.contains("buy") && !p.contains("purchase"))

  private val nounStop = Set(
    "next",
    "is",
    "are",
    "was",
    "were",
    "be",
    "been",
    "due",
    "a",
    "an",
    "the",
    "my",
    "for",
    "do",
    "i",
    "have",
    "service",
    "serviced",
    "servicing",
    "insurance",
    "insured",
    "policy",
    "worth",
    "value",
    "valued",
    "cost",
    "costs",
    "costing",
    "last",
    "in",
    "here",
    "visit",
    "come",
    "came",
    "on",
    "site",
    "at",
    "when",
    "did",
    "does",
    "much",
    "how",
    "and",
    "of"
  )

  def subject(prompt: String): String = {
    val p = prompt.toLowerCase
    val starts = List("my ", "the ").flatMap(m => indicesOf(p, m).map(_ + m.length))
    starts.sorted.lastOption
      .map(s =>
        p.substring(s).split("[^a-z0-9]+").filter(_.nonEmpty).takeWhile(w => !nounStop.contains(w)).mkString(" ")
      )
      .getOrElse("")
      .trim
  }

  def stem(keyword: String): String = {
    val w = keyword.trim.toLowerCase.split("\\s+").lastOption.getOrElse("")
    List("ing", "ers", "er", "ist", "or")
      .find(s => w.endsWith(s) && w.length - s.length >= 4)
      .map(s => w.dropRight(s.length))
      .getOrElse(w)
  }

  private def indicesOf(s: String, sub: String): List[Int] = {
    @annotation.tailrec
    def go(from: Int, acc: List[Int]): List[Int] = s.indexOf(sub, from) match {
      case -1 => acc.reverse
      case i => go(i + sub.length, i :: acc)
    }
    go(0, Nil)
  }

  private def keywordAfterWhere(p: String): Option[String] =
    List("where is", "where are", "where's")
      .collectFirst { case m if p.contains(m) => p.substring(p.indexOf(m) + m.length) }
      .map(_.trim.stripPrefix("my ").stripPrefix("the ").stripSuffix("?").trim)
      .filter(_.nonEmpty)
}
