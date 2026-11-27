package com.kanzen.inbox

/** Issue #39 — Server-side defence-in-depth HTML sanitizer for both inbound rich emails and outbound replies/drafts.
  *
  * Strips executable/active containers (`<script>`, `<iframe>`, `<object>`, `<embed>`, `<applet>`, `<svg>`, `<math>`,
  * `<form>`, `<style>`, `<link>`, `<meta>`, `<base>`), inline event handlers (`on*=`), dangerous URI schemes
  * (`javascript:`, `vbscript:`, `data:text/html`, `data:application/`, `data:image/svg` — even when obfuscated with
  * HTML numeric/hex entities or whitespace), external CSS `@import`/`url()`/`expression()`, and hidden-DOM cloaking
  * styles (`display:none`, `visibility:hidden`, `opacity:0`, `font-size:0`) that could hide prompt-injection or
  * phishing text from human reviewers.
  */
object HtmlSanitizer {
  private val pairedDangerousTags =
    "(?is)<\\s*(script|style|iframe|object|embed|applet|svg|math|form|noscript|template)\\b[^>]*>.*?<\\s*/\\s*\\1\\s*>"

  private val standaloneDangerousTags =
    "(?is)<\\s*/?\\s*(script|style|iframe|object|embed|applet|svg|math|form|input|button|select|textarea|meta|link|base|frame|frameset)\\b[^>]*>"

  private val htmlComments = "(?is)<!--[\\s\\S]*?-->"

  private val inlineEventQuoted = """(?is)\s+on[a-z0-9_-]+\s*=\s*(?:"[^"]*"|'[^']*')"""
  private val inlineEventUnquoted = """(?is)\s+on[a-z0-9_-]+\s*=\s*[^\s>"']+"""
  private val srcdocAttr = """(?is)\s+srcdoc\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>"']+)"""

  private val urlAttrPattern =
    """(?is)\b(href|src|xlink:href|action|formaction|poster|background)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>"']+))""".r

  private val styleAttrPattern =
    """(?is)\s+style\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>"']+))""".r

  private def decodeEntities(raw: String): String = {
    val decHex = "&#[xX]([0-9a-fA-F]+);?".r.replaceAllIn(
      raw,
      m =>
        scala.util
          .Try(Integer.parseInt(m.group(1), 16).toChar.toString)
          .getOrElse("")
    )
    val decNum = "&#([0-9]+);?".r.replaceAllIn(
      decHex,
      m =>
        scala.util
          .Try(Integer.parseInt(m.group(1), 10).toChar.toString)
          .getOrElse("")
    )
    decNum
      .replace("&colon;", ":")
      .replace("&tab;", "")
      .replace("&newline;", "")
  }

  private def isUnsafeUrl(rawUrl: String): Boolean = {
    val normalized = decodeEntities(rawUrl)
      .replaceAll("[\\u0000-\\u0020]+", "")
      .toLowerCase
    normalized.startsWith("javascript:") ||
    normalized.startsWith("vbscript:") ||
    normalized.startsWith("data:text/html") ||
    normalized.startsWith("data:application/") ||
    normalized.startsWith("data:image/svg") ||
    normalized.startsWith("file:")
  }

  private def sanitizeStyleValue(rawStyle: String): Option[String] = {
    val decoded = decodeEntities(rawStyle)
    // Drop @import, url(...), expression(...) and hidden-content cloaking declarations
    val withoutImports = decoded.replaceAll("(?is)@import\\b[^;]*;?", "")
    val decls = withoutImports
      .split(';')
      .map(_.trim)
      .filter(_.nonEmpty)
      .filterNot { d =>
        val low = d.toLowerCase.replaceAll("\\s+", "")
        low.contains("url(") ||
        low.contains("expression(") ||
        low.contains("javascript:") ||
        low.startsWith("-moz-binding") ||
        low.startsWith("behavior:") ||
        low.startsWith("display:none") ||
        low.startsWith("visibility:hidden") ||
        low.startsWith("opacity:0") ||
        low.startsWith("font-size:0") ||
        low.startsWith("height:0") ||
        low.startsWith("width:0")
      }
    if (decls.isEmpty) None else Some(decls.mkString("; ").replace("\"", ""))
  }

  def sanitize(html: String): String = {
    if (html == null || html.isEmpty) ""
    else {
      // Iterate paired removal twice to defeat nested `<scr<script>...</script>ipt>` tricks
      val pass1 = html
        .replaceAll(htmlComments, "")
        .replaceAll(pairedDangerousTags, "")
        .replaceAll(pairedDangerousTags, "")
        .replaceAll(standaloneDangerousTags, "")
        .replaceAll(inlineEventQuoted, "")
        .replaceAll(inlineEventUnquoted, "")
        .replaceAll(srcdocAttr, "")
        .replaceAll("(?is)@import\\b[^;\"'<>]*;?", "")

      val pass2 = urlAttrPattern.replaceAllIn(
        pass1,
        m => {
          val attr = m.group(1)
          val rawVal = Option(m.group(2)).orElse(Option(m.group(3))).orElse(Option(m.group(4))).getOrElse("")
          val safeVal = if (isUnsafeUrl(rawVal)) "#" else rawVal.replace("\"", "&quot;")
          java.util.regex.Matcher.quoteReplacement(s"""$attr="$safeVal"""")
        }
      )

      styleAttrPattern.replaceAllIn(
        pass2,
        m => {
          val rawStyle = Option(m.group(1)).orElse(Option(m.group(2))).orElse(Option(m.group(3))).getOrElse("")
          sanitizeStyleValue(rawStyle) match {
            case None => ""
            case Some(clean) => java.util.regex.Matcher.quoteReplacement(s""" style="$clean"""")
          }
        }
      )
    }
  }

  def toPlainText(html: String): String =
    sanitize(html)
      .replaceAll("(?is)<br\\s*/?>", "\n")
      .replaceAll("(?is)</(p|div|li|tr|h[1-6])>", "\n")
      .replaceAll("(?is)<[^>]+>", "")
      .replace("&nbsp;", " ")
      .replace("&amp;", "&")
      .replace("&lt;", "<")
      .replace("&gt;", ">")
      .replace("&quot;", "\"")
      .trim
}
