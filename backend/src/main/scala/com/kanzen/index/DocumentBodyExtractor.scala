package com.kanzen.index

import java.io.ByteArrayOutputStream
import java.nio.charset.{Charset, StandardCharsets}
import java.util.zip.Inflater
import scala.collection.mutable.ListBuffer
import scala.util.Try

/** Issue #17 — Pure-JDK document body text extractor supporting:
  *   - Plain text, CSV, JSON, XML, Markdown (`text/plain`, `.md`, `.csv`, `.json`)
  *   - HTML (`text/html`, `.html`, `.htm`) with `<script>`/`<style>` removal and entity decoding
  *   - PDF (`application/pdf`, `.pdf`) uncompressed & `FlateDecode` content streams (`BT ... ET` `Tj`/`TJ` literal &
  *     hex strings).
  */
object DocumentBodyExtractor {
  private val MaxExtractedChars = 24000

  def extract(
      fileName: String,
      contentType: Option[String],
      bytes: Array[Byte]
  ): Option[String] = {
    if (bytes == null || bytes.isEmpty) return None
    val ct = contentType.map(_.toLowerCase.takeWhile(_ != ';').trim).getOrElse("")
    val lowerName = fileName.toLowerCase

    val rawOpt: Option[String] =
      if (ct == "application/pdf" || lowerName.endsWith(".pdf") || startsWithPdfHeader(bytes)) {
        Some(extractPdfText(bytes))
      } else if (ct == "text/html" || lowerName.endsWith(".html") || lowerName.endsWith(".htm")) {
        Some(stripHtml(new String(bytes, StandardCharsets.UTF_8)))
      } else if (
        ct.startsWith("text/") ||
        ct == "application/json" ||
        ct == "application/xml" ||
        lowerName.endsWith(".txt") ||
        lowerName.endsWith(".md") ||
        lowerName.endsWith(".markdown") ||
        lowerName.endsWith(".csv") ||
        lowerName.endsWith(".json")
      ) {
        Some(stripMarkdownNoise(new String(bytes, StandardCharsets.UTF_8)))
      } else None

    rawOpt.map(normalizeWhitespace).filter(_.nonEmpty).map(_.take(MaxExtractedChars))
  }

  private def startsWithPdfHeader(bytes: Array[Byte]): Boolean =
    bytes.length >= 5 &&
      bytes(0) == '%' && bytes(1) == 'P' && bytes(2) == 'D' && bytes(3) == 'F' && bytes(4) == '-'

  def stripHtml(html: String): String = {
    val noScripts = html
      .replaceAll("(?is)<script[^>]*>.*?</script>", " ")
      .replaceAll("(?is)<style[^>]*>.*?</style>", " ")
      .replaceAll("(?is)<!--.*?-->", " ")
    val noTags = noScripts.replaceAll("(?s)<[^>]+>", " ")
    decodeHtmlEntities(noTags)
  }

  private def decodeHtmlEntities(s: String): String =
    s.replace("&nbsp;", " ")
      .replace("&amp;", "&")
      .replace("&lt;", "<")
      .replace("&gt;", ">")
      .replace("&quot;", "\"")
      .replace("&#39;", "'")
      .replace("&apos;", "'")
      .replace("&pound;", "£")
      .replace("&euro;", "€")

  private def stripMarkdownNoise(md: String): String =
    md.replaceAll("(?m)^#{1,6}\\s+", "")
      .replaceAll("\\*\\*([^*]+)\\*\\*", "$1")
      .replaceAll("`([^`]+)`", "$1")

  def normalizeWhitespace(s: String): String =
    s.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", " ")
      .replaceAll("\\s+", " ")
      .trim

  /** Extract text from PDF content streams (both uncompressed and zlib/raw `FlateDecode` streams). */
  def extractPdfText(bytes: Array[Byte]): String = {
    val latin1 = Charset.forName("ISO-8859-1")
    val rawDoc = new String(bytes, latin1)
    val chunks = ListBuffer.empty[String]

    // 1. Decompress / inspect every `stream ... endstream` block
    var cursor = 0
    while (cursor < rawDoc.length) {
      val sIdx = rawDoc.indexOf("stream", cursor)
      if (sIdx < 0) {
        cursor = rawDoc.length
      } else {
        // Ensure `stream` is not the suffix of `endstream`
        val isEndStream = sIdx >= 3 && rawDoc.substring(sIdx - 3, sIdx) == "end"
        if (isEndStream) {
          cursor = sIdx + 6
        } else {
          var dataStart = sIdx + 6
          if (dataStart < rawDoc.length && rawDoc.charAt(dataStart) == '\r') dataStart += 1
          if (dataStart < rawDoc.length && rawDoc.charAt(dataStart) == '\n') dataStart += 1
          val eIdx = rawDoc.indexOf("endstream", dataStart)
          if (eIdx < 0) {
            cursor = rawDoc.length
          } else {
            var dataEnd = eIdx
            if (dataEnd > dataStart && rawDoc.charAt(dataEnd - 1) == '\n') dataEnd -= 1
            if (dataEnd > dataStart && rawDoc.charAt(dataEnd - 1) == '\r') dataEnd -= 1
            val slice = java.util.Arrays.copyOfRange(bytes, dataStart, dataEnd)
            val dictWindow = rawDoc.substring(math.max(0, sIdx - 320), sIdx)
            val decodedText =
              if (dictWindow.contains("FlateDecode")) inflateBytes(slice).map(new String(_, latin1)).getOrElse("")
              else new String(slice, latin1)
            val parsed = parsePdfOperators(decodedText)
            if (parsed.nonEmpty) chunks += parsed
            cursor = eIdx + 9
          }
        }
      }
    }

    // 2. Also inspect top-level uncompressed BT ... ET blocks outside `stream` wrappers
    if (chunks.isEmpty) {
      val topParsed = parsePdfOperators(rawDoc)
      if (topParsed.nonEmpty) chunks += topParsed
    }

    normalizeWhitespace(chunks.mkString(" "))
  }

  private def inflateBytes(compressed: Array[Byte]): Option[Array[Byte]] = {
    def runInflater(nowrap: Boolean): Option[Array[Byte]] =
      Try {
        val inf = new Inflater(nowrap)
        try {
          inf.setInput(compressed)
          val out = new ByteArrayOutputStream(math.min(65536, compressed.length * 4 + 256))
          val buf = new Array[Byte](4096)
          var guard = 0
          while (!inf.finished() && !inf.needsDictionary && guard < 512) {
            val count = inf.inflate(buf)
            if (count > 0) out.write(buf, 0, count)
            else guard = 999
            guard += 1
          }
          out.toByteArray
        } finally inf.end()
      }.toOption.filter(_.nonEmpty)

    runInflater(nowrap = false).orElse(runInflater(nowrap = true))
  }

  /** Extract PDF literal strings `(...)` and hex strings `<...>` inside `BT ... ET` text blocks (or across operator
    * streams).
    */
  private def parsePdfOperators(content: String): String = {
    val out = new StringBuilder
    var searchFrom = 0
    var foundBt = false
    while (searchFrom < content.length) {
      val bt = content.indexOf("BT", searchFrom)
      if (bt < 0) {
        searchFrom = content.length
      } else {
        val et = content.indexOf("ET", bt + 2)
        val end = if (et < 0) content.length else et
        foundBt = true
        extractPdfStrings(content.substring(bt + 2, end), out)
        out.append(' ')
        searchFrom = if (et < 0) content.length else et + 2
      }
    }
    if (!foundBt && (content.contains("Tj") || content.contains("TJ"))) {
      extractPdfStrings(content, out)
    }
    out.toString()
  }

  private def extractPdfStrings(block: String, out: StringBuilder): Unit = {
    var i = 0
    while (i < block.length) {
      block.charAt(i) match {
        case '(' =>
          var depth = 1
          i += 1
          val lit = new StringBuilder
          while (i < block.length && depth > 0) {
            val ch = block.charAt(i)
            if (ch == '\\' && i + 1 < block.length) {
              val next = block.charAt(i + 1)
              next match {
                case 'n' | 'r' | 't' => lit.append(' '); i += 2
                case '(' | ')' | '\\' => lit.append(next); i += 2
                case d if d >= '0' && d <= '7' =>
                  val oct = block.substring(i + 1, math.min(block.length, i + 4)).takeWhile(c => c >= '0' && c <= '7')
                  Try(Integer.parseInt(oct, 8).toChar).foreach(lit.append)
                  i += 1 + oct.length
                case _ => lit.append(next); i += 2
              }
            } else if (ch == '(') {
              depth += 1; lit.append(ch); i += 1
            } else if (ch == ')') {
              depth -= 1
              if (depth > 0) lit.append(ch)
              i += 1
            } else {
              lit.append(ch); i += 1
            }
          }
          if (lit.nonEmpty) {
            out.append(lit).append(' ')
          }
        case '<' if i + 1 < block.length && block.charAt(i + 1) != '<' =>
          val close = block.indexOf('>', i + 1)
          if (close > i + 1) {
            val hex = block.substring(i + 1, close).replaceAll("\\s+", "")
            decodePdfHex(hex).foreach(s => out.append(s).append(' '))
            i = close + 1
          } else i += 1
        case _ =>
          i += 1
      }
    }
  }

  private def decodePdfHex(hex: String): Option[String] =
    if (hex.isEmpty || !hex.forall(c => Character.digit(c, 16) >= 0)) None
    else {
      val padded = if (hex.length % 2 == 1) hex + "0" else hex
      val bytes = padded.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray
      val s =
        if (bytes.length >= 2 && (bytes(0) & 0xff) == 0xfe && (bytes(1) & 0xff) == 0xff)
          new String(bytes.drop(2), StandardCharsets.UTF_16BE)
        else
          new String(bytes, StandardCharsets.ISO_8859_1)
      Some(s).filter(_.exists(c => !c.isControl))
    }
}
