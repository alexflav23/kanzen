package com.kanzen.wealth

import com.kanzen.wealth.StatementTranslationService._

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** Issue #37 — Deterministic, pure-Scala Kanzen Statement PDF 1.4 & RFC-4180 CSV exporter.
  *
  * Both formats render from the exact same [[TranslatedStatementPack]] so every line item, Balance Sheet figure, Income
  * Statement figure, Net Worth figure, Native Currency Breakdown, FX Rate Schedule, and Reconciliation Checksum match
  * the JSON API output 1:1!
  */
object KanzenStatementPdf {

  def formatMinor(minor: Long, currency: String): String = {
    val sign = if (minor < 0L) "-" else ""
    val abs = math.abs(minor)
    val major = abs / 100L
    val rem = abs % 100L
    val majorFormatted = f"$major%,d"
    f"$sign$currency $majorFormatted.$rem%02d"
  }

  def formatMajorPlain(minor: Long): String = {
    val sign = if (minor < 0L) "-" else ""
    val abs = math.abs(minor)
    f"$sign${abs / 100L}.${abs % 100L}%02d"
  }

  def reconciliationChecksum(pack: TranslatedStatementPack): String = {
    val canonical = List(
      pack.displayCurrency,
      pack.asOf.toString,
      pack.from.toString,
      pack.to.toString,
      pack.balanceSheet.assetsMinor.toString,
      pack.balanceSheet.liabilitiesMinor.toString,
      pack.balanceSheet.equityMinor.toString,
      pack.incomeStatement.incomeMinor.toString,
      pack.incomeStatement.expenseMinor.toString,
      pack.incomeStatement.netMinor.toString,
      pack.netWorth.netMinor.toString
    ).mkString("|")
    val digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8))
    digest.take(6).map(b => f"${b & 0xff}%02X").mkString
  }

  private def csvCell(v: String): String =
    "\"" + v.replace("\"", "\"\"") + "\""

  private def csvRow(cols: String*): String =
    cols.map(csvCell).mkString(",")

  /** Deterministic accountant-readable CSV matching JSON & PDF 1:1. */
  def renderCsv(pack: TranslatedStatementPack): String = {
    val ccy = pack.displayCurrency
    val checksum = reconciliationChecksum(pack)
    val bs = pack.balanceSheet
    val is = pack.incomeStatement
    val nw = pack.netWorth

    val rows = scala.collection.mutable.ListBuffer.empty[String]
    rows += csvRow("KANZEN PRIVATE OFFICE — FINANCIAL STATEMENT PACK")
    rows += csvRow("Scope", pack.entityLabel)
    rows += csvRow("Consolidated", pack.consolidated.toString)
    rows += csvRow("As Of Date", pack.asOf.toString)
    rows += csvRow("Income Statement Period", s"${pack.from} to ${pack.to}")
    rows += csvRow("Display Currency", ccy)
    rows += csvRow("Preference Currency", pack.preferenceCurrency)
    rows += csvRow("Fallback Applied", pack.fallbackApplied.toString)
    rows += ""

    rows += csvRow("SECTION 1 — BALANCE SHEET (CLOSING SPOT TRANSLATION)", s"Amount ($ccy)", "Minor Units", "Native")
    bs.lines.foreach { ln =>
      val trStr = ln.translatedAmountMinor.map(formatMajorPlain).getOrElse("UNCONVERTIBLE")
      val trMin = ln.translatedAmountMinor.map(_.toString).getOrElse("")
      rows += csvRow(
        s"[${ln.accountType.toUpperCase}] ${ln.code} — ${ln.name}",
        trStr,
        trMin,
        formatMinor(ln.nativeAmountMinor, ln.nativeCurrency)
      )
    }
    rows += csvRow("Total Assets", formatMajorPlain(bs.assetsMinor), bs.assetsMinor.toString, "")
    rows += csvRow("Total Liabilities", formatMajorPlain(bs.liabilitiesMinor), bs.liabilitiesMinor.toString, "")
    rows += csvRow(
      "Historical Contributed & Retained Equity",
      formatMajorPlain(bs.historicalEquityMinor),
      bs.historicalEquityMinor.toString,
      ""
    )
    rows += csvRow(
      "FX Translation Reserve (CTA)",
      formatMajorPlain(bs.ctaTranslationReserveMinor),
      bs.ctaTranslationReserveMinor.toString,
      ""
    )
    rows += csvRow("Total Equity", formatMajorPlain(bs.equityMinor), bs.equityMinor.toString, "")
    if (pack.consolidated) {
      rows += csvRow(
        "Inter-Entity Eliminated Assets",
        formatMajorPlain(bs.eliminatedAssetsMinor),
        bs.eliminatedAssetsMinor.toString,
        ""
      )
      rows += csvRow(
        "Inter-Entity Eliminated Liabilities",
        formatMajorPlain(bs.eliminatedLiabilitiesMinor),
        bs.eliminatedLiabilitiesMinor.toString,
        ""
      )
    }
    rows += csvRow("Balance Sheet Balanced", bs.balances.toString, "", "")
    rows += ""

    rows += csvRow(
      "SECTION 2 — INCOME STATEMENT (TRANSACTION-DATE HISTORICAL FX)",
      s"Amount ($ccy)",
      "Minor Units",
      "Native"
    )
    is.lines.foreach { ln =>
      val trStr = ln.translatedAmountMinor.map(formatMajorPlain).getOrElse("UNCONVERTIBLE")
      val trMin = ln.translatedAmountMinor.map(_.toString).getOrElse("")
      rows += csvRow(
        s"[${ln.accountType.toUpperCase}] ${ln.code} — ${ln.name}",
        trStr,
        trMin,
        formatMinor(ln.nativeAmountMinor, ln.nativeCurrency)
      )
    }
    rows += csvRow("Total Income", formatMajorPlain(is.incomeMinor), is.incomeMinor.toString, "")
    rows += csvRow("Total Expenses", formatMajorPlain(is.expenseMinor), is.expenseMinor.toString, "")
    rows += csvRow("Net Income", formatMajorPlain(is.netMinor), is.netMinor.toString, "")
    if (is.tradingPositions.nonEmpty) {
      rows += ""
      rows += csvRow("MULTI-CURRENCY TRADING ACCOUNTS (PETER SELINGER)", s"Closing ($ccy)", "Native Minor", "Native")
      is.tradingPositions.foreach { tp =>
        rows += csvRow(
          tp.accountCode,
          tp.closingSpotTranslatedMinor.map(formatMajorPlain).getOrElse("UNCONVERTIBLE"),
          tp.nativeBalanceMinor.toString,
          formatMinor(tp.nativeBalanceMinor, tp.currency)
        )
      }
    }
    rows += ""

    rows += csvRow("SECTION 3 — NET WORTH SUMMARY", s"Amount ($ccy)", "Minor Units")
    rows += csvRow("GL Cash & Other Assets", formatMajorPlain(nw.cashAndOtherMinor), nw.cashAndOtherMinor.toString)
    rows += csvRow("Market Securities Holdings", formatMajorPlain(nw.investmentsMinor), nw.investmentsMinor.toString)
    rows += csvRow(
      "Illiquid Registry Assets",
      formatMajorPlain(nw.illiquidAssetsMinor),
      nw.illiquidAssetsMinor.toString
    )
    rows += csvRow("Total Assets", formatMajorPlain(nw.assetsMinor), nw.assetsMinor.toString)
    rows += csvRow("Less Liabilities", formatMajorPlain(nw.liabilitiesMinor), nw.liabilitiesMinor.toString)
    rows += csvRow("Consolidated Net Worth", formatMajorPlain(nw.netMinor), nw.netMinor.toString)
    rows += ""

    rows += csvRow("SECTION 4 — NATIVE CURRENCY BREAKDOWN", "Currency", "Native Minor", s"Converted ($ccy)")
    pack.nativeBreakdown.foreach { nb =>
      rows += csvRow(
        s"Native Bucket ${nb.currency}",
        nb.currency,
        nb.nativeAmountMinor.toString,
        nb.convertedAmountMinor.map(formatMajorPlain).getOrElse("UNCONVERTIBLE")
      )
    }
    rows += ""

    rows += csvRow("SECTION 5 — FX RATE SCHEDULE", "Rate", "Effective Date", "Provider", "Freshness")
    pack.fxRatesUsed.foreach { fx =>
      rows += csvRow(fx.pair, f"${fx.rate}%.6f", fx.effectiveDate.toString, fx.provider, fx.freshness)
    }
    if (pack.unconvertibleComponents.nonEmpty) {
      rows += ""
      rows += csvRow("UNCONVERTIBLE / STALE DISCLOSURES", "Currency", "Status", "Reason")
      pack.unconvertibleComponents.foreach { u =>
        rows += csvRow(u.component, u.currency, u.status, u.reason)
      }
    }
    rows += ""
    rows += csvRow("Reconciliation Checksum", checksum)
    rows.mkString("\n")
  }

  // ---- Pure Scala PDF 1.4 Writer ----

  private sealed trait PdfLine
  private object PdfLine {
    final case class Title(text: String) extends PdfLine
    final case class Subtitle(text: String) extends PdfLine
    final case class SectionHeader(text: String) extends PdfLine
    final case class KeyVal(left: String, right: String, bold: Boolean = false) extends PdfLine
    final case class Note(text: String) extends PdfLine
    case object Rule extends PdfLine
    case object Blank extends PdfLine
  }

  private def pdfEscape(raw: String): String = {
    val sb = new StringBuilder(raw.length + 8)
    raw.foreach {
      case '\\' => sb.append("\\\\")
      case '(' => sb.append("\\(")
      case ')' => sb.append("\\)")
      case '—' | '–' => sb.append("-")
      case '·' | '•' => sb.append("*")
      case ch if ch >= 32 && ch <= 126 => sb.append(ch)
      case _ => sb.append('?')
    }
    sb.toString()
  }

  private def truncate(s: String, maxLen: Int): String =
    if (s.length <= maxLen) s else s.take(maxLen - 3) + "..."

  /** Render a deterministic, multi-page ISO PDF 1.4 binary document (`%PDF-1.4 ... %%EOF`) whose figures reconcile 1:1
    * with [[renderCsv]] and the JSON statement endpoint.
    */
  def renderPdf(pack: TranslatedStatementPack): Array[Byte] = {
    val ccy = pack.displayCurrency
    val bs = pack.balanceSheet
    val is = pack.incomeStatement
    val nw = pack.netWorth
    val checksum = reconciliationChecksum(pack)

    val lines = scala.collection.mutable.ListBuffer.empty[PdfLine]
    lines += PdfLine.Title("KANZEN PRIVATE OFFICE - FINANCIAL STATEMENT PACK")
    lines += PdfLine.Subtitle(
      s"Scope: ${pack.entityLabel} | Display Currency: $ccy${if (pack.fallbackApplied) " (GBP fallback)" else ""}"
    )
    lines += PdfLine.Subtitle(
      s"Balance Sheet As Of: ${pack.asOf} | Income Statement Period: ${pack.from} to ${pack.to}"
    )
    lines += PdfLine.Rule

    // Section 1: Balance Sheet
    lines += PdfLine.SectionHeader(s"1. BALANCE SHEET (AS OF ${pack.asOf} - CLOSING SPOT FX)")
    bs.lines.foreach { ln =>
      val amtStr = ln.translatedAmountMinor.map(m => formatMinor(m, ccy)).getOrElse("UNCONVERTIBLE")
      val natNote =
        if (ln.nativeCurrency != ccy) s" [native: ${formatMinor(ln.nativeAmountMinor, ln.nativeCurrency)}]" else ""
      lines += PdfLine.KeyVal(
        truncate(s"[${ln.accountType.toUpperCase}] ${ln.code} ${ln.name}$natNote", 64),
        amtStr
      )
    }
    lines += PdfLine.KeyVal("Total Assets", formatMinor(bs.assetsMinor, ccy), bold = true)
    lines += PdfLine.KeyVal("Total Liabilities", formatMinor(bs.liabilitiesMinor, ccy), bold = true)
    lines += PdfLine.KeyVal("Historical Contributed & Retained Equity", formatMinor(bs.historicalEquityMinor, ccy))
    lines += PdfLine.KeyVal("FX Translation Reserve (CTA)", formatMinor(bs.ctaTranslationReserveMinor, ccy))
    lines += PdfLine.KeyVal("Total Equity", formatMinor(bs.equityMinor, ccy), bold = true)
    if (pack.consolidated && (bs.eliminatedAssetsMinor != 0L || bs.eliminatedLiabilitiesMinor != 0L)) {
      lines += PdfLine.KeyVal(
        "Inter-Entity Eliminations (Assets / Liabilities)",
        s"${formatMinor(bs.eliminatedAssetsMinor, ccy)} / ${formatMinor(bs.eliminatedLiabilitiesMinor, ccy)}"
      )
    }
    lines += PdfLine.KeyVal(
      "Accounting Identity Check (Assets = Liabilities + Equity)",
      if (bs.balances) "BALANCED" else "REQUIRES FX REVIEW",
      bold = true
    )
    lines += PdfLine.Blank

    // Section 2: Income Statement
    lines += PdfLine.SectionHeader(s"2. INCOME STATEMENT (${pack.from} TO ${pack.to} - HISTORICAL FX)")
    is.lines.foreach { ln =>
      val amtStr = ln.translatedAmountMinor.map(m => formatMinor(m, ccy)).getOrElse("UNCONVERTIBLE")
      val natNote =
        if (ln.nativeCurrency != ccy) s" [native: ${formatMinor(ln.nativeAmountMinor, ln.nativeCurrency)}]" else ""
      lines += PdfLine.KeyVal(
        truncate(s"[${ln.accountType.toUpperCase}] ${ln.code} ${ln.name}$natNote", 64),
        amtStr
      )
    }
    lines += PdfLine.KeyVal("Total Income", formatMinor(is.incomeMinor, ccy), bold = true)
    lines += PdfLine.KeyVal("Total Expenses", formatMinor(is.expenseMinor, ccy), bold = true)
    lines += PdfLine.KeyVal("Net Income", formatMinor(is.netMinor, ccy), bold = true)
    if (is.tradingPositions.nonEmpty) {
      lines += PdfLine.Note("Multi-Currency Trading Accounts (Peter Selinger Balancing):")
      is.tradingPositions.foreach { tp =>
        val tr = tp.closingSpotTranslatedMinor.map(m => formatMinor(m, ccy)).getOrElse("UNCONVERTIBLE")
        lines += PdfLine.KeyVal(
          s"  ${tp.accountCode} (native ${formatMinor(tp.nativeBalanceMinor, tp.currency)})",
          tr
        )
      }
    }
    lines += PdfLine.Blank

    // Section 3: Net Worth
    lines += PdfLine.SectionHeader(s"3. CONSOLIDATED NET WORTH SUMMARY ($ccy)")
    lines += PdfLine.KeyVal("GL Cash & Other Assets", formatMinor(nw.cashAndOtherMinor, ccy))
    lines += PdfLine.KeyVal(
      s"Market Securities Holdings (stale quotes: ${nw.staleQuoteCount})",
      formatMinor(nw.investmentsMinor, ccy)
    )
    lines += PdfLine.KeyVal(
      s"Registry Illiquid Assets (${nw.illiquidAssetCount} items, >365d stale: ${nw.illiquidStaleCount})",
      formatMinor(nw.illiquidAssetsMinor, ccy)
    )
    lines += PdfLine.KeyVal("Total Gross Assets", formatMinor(nw.assetsMinor, ccy), bold = true)
    lines += PdfLine.KeyVal("Less Total Liabilities", formatMinor(nw.liabilitiesMinor, ccy))
    lines += PdfLine.KeyVal("Consolidated Net Worth", formatMinor(nw.netMinor, ccy), bold = true)
    lines += PdfLine.Blank

    // Section 4: Native Currency Breakdown & FX Rate Schedule
    lines += PdfLine.SectionHeader("4. NATIVE CURRENCY BREAKDOWN & FX RATE SCHEDULE")
    if (pack.nativeBreakdown.isEmpty) {
      lines += PdfLine.Note("No native currency balances recorded.")
    } else {
      pack.nativeBreakdown.foreach { nb =>
        val convStr = nb.convertedAmountMinor.map(m => formatMinor(m, ccy)).getOrElse("UNCONVERTIBLE")
        lines += PdfLine.KeyVal(
          s"Native Bucket ${nb.currency}: ${formatMinor(nb.nativeAmountMinor, nb.currency)}",
          s"-> $convStr"
        )
      }
    }
    if (pack.fxRatesUsed.nonEmpty) {
      pack.fxRatesUsed.foreach { fx =>
        lines += PdfLine.KeyVal(
          s"FX ${fx.pair} (${fx.provider}, eff. ${fx.effectiveDate}, ${fx.freshness})",
          f"${fx.rate}%.6f"
        )
      }
    }
    if (pack.unconvertibleComponents.nonEmpty) {
      lines += PdfLine.Note("Unconvertible / Stale FX Disclosures:")
      pack.unconvertibleComponents.foreach { u =>
        lines += PdfLine.Note(truncate(s"  [${u.status.toUpperCase}] ${u.component}: ${u.reason}", 88))
      }
    }
    lines += PdfLine.Rule
    lines += PdfLine.KeyVal(
      "Reconciliation Footer (Matches JSON & CSV 1:1)",
      s"SHA256-12: $checksum",
      bold = true
    )
    lines += PdfLine.Note(
      "Kanzen Private Office - Read-only accounting statement. Kanzen never moves money or executes trades."
    )

    // Paginate deterministically onto A4 portrait pages (595 x 842 pt)
    val pageWidth = 595
    val pageHeight = 842
    val marginLeft = 44
    val marginRight = 551
    val startY = 792
    val minY = 56

    def lineHeight(l: PdfLine): Int = l match {
      case PdfLine.Title(_) => 22
      case PdfLine.Subtitle(_) => 15
      case PdfLine.SectionHeader(_) => 20
      case PdfLine.KeyVal(_, _, _) => 15
      case PdfLine.Note(_) => 14
      case PdfLine.Rule => 14
      case PdfLine.Blank => 10
    }

    val pages = scala.collection.mutable.ListBuffer.empty[List[PdfLine]]
    val currentPage = scala.collection.mutable.ListBuffer.empty[PdfLine]
    var curY = startY
    lines.foreach { ln =>
      val h = lineHeight(ln)
      if (curY - h < minY && currentPage.nonEmpty) {
        pages += currentPage.toList
        currentPage.clear()
        curY = startY
      }
      currentPage += ln
      curY -= h
    }
    if (currentPage.nonEmpty || pages.isEmpty) {
      pages += currentPage.toList
    }

    val pageStreams: List[String] = pages.toList.zipWithIndex.map { case (pLines, pageIdx) =>
      val sb = new StringBuilder
      var y = startY
      pLines.foreach {
        case PdfLine.Title(t) =>
          sb.append(s"BT /F2 14 Tf $marginLeft $y Td (${pdfEscape(t)}) Tj ET\n")
          y -= 22
        case PdfLine.Subtitle(t) =>
          sb.append(s"BT /F1 9.5 Tf $marginLeft $y Td (${pdfEscape(t)}) Tj ET\n")
          y -= 15
        case PdfLine.SectionHeader(t) =>
          y -= 4
          sb.append(s"BT /F2 10.5 Tf $marginLeft $y Td (${pdfEscape(t)}) Tj ET\n")
          y -= 16
        case PdfLine.KeyVal(left, right, bold) =>
          val font = if (bold) "/F2" else "/F1"
          sb.append(s"BT $font 9.5 Tf $marginLeft $y Td (${pdfEscape(left)}) Tj ET\n")
          val rightEsc = pdfEscape(right)
          // Courier (/F3) has exact character width = 0.6 * fontSize (at 9.5pt => 5.7pt per char)
          val rightWidth = math.round(right.length * 5.7).toInt
          val rightX = math.max(320, marginRight - rightWidth)
          sb.append(s"BT /F3 9.5 Tf $rightX $y Td ($rightEsc) Tj ET\n")
          y -= 15
        case PdfLine.Note(t) =>
          sb.append(s"BT /F1 8.5 Tf $marginLeft $y Td (${pdfEscape(t)}) Tj ET\n")
          y -= 14
        case PdfLine.Rule =>
          val ruleY = y + 3
          sb.append(s"0.6 w $marginLeft $ruleY m $marginRight $ruleY l S\n")
          y -= 14
        case PdfLine.Blank =>
          y -= 10
      }
      val pageLabel = s"Page ${pageIdx + 1} of ${pages.size} | Checksum $checksum"
      sb.append(s"BT /F1 8 Tf $marginLeft 34 Td (${pdfEscape(pageLabel)}) Tj ET\n")
      sb.toString()
    }

    // Object numbering:
    // 1 = Catalog, 2 = Pages, 3 = Font Helvetica (/F1), 4 = Font Helvetica-Bold (/F2), 5 = Font Courier (/F3)
    // For each page i (0..N-1): pageObjId = 6 + 2*i, contentObjId = 7 + 2*i
    val pageCount = pageStreams.size
    val totalObjects = 5 + 2 * pageCount
    val kidsRefs = (0 until pageCount).map(i => s"${6 + 2 * i} 0 R").mkString(" ")

    val objects = new Array[Array[Byte]](totalObjects + 1)
    def ascii(s: String): Array[Byte] = s.getBytes(StandardCharsets.ISO_8859_1)

    objects(1) = ascii("<< /Type /Catalog /Pages 2 0 R >>")
    objects(2) = ascii(s"<< /Type /Pages /Kids [ $kidsRefs ] /Count $pageCount >>")
    objects(3) = ascii("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
    objects(4) = ascii("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>")
    objects(5) = ascii("<< /Type /Font /Subtype /Type1 /BaseFont /Courier /Encoding /WinAnsiEncoding >>")

    pageStreams.zipWithIndex.foreach { case (streamContent, i) =>
      val pageObjId = 6 + 2 * i
      val contentObjId = 7 + 2 * i
      val streamBytes = ascii(streamContent)
      objects(pageObjId) = ascii(
        s"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $pageWidth $pageHeight] " +
          s"/Resources << /Font << /F1 3 0 R /F2 4 0 R /F3 5 0 R >> >> " +
          s"/Contents $contentObjId 0 R >>"
      )
      val header = ascii(s"<< /Length ${streamBytes.length} >>\nstream\n")
      val footer = ascii("\nendstream")
      objects(contentObjId) = header ++ streamBytes ++ footer
    }

    val out = new java.io.ByteArrayOutputStream(8192)
    out.write(ascii("%PDF-1.4\n%\u00e2\u00e3\u00cf\u00d3\n"))

    val offsets = new Array[Int](totalObjects + 1)
    for (objId <- 1 to totalObjects) {
      offsets(objId) = out.size()
      out.write(ascii(s"$objId 0 obj\n"))
      out.write(objects(objId))
      out.write(ascii("\nendobj\n"))
    }

    val xrefOffset = out.size()
    out.write(ascii(s"xref\n0 ${totalObjects + 1}\n"))
    out.write(ascii("0000000000 65535 f \n"))
    for (objId <- 1 to totalObjects) {
      out.write(ascii(f"${offsets(objId)}%010d 00000 n \n"))
    }
    out.write(
      ascii(
        s"trailer\n<< /Size ${totalObjects + 1} /Root 1 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n"
      )
    )
    out.toByteArray
  }
}
