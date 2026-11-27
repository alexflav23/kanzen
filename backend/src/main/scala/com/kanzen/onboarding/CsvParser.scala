package com.kanzen.onboarding

import scala.collection.mutable.ListBuffer
import scala.math.BigDecimal.RoundingMode
import scala.util.Try

/** Issue #30 — Deterministic RFC-4180 CSV/TSV parser + exact minor-unit money parser (never `Double`). */
object CsvParser {
  final case class ParsedCsv(headers: List[String], rows: List[(Int, Map[String, String])])

  val MaxImportRows: Int = 5000

  def parse(rawInput: String): Either[String, ParsedCsv] = {
    val stripped = if (rawInput.startsWith("\uFEFF")) rawInput.substring(1) else rawInput
    if (stripped.trim.isEmpty) Left("CSV content is empty")
    else {
      val records = splitRecords(stripped)
      val nonBlank = records.zipWithIndex.filter { case (cols, _) => cols.exists(_.trim.nonEmpty) }
      nonBlank match {
        case Nil => Left("CSV contains no header row")
        case (rawHeaders, _) :: dataRecords =>
          val headers = rawHeaders.zipWithIndex.map { case (h, idx) =>
            val t = h.trim
            if (t.isEmpty) s"column_${idx + 1}" else t
          }
          if (headers.distinct.size != headers.size)
            Left(
              s"Duplicate CSV header column names: ${headers.groupBy(identity).collect { case (k, v) if v.size > 1 => k }.mkString(", ")}"
            )
          else if (dataRecords.isEmpty)
            Left("CSV contains headers but zero data rows")
          else if (dataRecords.size > MaxImportRows)
            Left(s"CSV exceeds maximum batch size of $MaxImportRows rows")
          else {
            val mappedRows = dataRecords.zipWithIndex.map { case ((cols, _), rowIdx) =>
              val rowNum = rowIdx + 1
              val map = headers.zipWithIndex.map { case (hdr, colIdx) =>
                hdr -> cols.lift(colIdx).map(_.trim).getOrElse("")
              }.toMap
              (rowNum, map)
            }
            Right(ParsedCsv(headers, mappedRows))
          }
      }
    }
  }

  private def detectDelimiter(sample: String): Char = {
    val firstLine = sample.takeWhile(c => c != '\n' && c != '\r')
    val tabs = firstLine.count(_ == '\t')
    val commas = firstLine.count(_ == ',')
    if (tabs > commas && tabs >= 1) '\t' else ','
  }

  private def splitRecords(s: String): List[List[String]] = {
    val delim = detectDelimiter(s)
    val rows = ListBuffer.empty[List[String]]
    val curRow = ListBuffer.empty[String]
    val curCell = new StringBuilder
    var i = 0
    val n = s.length
    var inQuotes = false

    while (i < n) {
      val ch = s.charAt(i)
      if (inQuotes) {
        if (ch == '"') {
          if (i + 1 < n && s.charAt(i + 1) == '"') {
            curCell.append('"')
            i += 2
          } else {
            inQuotes = false
            i += 1
          }
        } else {
          curCell.append(ch)
          i += 1
        }
      } else {
        if (ch == '"' && curCell.isEmpty) {
          inQuotes = true
          i += 1
        } else if (ch == delim) {
          curRow += curCell.toString()
          curCell.clear()
          i += 1
        } else if (ch == '\r') {
          curRow += curCell.toString()
          curCell.clear()
          rows += curRow.toList
          curRow.clear()
          if (i + 1 < n && s.charAt(i + 1) == '\n') i += 2 else i += 1
        } else if (ch == '\n') {
          curRow += curCell.toString()
          curCell.clear()
          rows += curRow.toList
          curRow.clear()
          i += 1
        } else {
          curCell.append(ch)
          i += 1
        }
      }
    }
    if (curCell.nonEmpty || curRow.nonEmpty) {
      curRow += curCell.toString()
      rows += curRow.toList
    }
    rows.toList
  }

  /** Parse integer minor units directly (e.g. `"125000"` -> `125000L`). */
  def parseMinorUnits(raw: String): Either[String, Long] = {
    val cleaned = raw.trim.replace(",", "").replace("_", "")
    Try(cleaned.toLong).toOption match {
      case Some(v) if v >= 0L => Right(v)
      case Some(_) => Left(s"cost_minor must be >= 0 (got '$raw')")
      case None => Left(s"cost_minor must be an integer in minor units (got '$raw')")
    }
  }

  /** Parse major-unit decimal string (e.g. `"1250.50"` or `"£1,250.50"`) into exact integer minor units (`125050L`)
    * using `BigDecimal` without floating-point rounding. Rejects >2 fractional digits.
    */
  def parseMajorToMinorUnits(raw: String, minorScale: Int = 2): Either[String, Long] = {
    val cleaned = raw.trim.replaceAll("^[£$€¥\\s]+", "").replace(",", "")
    Try(BigDecimal(cleaned)).toOption match {
      case None => Left(s"invalid monetary amount '$raw'")
      case Some(bd) if bd < 0 => Left(s"monetary amount must be >= 0 (got '$raw')")
      case Some(bd) if bd.scale > minorScale =>
        Left(s"monetary amount '$raw' has more than $minorScale decimal places")
      case Some(bd) =>
        val scaled = (bd * BigDecimal(10).pow(minorScale)).setScale(0, RoundingMode.UNNECESSARY)
        if (scaled.isValidLong) Right(scaled.toLongExact)
        else Left(s"monetary amount '$raw' overflows 64-bit minor units")
    }
  }

  /** Suggest canonical field names from CSV headers so the user starts with sensible defaults before confirming. */
  def suggestMapping(targetDomain: String, headers: List[String]): Map[String, String] = {
    val aliases: Map[String, String] = targetDomain match {
      case "assets" =>
        Map(
          "title" -> "title",
          "asset" -> "title",
          "asset_name" -> "title",
          "name" -> "title",
          "maker" -> "maker",
          "brand" -> "maker",
          "manufacturer" -> "maker",
          "artist" -> "maker",
          "category" -> "category",
          "category_id" -> "category",
          "vertical" -> "vertical",
          "tracking_mode" -> "tracking_mode",
          "mode" -> "tracking_mode",
          "quantity" -> "quantity",
          "qty" -> "quantity",
          "cost_minor" -> "cost_minor",
          "acquisition_cost_minor" -> "cost_minor",
          "cost" -> "cost_major",
          "cost_major" -> "cost_major",
          "price" -> "cost_major",
          "currency" -> "currency",
          "acquisition_currency" -> "currency",
          "ccy" -> "currency",
          "acquisition_date" -> "acquisition_date",
          "date" -> "acquisition_date",
          "purchased_on" -> "acquisition_date",
          "location" -> "location",
          "location_id" -> "location",
          "room" -> "location",
          "uncertainty_note" -> "uncertainty_note",
          "notes" -> "uncertainty_note",
          "note" -> "uncertainty_note",
          "serial" -> "attr:serial",
          "vin" -> "attr:vin",
          "registration" -> "attr:registration"
        )
      case "vendors" =>
        Map(
          "name" -> "name",
          "vendor" -> "name",
          "company" -> "name",
          "type" -> "type",
          "vendor_type" -> "type",
          "trade" -> "trade",
          "specialty" -> "trade",
          "nda_until" -> "nda_until",
          "insurance_until" -> "insurance_until",
          "rating" -> "rating",
          "property" -> "property",
          "property_id" -> "property"
        )
      case "products" =>
        Map(
          "name" -> "name",
          "product" -> "name",
          "item" -> "name",
          "preferred_spec" -> "preferred_spec",
          "spec" -> "preferred_spec",
          "brand" -> "preferred_spec",
          "unit" -> "unit",
          "stock_status" -> "stock_status",
          "status" -> "stock_status",
          "property" -> "property",
          "property_id" -> "property"
        )
      case "people" =>
        Map(
          "name" -> "name",
          "full_name" -> "name",
          "employee" -> "name",
          "role" -> "role",
          "job_title" -> "role",
          "jurisdiction" -> "jurisdiction",
          "country" -> "jurisdiction",
          "property" -> "property",
          "property_id" -> "property",
          "contract_type" -> "contract_type",
          "start_date" -> "start_date",
          "permit_expiry" -> "permit_expiry",
          "review_due" -> "review_due",
          "payroll_ref" -> "payroll_ref",
          "notes" -> "notes"
        )
      case _ => Map.empty
    }

    headers.flatMap { hdr =>
      val norm = hdr.trim.toLowerCase.replaceAll("[^a-z0-9]+", "_").stripPrefix("_").stripSuffix("_")
      aliases
        .get(norm)
        .orElse {
          if (hdr.trim.startsWith("attr:")) Some(hdr.trim)
          else None
        }
        .map(target => hdr -> target)
    }.toMap
  }

  def canonicalFieldsFor(targetDomain: String): List[String] = targetDomain match {
    case "assets" =>
      List(
        "title",
        "maker",
        "category",
        "vertical",
        "tracking_mode",
        "quantity",
        "cost_minor",
        "cost_major",
        "currency",
        "acquisition_date",
        "location",
        "uncertainty_note",
        "attr:serial",
        "attr:registration",
        "attr:vin"
      )
    case "vendors" =>
      List("name", "type", "trade", "nda_until", "insurance_until", "rating", "property")
    case "products" =>
      List("name", "preferred_spec", "unit", "stock_status", "property")
    case "people" =>
      List(
        "name",
        "role",
        "jurisdiction",
        "property",
        "contract_type",
        "start_date",
        "permit_expiry",
        "review_due",
        "payroll_ref",
        "notes"
      )
    case _ => Nil
  }
}
