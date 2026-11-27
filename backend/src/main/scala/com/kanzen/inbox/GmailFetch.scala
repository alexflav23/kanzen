package com.kanzen.inbox

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.workspace.{PermanentIntegrationError, RetryableIntegrationError, WorkspaceAuth}
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.{ACursor, Json, parser}

import java.net.{URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.{Base64, UUID}
import scala.util.Try

/** One inbound email pulled from the source (a Gmail thread/message in the live world). */
final case class InboundEmail(
    providerThreadId: String,
    fromName: String,
    fromAddr: String,
    subject: String,
    snippet: String,
    bodyText: String,
    bodyHtml: Option[String] = None,
    providerMessageId: Option[String] = None,
    rfcMessageId: Option[String] = None
)

/** W9.1 / F25 / Issue #12 — inbound-mail seam. */
trait EmailSource {
  def fetch(inboxId: UUID, inboxAddress: String): IO[List[InboundEmail]]
}

object StubEmailSource extends EmailSource {
  def fetch(inboxId: UUID, inboxAddress: String): IO[List[InboundEmail]] =
    IO.pure(
      List(
        InboundEmail(
          s"gmt-$inboxId-1",
          "Ocado",
          "orders@ocado.com",
          "Your delivery is on its way",
          "Arriving tomorrow 08:00–09:00 — 32 items",
          "Hi, your Ocado order is out for delivery…"
        ),
        InboundEmail(
          s"gmt-$inboxId-2",
          "Stratstone Land Rover",
          "service@stratstone.com",
          "Range Rover — service due",
          "Your vehicle is due its annual service",
          "Dear customer, our records show your Range Rover is due…"
        ),
        InboundEmail(
          s"gmt-$inboxId-3",
          "Thames Water",
          "billing@thameswater.co.uk",
          "Your latest bill",
          "£120.00 due 15 June by Direct Debit",
          "Your latest statement is ready to view…"
        )
      )
    )
}

/** Issue #12 — Live Gmail API inbound sync adapter (`gmail.readonly` delegated to the operational mailbox). Uses
  * incremental `users/me/history` when `gmail_history_id` is stored (falling back cleanly on `404` expired historyId to
  * `users/me/messages`), decodes full MIME bodies, sanitizes HTML via [[HtmlSanitizer]], and updates the mailbox
  * history cursor.
  */
final class HttpGmailFetch(
    xa: Transactor[IO],
    wsAuth: WorkspaceAuth,
    apiBaseUrl: String = "https://gmail.googleapis.com",
    httpClient: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
) extends EmailSource {

  private val Scopes = List("https://www.googleapis.com/auth/gmail.readonly")

  def fetch(inboxId: UUID, inboxAddress: String): IO[List[InboundEmail]] =
    sql"""select tenant_id, address, gmail_history_id from mail_inboxes
          where id = $inboxId and deleted_at is null"""
      .query[(UUID, String, Option[String])]
      .option
      .transact(xa)
      .flatMap {
        case None => IO.pure(Nil)
        case Some((tenantId, dbAddr, historyIdOpt)) =>
          val effectiveAddr = if (inboxAddress.trim.nonEmpty) inboxAddress.trim else dbAddr
          for {
            token <- wsAuth.tokenFor(tenantId, effectiveAddr, Scopes)
            listing <- fetchMessageIds(token, historyIdOpt)
            (msgIds, latestHistoryId) = listing
            messages <- msgIds.distinct.traverse(mid => fetchFullMessage(token, mid))
            _ <- latestHistoryId
              .traverse_(hid => InboxIngestRepo.updateHistoryCursor(inboxId, tenantId, hid).transact(xa))
          } yield messages.flatten
      }

  private def getJson(token: String, pathAndQuery: String): IO[(Int, Json, Option[Long])] =
    IO.blocking {
      val req = HttpRequest
        .newBuilder(URI.create(s"${apiBaseUrl.stripSuffix("/")}$pathAndQuery"))
        .timeout(Duration.ofSeconds(10))
        .header("Authorization", s"Bearer $token")
        .header("Accept", "application/json")
        .GET()
        .build()
      httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
    }.redeemWith(
      ex =>
        IO.raiseError(RetryableIntegrationError("gmail-fetch", None, s"network error: ${ex.getClass.getSimpleName}")),
      resp => {
        val code = resp.statusCode()
        val retryAfter =
          if (resp.headers().firstValue("Retry-After").isPresent)
            Try(resp.headers().firstValue("Retry-After").get().trim.toLong).toOption
          else None
        val parsed = parser.parse(resp.body()).getOrElse(Json.Null)
        IO.pure((code, parsed, retryAfter))
      }
    )

  private def fetchMessageIds(token: String, historyIdOpt: Option[String]): IO[(List[String], Option[String])] =
    historyIdOpt match {
      case Some(hid) if hid.nonEmpty =>
        val q =
          s"/gmail/v1/users/me/history?startHistoryId=${URLEncoder.encode(hid, "UTF-8")}&historyTypes=messageAdded"
        getJson(token, q).flatMap {
          case (404, _, _) => listRecentMessages(token) // historyId expired on Google -> full list fallback
          case (code, json, retryAfter) =>
            handleStatus(code, json, retryAfter) *> {
              val c = json.hcursor
              val historyArr = c.downField("history").values.getOrElse(Iterable.empty)
              val ids = historyArr.toList.flatMap { h =>
                val added = h.hcursor.downField("messagesAdded").values.getOrElse(Iterable.empty)
                val fromAdded = added.toList.flatMap(_.hcursor.downField("message").get[String]("id").toOption)
                if (fromAdded.nonEmpty) fromAdded
                else h.hcursor.downField("messages").values.toList.flatten.flatMap(_.hcursor.get[String]("id").toOption)
              }
              val nextHist = c.get[String]("historyId").toOption.orElse(Some(hid))
              IO.pure((ids, nextHist))
            }
        }
      case _ => listRecentMessages(token)
    }

  private def listRecentMessages(token: String): IO[(List[String], Option[String])] =
    getJson(token, "/gmail/v1/users/me/messages?maxResults=25").flatMap { case (code, json, retryAfter) =>
      handleStatus(code, json, retryAfter) *> {
        val c = json.hcursor
        val ids = c
          .downField("messages")
          .values
          .getOrElse(Iterable.empty)
          .toList
          .flatMap(_.hcursor.get[String]("id").toOption)
        val nextHist = c.get[String]("historyId").toOption
        IO.pure((ids, nextHist))
      }
    }

  private def fetchFullMessage(token: String, messageId: String): IO[Option[InboundEmail]] =
    getJson(token, s"/gmail/v1/users/me/messages/${URLEncoder.encode(messageId, "UTF-8")}?format=full").flatMap {
      case (404, _, _) => IO.pure(None) // deleted between list and get
      case (code, json, retryAfter) =>
        handleStatus(code, json, retryAfter).as(HttpGmailFetch.parseGmailMessage(json))
    }

  private def handleStatus(code: Int, json: Json, retryAfter: Option[Long]): IO[Unit] =
    if (code >= 200 && code < 300) IO.unit
    else {
      val msg = json.hcursor.downField("error").get[String]("message").getOrElse(s"HTTP $code")
      if (code == 429 || code >= 500)
        IO.raiseError(RetryableIntegrationError("gmail-fetch", Some(code), msg, retryAfter))
      else IO.raiseError(PermanentIntegrationError("gmail-fetch", code, msg))
    }
}

object HttpGmailFetch {
  private def decodeB64UrlUtf8(raw: String): String =
    Try {
      val padded = raw.replace('-', '+').replace('_', '/')
      val padLen = (4 - (padded.length % 4)) % 4
      new String(Base64.getDecoder.decode(padded + ("=" * padLen)), StandardCharsets.UTF_8)
    }.getOrElse("")

  private def parseFromHeader(rawFrom: String): (String, String) = {
    val trimmed = rawFrom.trim
    val lt = trimmed.indexOf('<')
    val gt = trimmed.indexOf('>')
    if (lt >= 0 && gt > lt) {
      val name = trimmed.substring(0, lt).trim.stripPrefix("\"").stripSuffix("\"").trim
      val addr = trimmed.substring(lt + 1, gt).trim
      (if (name.nonEmpty) name else addr, addr)
    } else (trimmed, trimmed)
  }

  private def extractBodies(cursor: ACursor): (Option[String], Option[String]) = {
    val mimeType = cursor.get[String]("mimeType").getOrElse("").toLowerCase
    val dataOpt = cursor.downField("body").get[String]("data").toOption.filter(_.nonEmpty).map(decodeB64UrlUtf8)
    val parts = cursor.downField("parts").values.getOrElse(Iterable.empty).toList
    val childResults = parts.map(j => extractBodies(j.hcursor))
    val ownPlain = if (mimeType == "text/plain") dataOpt else None
    val ownHtml = if (mimeType == "text/html") dataOpt else None
    val plain = ownPlain.orElse(childResults.collectFirst { case (Some(p), _) if p.nonEmpty => p })
    val html = ownHtml.orElse(childResults.collectFirst { case (_, Some(h)) if h.nonEmpty => h })
    (plain, html)
  }

  def parseGmailMessage(json: Json): Option[InboundEmail] = {
    val c = json.hcursor
    for {
      id <- c.get[String]("id").toOption
      threadId = c.get[String]("threadId").getOrElse(id)
      snippet = c.get[String]("snippet").getOrElse("")
      payload = c.downField("payload")
      headers = payload
        .downField("headers")
        .values
        .getOrElse(Iterable.empty)
        .toList
        .flatMap { h =>
          for {
            n <- h.hcursor.get[String]("name").toOption
            v <- h.hcursor.get[String]("value").toOption
          } yield n.toLowerCase -> v
        }
        .toMap
    } yield {
      val (fromName, fromAddr) = parseFromHeader(headers.getOrElse("from", "unknown@unknown"))
      val subject = headers.getOrElse("subject", "(No subject)")
      val rfcId = headers.get("message-id").map(_.trim).filter(_.nonEmpty)
      val (plainOpt, htmlOpt) = extractBodies(payload)
      val sanitizedHtml = htmlOpt.map(HtmlSanitizer.sanitize)
      val bodyText = plainOpt.getOrElse(sanitizedHtml.map(HtmlSanitizer.toPlainText).getOrElse(snippet))
      InboundEmail(
        providerThreadId = threadId,
        fromName = fromName,
        fromAddr = fromAddr,
        subject = subject,
        snippet = snippet,
        bodyText = bodyText,
        bodyHtml = sanitizedHtml,
        providerMessageId = Some(id),
        rfcMessageId = rfcId
      )
    }
  }
}

object InboxIngestRepo {

  def updateHistoryCursor(inboxId: UUID, tenantId: UUID, historyId: String): ConnectionIO[Int] =
    sql"""update mail_inboxes set gmail_history_id = $historyId, last_synced_at = now()
          where id = $inboxId and tenant_id = $tenantId""".update.run

  /** Insert a fetched thread (+ its inbound message), idempotent on `(inbox_id, provider_thread_id)` AND `(tenant_id,
    * provider_message_id)` / `(tenant_id, thread_id, rfc_message_id)`.
    *   - If the thread is brand new, inserts both the thread and the inbound message and returns `Some(threadId)`.
    *   - If the thread already exists AND `e.providerMessageId` is `Some(pmid)` not yet recorded, appends the follow-up
    *     message idempotently and bumps `last_message_at` + `unread = true`, returning `Some(threadId)`.
    *   - Otherwise returns `None` (idempotent replay no-op).
    */
  def ingestThread(inboxId: UUID, e: InboundEmail): ConnectionIO[Option[UUID]] = {
    val safeHtml = e.bodyHtml.map(HtmlSanitizer.sanitize)
    sql"""insert into email_threads (tenant_id, owner_id, inbox_id, subject, snippet, from_name, provider_thread_id, unread)
          select i.tenant_id, i.owner_id, i.id, ${e.subject}, ${e.snippet}, ${e.fromName}, ${e.providerThreadId}, true
          from mail_inboxes i where i.id = $inboxId
          on conflict (inbox_id, provider_thread_id) where provider_thread_id is not null do nothing
          returning id""".query[UUID].option.flatMap {
      case Some(threadId) =>
        insertInboundMessage(inboxId, threadId, e, safeHtml).as(Some(threadId))
      case None =>
        e.providerMessageId match {
          case None => Option.empty[UUID].pure[ConnectionIO]
          case Some(_) =>
            sql"""select id, tenant_id from email_threads
                  where inbox_id = $inboxId and provider_thread_id = ${e.providerThreadId} limit 1"""
              .query[(UUID, UUID)]
              .option
              .flatMap {
                case None => Option.empty[UUID].pure[ConnectionIO]
                case Some((existingThreadId, tenantId)) =>
                  insertInboundMessage(inboxId, existingThreadId, e, safeHtml).flatMap { inserted =>
                    if (inserted > 0)
                      sql"""update email_threads set last_message_at = now(), unread = true, snippet = ${e.snippet}
                            where id = $existingThreadId and tenant_id = $tenantId""".update.run
                        .as(Some(existingThreadId))
                    else Option.empty[UUID].pure[ConnectionIO]
                  }
              }
        }
    }
  }

  private def insertInboundMessage(
      inboxId: UUID,
      threadId: UUID,
      e: InboundEmail,
      safeHtml: Option[String]
  ): ConnectionIO[Int] =
    sql"""insert into email_messages
            (tenant_id, owner_id, thread_id, direction, from_addr, subject, body_text, body_html, provider_message_id, rfc_message_id)
          select i.tenant_id, i.owner_id, $threadId, 'inbound', ${e.fromAddr}, ${e.subject}, ${e.bodyText}, $safeHtml,
                 ${e.providerMessageId}, ${e.rfcMessageId}
          from mail_inboxes i where i.id = $inboxId
          on conflict do nothing""".update.run
}
