package com.kanzen.bank

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import scala.collection.mutable.ListBuffer
import scala.math.BigDecimal.RoundingMode
import scala.util.Try

/** Unified bank transaction normalization, integer minor-unit money parsing, and SHA-256 deduplication shared across
  * GoCardless AIS sync and CSV preview/commit (#13).
  */
object BankNormalizer {

  final case class NormalizedTx(
      accountId: UUID,
      postedOn: LocalDate,
      signedAmountMinor: Long,
      amountMinor: Long,
      direction: String,
      currency: String,
      description: String,
      normalizedDescription: String,
      merchant: Option[String],
      providerTxId: Option[String],
      dedupFingerprint: String,
      contentFingerprint: String
  )

  final case class CsvColumnMapping(
      dateCol: String,
      descriptionCol: String,
      amountCol: Option[String] = None,
      debitCol: Option[String] = None,
      creditCol: Option[String] = None,
      currencyCol: Option[String] = None,
      merchantCol: Option[String] = None,
      providerTxIdCol: Option[String] = None,
      dateFormat: Option[String] = None,
      defaultCurrency: Option[String] = None,
      amountInMinorUnits: Option[Boolean] = None,
      hasHeader: Option[Boolean] = None
  )

  final case class CsvPreviewRow(
      rowNumber: Int,
      postedOn: Option[LocalDate],
      description: Option[String],
      merchant: Option[String],
      signedAmountMinor: Option[Long],
      amountMinor: Option[Long],
      direction: Option[String],
      currency: Option[String],
      providerTxId: Option[String],
      dedupFingerprint: Option[String],
      duplicateInFile: Boolean,
      duplicateInDb: Boolean,
      errors: List[String],
      status: String
  )

  private val isoCurrencyRegex = "^[A-Z]{3}$".r

  def collapseSpaces(s: String): String =
    s.trim.replaceAll("\\s+", " ")

  def normalizeDescription(s: String): String =
    collapseSpaces(s).toLowerCase.replaceAll("[^a-z0-9 ]+", " ").replaceAll("\\s+", " ").trim

  def sha256Hex(s: String): String =
    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)).map("%02x".format(_)).mkString

  def computeFingerprint(
      accountId: UUID,
      postedOn: LocalDate,
      signedAmountMinor: Long,
      currency: String,
      normalizedDescription: String,
      providerTxId: Option[String]
  ): String = {
    val pid = providerTxId.map(_.trim).filter(_.nonEmpty).getOrElse("")
    sha256Hex(s"$accountId|$postedOn|$signedAmountMinor|${currency.toUpperCase}|$normalizedDescription|$pid")
  }

  def computeContentFingerprint(
      accountId: UUID,
      postedOn: LocalDate,
      signedAmountMinor: Long,
      currency: String,
      normalizedDescription: String
  ): String =
    sha256Hex(s"$accountId|$postedOn|$signedAmountMinor|${currency.toUpperCase}|$normalizedDescription")

  def normalize(
      accountId: UUID,
      postedOn: LocalDate,
      signedAmountMinor: Long,
      currency: String,
      description: String,
      merchant: Option[String] = None,
      providerTxId: Option[String] = None
  ): Either[String, NormalizedTx] = {
    val cleanCcy = currency.trim.toUpperCase
    val cleanDesc = collapseSpaces(description)
    val normDesc = normalizeDescription(description)
    val cleanMerchant = merchant.map(collapseSpaces).filter(_.nonEmpty)
    val cleanProviderId = providerTxId.map(_.trim).filter(_.nonEmpty)
    if (!isoCurrencyRegex.matches(cleanCcy)) Left(s"Invalid ISO-4217 currency: '$currency'")
    else if (cleanDesc.isEmpty) Left("Description is required")
    else {
      val absAmt = math.abs(signedAmountMinor)
      val dir = if (signedAmountMinor < 0) "debit" else "credit"
      val fp = computeFingerprint(accountId, postedOn, signedAmountMinor, cleanCcy, normDesc, cleanProviderId)
      val cfp = computeContentFingerprint(accountId, postedOn, signedAmountMinor, cleanCcy, normDesc)
      Right(
        NormalizedTx(
          accountId = accountId,
          postedOn = postedOn,
          signedAmountMinor = signedAmountMinor,
          amountMinor = absAmt,
          direction = dir,
          currency = cleanCcy,
          description = cleanDesc,
          normalizedDescription = normDesc,
          merchant = cleanMerchant,
          providerTxId = cleanProviderId,
          dedupFingerprint = fp,
          contentFingerprint = cfp
        )
      )
    }
  }

  def fromTxIn(accountId: UUID, t: TxIn): NormalizedTx = {
    val dir = t.direction.trim.toLowerCase
    val absAmt = math.abs(t.amountMinor)
    val signed =
      if (t.amountMinor < 0) t.amountMinor
      else if (dir == "debit") -absAmt
      else absAmt
    val cleanDesc = collapseSpaces(t.description)
    val normDesc = normalizeDescription(if (cleanDesc.nonEmpty) cleanDesc else t.providerTxId)
    val cleanCcy = t.currency.trim.toUpperCase
    val pid = Option(t.providerTxId).map(_.trim).filter(_.nonEmpty)
    NormalizedTx(
      accountId = accountId,
      postedOn = t.bookedOn,
      signedAmountMinor = signed,
      amountMinor = absAmt,
      direction = if (dir == "debit" || signed < 0) "debit" else "credit",
      currency = cleanCcy,
      description = if (cleanDesc.nonEmpty) cleanDesc else t.description,
      normalizedDescription = normDesc,
      merchant = None,
      providerTxId = pid,
      dedupFingerprint = computeFingerprint(accountId, t.bookedOn, signed, cleanCcy, normDesc, pid),
      contentFingerprint = computeContentFingerprint(accountId, t.bookedOn, signed, cleanCcy, normDesc)
    )
  }

  /** Parse a decimal major-unit amount string (e.g. "-42.50", "(1,200.00)", "£19.99") to integer minor units using
    * exact `BigDecimal` arithmetic — never floating point.
    */
  def parseDecimalToMinor(raw: String, minorUnitsAlready: Boolean = false): Either[String, Long] = {
    val trimmed = raw.trim
    if (trimmed.isEmpty) Left("Empty amount")
    else {
      val parenNeg = trimmed.startsWith("(") && trimmed.endsWith(")")
      val unwrapped = if (parenNeg) trimmed.substring(1, trimmed.length - 1).trim else trimmed
      val cleaned = unwrapped
        .replace("£", "")
        .replace("$", "")
        .replace("€", "")
        .replace(",", "")
        .replace(" ", "")
        .trim
      Try {
        val bd = BigDecimal(cleaned)
        val signed = if (parenNeg && bd > 0) -bd else bd
        if (minorUnitsAlready) {
          signed.setScale(0, RoundingMode.HALF_UP).toBigInt.longValue
        } else {
          (signed * BigDecimal(100)).setScale(0, RoundingMode.HALF_UP).toBigInt.longValue
        }
      }.toEither.left.map(_ => s"Invalid numeric amount: '$raw'")
    }
  }

  private val fallbackFormatters: List[DateTimeFormatter] = List(
    DateTimeFormatter.ISO_LOCAL_DATE,
    DateTimeFormatter.ofPattern("dd/MM/yyyy"),
    DateTimeFormatter.ofPattern("d/M/yyyy"),
    DateTimeFormatter.ofPattern("MM/dd/yyyy"),
    DateTimeFormatter.ofPattern("dd-MM-yyyy")
  )

  def parseDate(raw: String, formatOpt: Option[String]): Either[String, LocalDate] = {
    val s = raw.trim
    if (s.isEmpty) Left("Date is required")
    else {
      formatOpt.map(_.trim).filter(_.nonEmpty) match {
        case Some(pattern) =>
          Try(DateTimeFormatter.ofPattern(pattern)).toEither.left
            .map(_ => s"Unsupported dateFormat '$pattern'")
            .flatMap { fmt =>
              Try(LocalDate.parse(s, fmt)).toEither.left.map(_ => s"Invalid date '$s' (expected $pattern)")
            }
        case None =>
          fallbackFormatters.iterator
            .map(fmt => Try(LocalDate.parse(s, fmt)).toOption)
            .collectFirst { case Some(d) => d }
            .toRight(s"Invalid date '$s'")
      }
    }
  }

  /** RFC-4180 compliant CSV line splitter supporting quoted commas and escaped quotes. */
  def parseCsvTable(csv: String): List[Vector[String]] = {
    val normalized = csv.replace("\r\n", "\n").replace("\r", "\n")
    val rows = ListBuffer.empty[Vector[String]]
    val currentRow = ListBuffer.empty[String]
    val currentCell = new StringBuilder
    var inQuotes = false
    var i = 0
    while (i < normalized.length) {
      val ch = normalized.charAt(i)
      if (inQuotes) {
        if (ch == '"') {
          if (i + 1 < normalized.length && normalized.charAt(i + 1) == '"') {
            currentCell.append('"')
            i += 1
          } else {
            inQuotes = false
          }
        } else {
          currentCell.append(ch)
        }
      } else {
        if (ch == '"') {
          inQuotes = true
        } else if (ch == ',') {
          currentRow += currentCell.toString().trim
          currentCell.clear()
        } else if (ch == '\n') {
          currentRow += currentCell.toString().trim
          currentCell.clear()
          if (currentRow.exists(_.nonEmpty)) {
            rows += currentRow.toVector
          }
          currentRow.clear()
        } else {
          currentCell.append(ch)
        }
      }
      i += 1
    }
    if (currentCell.nonEmpty || currentRow.nonEmpty) {
      currentRow += currentCell.toString().trim
      if (currentRow.exists(_.nonEmpty)) {
        rows += currentRow.toVector
      }
    }
    rows.toList
  }

  private def resolveColIndex(colSpec: String, headerMap: Map[String, Int]): Either[String, Int] = {
    val key = colSpec.trim
    headerMap.get(key.toLowerCase) match {
      case Some(idx) => Right(idx)
      case None =>
        Try(key.toInt).toOption.filter(_ >= 0) match {
          case Some(idx) => Right(idx)
          case None => Left(s"Column '$colSpec' not found in CSV header")
        }
    }
  }

  def previewMappedCsv(
      accountId: UUID,
      accountCurrency: String,
      csv: String,
      mapping: CsvColumnMapping,
      existingDedupFingerprints: Set[String],
      existingContentFingerprints: Set[String]
  ): Either[String, List[CsvPreviewRow]] = {
    val allRows = parseCsvTable(csv)
    if (allRows.isEmpty) Right(Nil)
    else {
      val hasHdr = mapping.hasHeader.getOrElse(true)
      val headerMap: Map[String, Int] =
        if (hasHdr) allRows.head.zipWithIndex.map { case (h, idx) => h.trim.toLowerCase -> idx }.toMap
        else Map.empty
      val dataRows = if (hasHdr) allRows.drop(1) else allRows

      for {
        dateIdx <- resolveColIndex(mapping.dateCol, headerMap)
        descIdx <- resolveColIndex(mapping.descriptionCol, headerMap)
        amtIdxOpt <- mapping.amountCol
          .filter(_.trim.nonEmpty)
          .fold[Either[String, Option[Int]]](Right(None))(c => resolveColIndex(c, headerMap).map(Some(_)))
        debitIdxOpt <- mapping.debitCol
          .filter(_.trim.nonEmpty)
          .fold[Either[String, Option[Int]]](Right(None))(c => resolveColIndex(c, headerMap).map(Some(_)))
        creditIdxOpt <- mapping.creditCol
          .filter(_.trim.nonEmpty)
          .fold[Either[String, Option[Int]]](Right(None))(c => resolveColIndex(c, headerMap).map(Some(_)))
        _ <-
          if (amtIdxOpt.isEmpty && debitIdxOpt.isEmpty && creditIdxOpt.isEmpty)
            Left("Either amountCol or debitCol/creditCol must be mapped")
          else Right(())
        ccyIdxOpt <- mapping.currencyCol
          .filter(_.trim.nonEmpty)
          .fold[Either[String, Option[Int]]](Right(None))(c => resolveColIndex(c, headerMap).map(Some(_)))
        merchIdxOpt <- mapping.merchantCol
          .filter(_.trim.nonEmpty)
          .fold[Either[String, Option[Int]]](Right(None))(c => resolveColIndex(c, headerMap).map(Some(_)))
        txIdIdxOpt <- mapping.providerTxIdCol
          .filter(_.trim.nonEmpty)
          .fold[Either[String, Option[Int]]](Right(None))(c => resolveColIndex(c, headerMap).map(Some(_)))
      } yield {
        val minorFlag = mapping.amountInMinorUnits.getOrElse(false)
        val fallbackCcy = mapping.defaultCurrency.map(_.trim.toUpperCase).filter(_.nonEmpty).getOrElse(accountCurrency)
        var seenFingerprints = Set.empty[String]
        var seenContentFingerprints = Set.empty[String]

        dataRows.zipWithIndex.map { case (cols, idx) =>
          val rowNo = idx + 1
          def cell(i: Int): String = if (i >= 0 && i < cols.length) cols(i).trim else ""

          val errs = ListBuffer.empty[String]
          val dateEither = parseDate(cell(dateIdx), mapping.dateFormat)
          dateEither.left.foreach(errs += _)

          val rawDesc = cell(descIdx)
          val cleanDesc = collapseSpaces(rawDesc)
          if (cleanDesc.isEmpty) errs += "Description is required"

          val rawCcy = ccyIdxOpt.map(cell).filter(_.nonEmpty).getOrElse(fallbackCcy).toUpperCase
          if (!isoCurrencyRegex.matches(rawCcy)) errs += s"Invalid ISO-4217 currency '$rawCcy'"

          val signedMinorOpt: Option[Long] = amtIdxOpt match {
            case Some(ai) =>
              parseDecimalToMinor(cell(ai), minorFlag) match {
                case Right(v) => Some(v)
                case Left(e) =>
                  errs += e
                  None
              }
            case None =>
              val dRaw = debitIdxOpt.map(cell).getOrElse("")
              val cRaw = creditIdxOpt.map(cell).getOrElse("")
              if (dRaw.isEmpty && cRaw.isEmpty) {
                errs += "Debit and credit columns are both empty"
                None
              } else {
                val dVal = if (dRaw.nonEmpty) parseDecimalToMinor(dRaw, minorFlag) else Right(0L)
                val cVal = if (cRaw.nonEmpty) parseDecimalToMinor(cRaw, minorFlag) else Right(0L)
                (dVal, cVal) match {
                  case (Right(d), Right(c)) =>
                    val debitAbs = math.abs(d)
                    val creditAbs = math.abs(c)
                    Some(creditAbs - debitAbs)
                  case (Left(de), Left(ce)) =>
                    errs += de
                    errs += ce
                    None
                  case (Left(de), _) =>
                    errs += de
                    None
                  case (_, Left(ce)) =>
                    errs += ce
                    None
                }
              }
          }

          val merchantOpt = merchIdxOpt.map(cell).map(collapseSpaces).filter(_.nonEmpty)
          val providerIdOpt = txIdIdxOpt.map(cell).filter(_.nonEmpty)

          if (errs.nonEmpty) {
            CsvPreviewRow(
              rowNumber = rowNo,
              postedOn = dateEither.toOption,
              description = Option(cleanDesc).filter(_.nonEmpty),
              merchant = merchantOpt,
              signedAmountMinor = signedMinorOpt,
              amountMinor = signedMinorOpt.map(math.abs),
              direction = signedMinorOpt.map(s => if (s < 0) "debit" else "credit"),
              currency = Option(rawCcy),
              providerTxId = providerIdOpt,
              dedupFingerprint = None,
              duplicateInFile = false,
              duplicateInDb = false,
              errors = errs.toList,
              status = "invalid"
            )
          } else {
            val d = dateEither.toOption.get
            val signed = signedMinorOpt.get
            normalize(accountId, d, signed, rawCcy, cleanDesc, merchantOpt, providerIdOpt) match {
              case Left(err) =>
                CsvPreviewRow(
                  rowNumber = rowNo,
                  postedOn = Some(d),
                  description = Some(cleanDesc),
                  merchant = merchantOpt,
                  signedAmountMinor = Some(signed),
                  amountMinor = Some(math.abs(signed)),
                  direction = Some(if (signed < 0) "debit" else "credit"),
                  currency = Some(rawCcy),
                  providerTxId = providerIdOpt,
                  dedupFingerprint = None,
                  duplicateInFile = false,
                  duplicateInDb = false,
                  errors = List(err),
                  status = "invalid"
                )
              case Right(ntx) =>
                val dupFile =
                  seenFingerprints.contains(ntx.dedupFingerprint) ||
                    (ntx.providerTxId.isEmpty && seenContentFingerprints.contains(ntx.contentFingerprint))
                val dupDb =
                  existingDedupFingerprints.contains(ntx.dedupFingerprint) ||
                    existingContentFingerprints.contains(ntx.contentFingerprint)
                seenFingerprints += ntx.dedupFingerprint
                seenContentFingerprints += ntx.contentFingerprint
                val status = if (dupFile || dupDb) "duplicate" else "ready"
                CsvPreviewRow(
                  rowNumber = rowNo,
                  postedOn = Some(ntx.postedOn),
                  description = Some(ntx.description),
                  merchant = ntx.merchant,
                  signedAmountMinor = Some(ntx.signedAmountMinor),
                  amountMinor = Some(ntx.amountMinor),
                  direction = Some(ntx.direction),
                  currency = Some(ntx.currency),
                  providerTxId = ntx.providerTxId,
                  dedupFingerprint = Some(ntx.dedupFingerprint),
                  duplicateInFile = dupFile,
                  duplicateInDb = dupDb,
                  errors = Nil,
                  status = status
                )
            }
          }
        }
      }
    }
  }
}
