package com.kanzen.inbox

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.agent.{ClassificationRunRepo, EmailClassificationInput, EmailClassifier}
import com.kanzen.docs.DocumentRepo
import com.kanzen.s3.ObjectStore
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor

import java.io.ByteArrayOutputStream
import java.nio.charset.{Charset, StandardCharsets}
import java.util.{Base64, UUID}
import scala.util.Try

/** Issue #39 — Attachment malware, executable/script extension, MIME/magic-header mismatch, and payload size gate. Runs
  * BEFORE any attachment is exposed for download or linked into the household evidence store.
  */
object AttachmentSafetyGate {
  val DefaultMaxAttachmentBytes: Long = 15L * 1024L * 1024L // 15 MB

  val EicarSignature: String =
    "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*"

  private val DangerousExtensions: Set[String] = Set(
    "exe",
    "bat",
    "cmd",
    "com",
    "scr",
    "pif",
    "msi",
    "msp",
    "vbs",
    "vbe",
    "js",
    "jse",
    "wsf",
    "wsh",
    "ps1",
    "psm1",
    "sh",
    "bash",
    "zsh",
    "csh",
    "hta",
    "jar",
    "jnlp",
    "apk",
    "app",
    "dmg",
    "iso",
    "img",
    "dll",
    "sys",
    "cpl",
    "reg",
    "lnk",
    "docm",
    "xlsm",
    "pptm",
    " dotm",
    "xltm"
  ).map(_.trim)

  final case class Verdict(status: String, reason: Option[String]) {
    def isClean: Boolean = status == "clean"
  }

  private def extensionsOf(filename: String): List[String] =
    filename.trim.toLowerCase.split('.').drop(1).map(_.trim).filter(_.nonEmpty).toList

  private def startsWithAscii(bytes: Array[Byte], prefix: String): Boolean = {
    val p = prefix.getBytes(StandardCharsets.US_ASCII)
    bytes.length >= p.length && p.indices.forall(i => bytes(i) == p(i))
  }

  private def startsWithBytes(bytes: Array[Byte], magic: Array[Byte]): Boolean =
    bytes.length >= magic.length && magic.indices.forall(i => bytes(i) == magic(i))

  def inspect(
      filename: String,
      declaredContentType: Option[String],
      bytes: Array[Byte],
      maxBytes: Long = DefaultMaxAttachmentBytes
  ): Verdict = {
    val asciiSample =
      new String(bytes.take(4096), StandardCharsets.ISO_8859_1)
    val exts = extensionsOf(filename)
    val lastExt = exts.lastOption.getOrElse("")
    val mime = declaredContentType.map(_.split(';').head.trim.toLowerCase).getOrElse("application/octet-stream")

    val isMzPe = bytes.length >= 2 && bytes(0) == 'M'.toByte && bytes(1) == 'Z'.toByte
    val isElf = startsWithBytes(bytes, Array(0x7f.toByte, 'E'.toByte, 'L'.toByte, 'F'.toByte))
    val isShebangExec = startsWithAscii(bytes, "#!/") && (mime.startsWith("application/") || lastExt != "txt")

    if (asciiSample.contains(EicarSignature)) {
      Verdict("blocked", Some("malware_signature_eicar"))
    } else if (bytes.length.toLong > maxBytes) {
      Verdict("quarantined", Some(s"oversized_attachment (${bytes.length} bytes > $maxBytes max)"))
    } else if (exts.exists(DangerousExtensions.contains)) {
      Verdict("quarantined", Some(s"dangerous_extension (${exts.filter(DangerousExtensions.contains).mkString(",")})"))
    } else if (
      mime.contains("x-msdownload") || mime.contains("x-executable") || mime.contains("x-sh") ||
      mime == "application/javascript" || mime == "text/javascript"
    ) {
      Verdict("quarantined", Some(s"dangerous_mime_type ($mime)"))
    } else if (isMzPe || isElf || isShebangExec) {
      Verdict("quarantined", Some("executable_magic_header"))
    } else if ((mime == "application/pdf" || lastExt == "pdf") && !startsWithAscii(bytes, "%PDF-")) {
      Verdict("quarantined", Some("mime_magic_mismatch (expected %PDF- header)"))
    } else if (
      (mime == "image/png" || lastExt == "png") &&
      !startsWithBytes(bytes, Array(0x89.toByte, 0x50.toByte, 0x4e.toByte, 0x47.toByte))
    ) {
      Verdict("quarantined", Some("mime_magic_mismatch (expected PNG header)"))
    } else if (
      (mime == "image/jpeg" || lastExt == "jpg" || lastExt == "jpeg") &&
      !startsWithBytes(bytes, Array(0xff.toByte, 0xd8.toByte, 0xff.toByte))
    ) {
      Verdict("quarantined", Some("mime_magic_mismatch (expected JPEG header)"))
    } else {
      Verdict("clean", None)
    }
  }
}

final case class ParsedEmlAttachment(
    filename: String,
    contentType: String,
    bytes: Array[Byte]
)

final case class ParsedEmlMessage(
    rfcMessageId: Option[String],
    inReplyTo: Option[String],
    fromName: String,
    fromAddr: String,
    toAddrs: List[String],
    subject: String,
    bodyText: String,
    bodyHtml: Option[String],
    attachments: List[ParsedEmlAttachment]
)

/** Pure RFC-5322 / MIME `.eml` parser supporting folded headers, RFC-2047 encoded words, `multipart/mixed`,
  * `multipart/alternative`, `multipart/related`, `base64`, and `quoted-printable` parts (#39).
  */
object EmlParser {
  private val encodedWordRx = """=\?([^?]+)\?([bBqQ])\?([^?]*)\?=""".r

  def decodeRfc2047(value: String): String =
    encodedWordRx.replaceAllIn(
      value,
      m => {
        val cs = Try(Charset.forName(m.group(1))).getOrElse(StandardCharsets.UTF_8)
        val enc = m.group(2).toUpperCase
        val data = m.group(3)
        val decoded =
          if (enc == "B")
            Try(new String(Base64.getMimeDecoder.decode(data), cs)).getOrElse(data)
          else
            new String(decodeQuotedPrintable(data.replace('_', ' ').getBytes(StandardCharsets.ISO_8859_1)), cs)
        java.util.regex.Matcher.quoteReplacement(decoded)
      }
    )

  def decodeQuotedPrintable(raw: Array[Byte]): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    var i = 0
    while (i < raw.length) {
      val b = raw(i)
      if (b == '='.toByte && i + 1 < raw.length) {
        if (raw(i + 1) == '\r'.toByte && i + 2 < raw.length && raw(i + 2) == '\n'.toByte) {
          i += 3
        } else if (raw(i + 1) == '\n'.toByte) {
          i += 2
        } else if (i + 2 < raw.length) {
          val h1 = Character.digit(raw(i + 1).toChar, 16)
          val h2 = Character.digit(raw(i + 2).toChar, 16)
          if (h1 >= 0 && h2 >= 0) {
            out.write((h1 << 4) | h2)
            i += 3
          } else {
            out.write(b.toInt)
            i += 1
          }
        } else {
          out.write(b.toInt)
          i += 1
        }
      } else {
        out.write(b.toInt)
        i += 1
      }
    }
    out.toByteArray
  }

  private def splitHeaderAndBody(raw: Array[Byte]): (Map[String, List[String]], Array[Byte]) = {
    var splitIdx = -1
    var sepLen = 4
    var i = 0
    while (i < raw.length - 1 && splitIdx < 0) {
      if (i + 3 < raw.length && raw(i) == '\r' && raw(i + 1) == '\n' && raw(i + 2) == '\r' && raw(i + 3) == '\n') {
        splitIdx = i
        sepLen = 4
      } else if (raw(i) == '\n' && raw(i + 1) == '\n') {
        splitIdx = i
        sepLen = 2
      }
      i += 1
    }
    val (headerBytes, bodyBytes) =
      if (splitIdx >= 0) (raw.slice(0, splitIdx), raw.slice(splitIdx + sepLen, raw.length))
      else (raw, Array.emptyByteArray)

    val headerText = new String(headerBytes, StandardCharsets.UTF_8)
    val unfolded = headerText.replaceAll("\r?\n[ \t]+", " ")
    val map = scala.collection.mutable.Map.empty[String, List[String]]
    unfolded.split("\r?\n").foreach { line =>
      val colon = line.indexOf(':')
      if (colon > 0) {
        val k = line.substring(0, colon).trim.toLowerCase
        val v = decodeRfc2047(line.substring(colon + 1).trim)
        map.update(k, map.getOrElse(k, Nil) :+ v)
      }
    }
    (map.toMap, bodyBytes)
  }

  private def extractParam(headerVal: String, paramName: String): Option[String] = {
    val rx = s"""(?i)\\b${java.util.regex.Pattern.quote(paramName)}\\s*=\\s*(?:"([^"]+)"|([^;\\s]+))""".r
    rx.findFirstMatchIn(headerVal).flatMap(m => Option(m.group(1)).orElse(Option(m.group(2)))).map(decodeRfc2047)
  }

  private def decodeTransfer(bytes: Array[Byte], cte: String): Array[Byte] =
    cte.trim.toLowerCase match {
      case "base64" =>
        val cleaned = new String(bytes, StandardCharsets.ISO_8859_1).replaceAll("[^A-Za-z0-9+/=]", "")
        Try(Base64.getDecoder.decode(cleaned)).getOrElse(bytes)
      case "quoted-printable" =>
        decodeQuotedPrintable(bytes)
      case _ => bytes
    }

  private def splitMultipart(body: Array[Byte], boundary: String): List[Array[Byte]] = {
    val text = new String(body, StandardCharsets.ISO_8859_1)
    val marker = s"--$boundary"
    val segments = text.split(java.util.regex.Pattern.quote(marker)).toList.drop(1)
    segments.flatMap { seg =>
      if (seg.startsWith("--")) None
      else {
        val trimmed = seg.stripPrefix("\r\n").stripPrefix("\n")
        val cleanEnd =
          if (trimmed.endsWith("\r\n")) trimmed.dropRight(2)
          else if (trimmed.endsWith("\n")) trimmed.dropRight(1)
          else trimmed
        if (cleanEnd.trim.isEmpty) None else Some(cleanEnd.getBytes(StandardCharsets.ISO_8859_1))
      }
    }
  }

  private def walkPart(
      rawPart: Array[Byte]
  ): (List[String], List[String], List[ParsedEmlAttachment]) = {
    val (headers, body) = splitHeaderAndBody(rawPart)
    val ctFull = headers.get("content-type").flatMap(_.headOption).getOrElse("text/plain; charset=utf-8")
    val mime = ctFull.split(';').head.trim.toLowerCase
    val charset = extractParam(ctFull, "charset")
      .flatMap(c => Try(Charset.forName(c)).toOption)
      .getOrElse(StandardCharsets.UTF_8)
    val disp = headers.get("content-disposition").flatMap(_.headOption).getOrElse("")
    val cte = headers.get("content-transfer-encoding").flatMap(_.headOption).getOrElse("7bit")
    val filenameOpt = extractParam(disp, "filename").orElse(extractParam(ctFull, "name"))

    if (mime.startsWith("multipart/")) {
      extractParam(ctFull, "boundary") match {
        case None => (Nil, Nil, Nil)
        case Some(b) =>
          splitMultipart(body, b).foldLeft((List.empty[String], List.empty[String], List.empty[ParsedEmlAttachment])) {
            case ((ps, hs, as), child) =>
              val (cp, ch, ca) = walkPart(child)
              (ps ++ cp, hs ++ ch, as ++ ca)
          }
      }
    } else {
      val decoded = decodeTransfer(body, cte)
      val isAttachment = disp.toLowerCase.startsWith("attachment") || filenameOpt.isDefined
      if (isAttachment) {
        val fname = filenameOpt.filter(_.trim.nonEmpty).getOrElse("attachment.bin")
        (Nil, Nil, List(ParsedEmlAttachment(fname, mime, decoded)))
      } else if (mime == "text/html") {
        (Nil, List(new String(decoded, charset)), Nil)
      } else if (mime.startsWith("text/")) {
        (List(new String(decoded, charset)), Nil, Nil)
      } else {
        (Nil, Nil, List(ParsedEmlAttachment(filenameOpt.getOrElse("part.bin"), mime, decoded)))
      }
    }
  }

  private def parseSingleAddr(raw: String): (String, String) = {
    val t = raw.trim
    val lt = t.indexOf('<')
    val gt = t.indexOf('>')
    if (lt >= 0 && gt > lt) {
      val name = t.substring(0, lt).trim.stripPrefix("\"").stripSuffix("\"").trim
      val addr = t.substring(lt + 1, gt).trim
      (if (name.nonEmpty) name else addr, addr)
    } else (t, t)
  }

  private def extractEmailList(values: List[String]): List[String] =
    values
      .flatMap(_.split(','))
      .map(s => parseSingleAddr(s)._2.toLowerCase.trim)
      .filter(_.contains("@"))
      .distinct

  def parse(rawEml: Array[Byte]): Either[String, ParsedEmlMessage] =
    if (rawEml == null || rawEml.isEmpty) Left("empty .eml payload")
    else {
      val (headers, _) = splitHeaderAndBody(rawEml)
      if (headers.isEmpty) Left("malformed .eml payload: missing RFC-5322 headers")
      else {
        val (plains, htmls, atts) = walkPart(rawEml)
        val fromRaw = headers.get("from").flatMap(_.headOption).getOrElse("unknown@unknown")
        val (fromName, fromAddr) = parseSingleAddr(fromRaw)
        val toRecipients = extractEmailList(
          headers.getOrElse("delivered-to", Nil) ++
            headers.getOrElse("x-original-to", Nil) ++
            headers.getOrElse("to", Nil) ++
            headers.getOrElse("cc", Nil)
        )
        val subject = headers.get("subject").flatMap(_.headOption).filter(_.nonEmpty).getOrElse("(No subject)")
        val rfcId = headers.get("message-id").flatMap(_.headOption).map(_.trim).filter(_.nonEmpty)
        val inReplyTo = headers.get("in-reply-to").flatMap(_.headOption).map(_.trim).filter(_.nonEmpty)
        val sanitizedHtml = htmls.headOption.map(HtmlSanitizer.sanitize)
        val plainText = plains.headOption
          .map(_.trim)
          .filter(_.nonEmpty)
          .orElse(sanitizedHtml.map(HtmlSanitizer.toPlainText))
          .getOrElse("")

        Right(
          ParsedEmlMessage(
            rfcMessageId = rfcId,
            inReplyTo = inReplyTo,
            fromName = fromName,
            fromAddr = fromAddr,
            toAddrs = toRecipients,
            subject = subject,
            bodyText = plainText,
            bodyHtml = sanitizedHtml,
            attachments = atts
          )
        )
      }
    }
}

final case class IngestedAttachmentView(
    id: UUID,
    filename: String,
    contentType: String,
    sizeBytes: Long,
    quarantineStatus: String,
    quarantineReason: Option[String],
    documentId: Option[UUID]
)

final case class EmlIngestOutcome(
    threadId: UUID,
    messageId: UUID,
    rawDocumentId: UUID,
    inboxId: UUID,
    deduped: Boolean,
    classificationRunId: Option[UUID],
    classificationStatus: Option[String],
    proposedActionIds: List[UUID],
    attachments: List[IngestedAttachmentView]
)

/** Issue #39 — End-to-end safe `.eml` / PubSub / MX catch-all ingestion pipeline:
  *   1. Deduplicates idempotently on `(tenant_id, rfc_message_id)` or raw `.eml` SHA-256. 2. Stores raw `.eml` bytes
  *      immutably in `ObjectStore` + `documents`. 3. Resolves target mailbox (exact `To`/`Delivered-To` match ->
  *      `catch_all` -> fallback shared mailbox). 4. Sanitizes HTML (`HtmlSanitizer`), runs `AttachmentSafetyGate`
  *      (`clean | quarantined | blocked`), and files ONLY `clean` attachments into `ObjectStore` + `documents`. 5. Runs
  *      `EmailClassifier` and records `email_classification_runs` + human-review `agent_actions` proposals.
  */
object EmlIngestService {
  private def extOf(name: String): String = {
    val i = name.lastIndexOf('.')
    if (i > 0 && i < name.length - 1) name.substring(i + 1).toLowerCase.replaceAll("[^a-z0-9]", "").take(8) else "bin"
  }

  private def resolveMailbox(
      tenantId: UUID,
      explicitInboxId: Option[UUID],
      recipients: List[String]
  ): ConnectionIO[Option[(UUID, UUID, Option[UUID])]] =
    explicitInboxId match {
      case Some(iid) =>
        sql"""select id, owner_id, property_id from mail_inboxes
              where id = $iid and tenant_id = $tenantId and deleted_at is null"""
          .query[(UUID, UUID, Option[UUID])]
          .option
      case None =>
        sql"""select id, owner_id, property_id, lower(address), kind from mail_inboxes
              where tenant_id = $tenantId and deleted_at is null order by created_at"""
          .query[(UUID, UUID, Option[UUID], String, String)]
          .to[List]
          .map { rows =>
            val exact = rows.find { case (_, _, _, addr, _) => recipients.contains(addr) }
            val catchAll = rows.find { case (_, _, _, _, kind) => kind == "catch_all" }
            val deliveries = rows.find { case (_, _, _, addr, _) => addr.startsWith("deliveries@") }
            exact
              .orElse(catchAll)
              .orElse(deliveries)
              .orElse(rows.headOption)
              .map { case (id, owner, prop, _, _) => (id, owner, prop) }
          }
    }

  def ingest(
      xa: Transactor[IO],
      store: ObjectStore,
      classifier: EmailClassifier,
      tenantId: UUID,
      actorUserId: UUID,
      rawEmlBytes: Array[Byte],
      explicitInboxId: Option[UUID] = None,
      providerThreadId: Option[String] = None,
      maxAttachmentBytes: Long = AttachmentSafetyGate.DefaultMaxAttachmentBytes
  ): IO[Either[String, EmlIngestOutcome]] =
    EmlParser.parse(rawEmlBytes) match {
      case Left(err) => IO.pure(Left(err))
      case Right(parsed) =>
        val rawSha = ObjectStore.sha256Hex(rawEmlBytes)
        val syntheticRfcId = parsed.rfcMessageId.getOrElse(s"<sha256-$rawSha@kanzen.ingest>")

        // 1. Check idempotent replay + resolve mailbox
        val preTx = for {
          existingMsg <-
            sql"""select m.id, m.thread_id, coalesce(m.raw_document_id, '00000000-0000-0000-0000-000000000000'::uuid), t.inbox_id
                  from email_messages m
                  join email_threads t on t.id = m.thread_id and t.tenant_id = $tenantId
                  where m.tenant_id = $tenantId and m.rfc_message_id = $syntheticRfcId limit 1"""
              .query[(UUID, UUID, UUID, UUID)]
              .option
          mbOpt <- resolveMailbox(tenantId, explicitInboxId, parsed.toAddrs)
        } yield (existingMsg, mbOpt)

        preTx.transact(xa).flatMap {
          case (Some((msgId, threadId, rawDocId, inboxId)), _) =>
            loadExistingAttachments(tenantId, msgId).transact(xa).map { existingAtts =>
              Right(
                EmlIngestOutcome(
                  threadId = threadId,
                  messageId = msgId,
                  rawDocumentId = rawDocId,
                  inboxId = inboxId,
                  deduped = true,
                  classificationRunId = None,
                  classificationStatus = None,
                  proposedActionIds = Nil,
                  attachments = existingAtts
                )
              )
            }
          case (None, None) =>
            IO.pure(Left("no mailbox configured for tenant to receive inbound .eml"))
          case (None, Some((inboxId, ownerId, propertyId))) =>
            for {
              // 2. Store raw .eml in ObjectStore + documents
              existingRawDoc <- DocumentRepo.findBySha256(rawSha, tenantId).transact(xa)
              rawDoc <- existingRawDoc match {
                case Some(d) => IO.pure(d)
                case None =>
                  val rawDocId = UUID.randomUUID()
                  val rawKey = s"tenants/$tenantId/emails/$rawDocId/raw.eml"
                  val safeSubjSlug = parsed.subject.replaceAll("[^A-Za-z0-9._-]+", "-").stripPrefix("-").take(48)
                  val docName = s"${if (safeSubjSlug.nonEmpty) safeSubjSlug else "message"}.eml"
                  store.put(rawKey, "message/rfc822", rawEmlBytes) *>
                    DocumentRepo
                      .insert(
                        rawDocId,
                        ownerId,
                        tenantId,
                        docName,
                        "other",
                        Some("message/rfc822"),
                        Some(rawEmlBytes.length.toLong),
                        rawKey,
                        rawSha,
                        "household",
                        "agent",
                        propertyId
                      )
                      .transact(xa)
              }

              // 3. Evaluate AttachmentSafetyGate & store ONLY clean attachments in ObjectStore + documents
              preparedAttachments <- parsed.attachments.traverse { att =>
                val verdict =
                  AttachmentSafetyGate.inspect(att.filename, Some(att.contentType), att.bytes, maxAttachmentBytes)
                val attSha = ObjectStore.sha256Hex(att.bytes)
                if (verdict.isClean) {
                  DocumentRepo.findBySha256(attSha, tenantId).transact(xa).flatMap {
                    case Some(existingDoc) =>
                      IO.pure((att, verdict, attSha, Some(existingDoc.id)))
                    case None =>
                      val docId = UUID.randomUUID()
                      val key = s"tenants/$tenantId/attachments/$docId/original.${extOf(att.filename)}"
                      store.put(key, att.contentType, att.bytes) *>
                        DocumentRepo
                          .insert(
                            docId,
                            ownerId,
                            tenantId,
                            att.filename,
                            "other",
                            Some(att.contentType),
                            Some(att.bytes.length.toLong),
                            key,
                            attSha,
                            "household",
                            "agent",
                            propertyId
                          )
                          .transact(xa)
                          .map(d => (att, verdict, attSha, Some(d.id)))
                  }
                } else {
                  // Quarantined or blocked: NEVER expose in documents or store executable/malware in public gallery
                  IO.pure((att, verdict, attSha, Option.empty[UUID]))
                }
              }

              // 4. Run constrained EmailClassifier
              classOutcome <- classifier.classify(
                EmailClassificationInput(
                  fromAddr = parsed.fromAddr,
                  toAddr = parsed.toAddrs.headOption,
                  subject = parsed.subject,
                  bodyText = parsed.bodyText,
                  attachmentNames = parsed.attachments.map(_.filename)
                )
              )

              // 5. Commit thread, message, attachment metadata, and classification run + proposals atomically
              isSpam = classOutcome match {
                case s: com.kanzen.agent.ClassificationOutcome.Succeeded => s.category == "Spam"
                case _ => false
              }
              snippet = parsed.bodyText.replaceAll("\\s+", " ").take(140)
              effProviderThread = providerThreadId.orElse(parsed.inReplyTo).orElse(Some(syntheticRfcId))

              committed <- (for {
                existingThreadOpt <- effProviderThread.flatTraverse { pt =>
                  sql"""select id from email_threads
                        where tenant_id = $tenantId and inbox_id = $inboxId and provider_thread_id = $pt limit 1"""
                    .query[UUID]
                    .option
                }
                threadId <- existingThreadOpt match {
                  case Some(tid) =>
                    sql"""update email_threads
                          set last_message_at = now(), unread = true, snippet = $snippet,
                              has_attachments = has_attachments or ${preparedAttachments.nonEmpty}
                          where id = $tid and tenant_id = $tenantId""".update.run.as(tid)
                  case None =>
                    sql"""insert into email_threads
                            (tenant_id, owner_id, inbox_id, subject, snippet, from_name, provider_thread_id,
                             unread, has_attachments, spam)
                          values ($tenantId, $ownerId, $inboxId, ${parsed.subject}, $snippet, ${parsed.fromName},
                                  $effProviderThread, true, ${preparedAttachments.nonEmpty}, $isSpam)
                          returning id""".query[UUID].unique
                }
                toStr = Option(parsed.toAddrs.mkString(", ")).filter(_.nonEmpty)
                msgId <-
                  sql"""insert into email_messages
                          (tenant_id, owner_id, thread_id, direction, from_addr, to_addrs, subject,
                           body_text, body_html, rfc_message_id, raw_document_id)
                        values ($tenantId, $ownerId, $threadId, 'inbound', ${parsed.fromAddr}, $toStr, ${parsed.subject},
                                ${parsed.bodyText}, ${parsed.bodyHtml}, $syntheticRfcId, ${rawDoc.id})
                        returning id""".query[UUID].unique
                _ <- DocumentRepo.link(rawDoc.id, "email_thread", threadId, Some("raw_eml"), tenantId)
                attViews <- preparedAttachments.traverse { case (att, verdict, sha, docIdOpt) =>
                  val isSafe = verdict.isClean
                  for {
                    attId <-
                      sql"""insert into email_attachments
                              (tenant_id, message_id, document_id, filename, content_type, size_bytes,
                               scanned, safe, quarantine_status, quarantine_reason, sha256)
                            values ($tenantId, $msgId, $docIdOpt, ${att.filename}, ${att.contentType}, ${att.bytes.length.toLong},
                                    true, $isSafe, ${verdict.status}, ${verdict.reason}, $sha)
                            returning id""".query[UUID].unique
                    _ <- docIdOpt
                      .traverse_(did => DocumentRepo.link(did, "email_thread", threadId, Some("attachment"), tenantId))
                  } yield IngestedAttachmentView(
                    id = attId,
                    filename = att.filename,
                    contentType = att.contentType,
                    sizeBytes = att.bytes.length.toLong,
                    quarantineStatus = verdict.status,
                    quarantineReason = verdict.reason,
                    documentId = docIdOpt
                  )
                }
                runRes <- ClassificationRunRepo.recordAndPropose(
                  tenantId = tenantId,
                  threadId = Some(threadId),
                  messageId = Some(msgId),
                  emailId = None,
                  outcome = classOutcome
                )
                (runId, propIds) = runRes
                runStatus <-
                  sql"select status from email_classification_runs where id = $runId and tenant_id = $tenantId"
                    .query[String]
                    .unique
              } yield EmlIngestOutcome(
                threadId = threadId,
                messageId = msgId,
                rawDocumentId = rawDoc.id,
                inboxId = inboxId,
                deduped = false,
                classificationRunId = Some(runId),
                classificationStatus = Some(runStatus),
                proposedActionIds = propIds,
                attachments = attViews
              )).transact(xa)
            } yield Right(committed)
        }
    }

  private def loadExistingAttachments(tenantId: UUID, messageId: UUID): ConnectionIO[List[IngestedAttachmentView]] =
    sql"""select id, filename, coalesce(content_type, 'application/octet-stream'), coalesce(size_bytes, 0),
                 quarantine_status, quarantine_reason, document_id
          from email_attachments
          where tenant_id = $tenantId and message_id = $messageId
          order by filename"""
      .query[IngestedAttachmentView]
      .to[List]
}
