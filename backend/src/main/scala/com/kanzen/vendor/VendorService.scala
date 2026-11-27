package com.kanzen.vendor

import java.time.LocalDate

/** F09 / Issue #35 — vendor insurance-currency gating + connected-history pagination & filtering helpers. */
object VendorService {
  val ValidHistoryKinds: Set[String] = Set("all", "maintenance", "finance", "documents", "assets")

  def insured(insuranceUntil: Option[LocalDate], asOf: LocalDate): Boolean =
    insuranceUntil.exists(d => !d.isBefore(asOf))

  def clampLimit(limit: Option[Int], defaultLimit: Int = 20, maxLimit: Int = 100): Int =
    math.max(1, math.min(maxLimit, limit.getOrElse(defaultLimit)))

  def clampOffset(offset: Option[Int]): Int =
    math.max(0, offset.getOrElse(0))

  def normalizeHistoryKind(kind: Option[String]): Either[String, String] =
    kind.map(_.trim.toLowerCase).filter(_.nonEmpty) match {
      case None => Right("all")
      case Some("bills") => Right("finance")
      case Some("asset_roles") => Right("assets")
      case Some(k) if ValidHistoryKinds.contains(k) => Right(k)
      case Some(other) =>
        Left(s"kind must be one of ${ValidHistoryKinds.toList.sorted.mkString(", ")} (got '$other')")
    }

  def matchesQuery(q: Option[String], fields: Option[String]*): Boolean =
    q.map(_.trim.toLowerCase).filter(_.nonEmpty) match {
      case None => true
      case Some(needle) =>
        fields.exists(_.exists(_.toLowerCase.contains(needle)))
    }

  def slicePage[A](items: List[A], limit: Int, offset: Int): (List[A], Int) =
    (items.slice(offset, offset + limit), items.size)
}
