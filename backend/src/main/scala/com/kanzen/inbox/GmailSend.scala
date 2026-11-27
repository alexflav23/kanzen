package com.kanzen.inbox

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.workspace.{PermanentIntegrationError, QueueRetryPolicy, RetryableIntegrationError, WorkspaceAuth}
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.{Json, parser}
import io.circe.syntax._

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.time.{Duration, Instant}
import java.util.{Base64, UUID}
import scala.util.Try

/** A queued outbound Gmail dispatch (durable; the worker drains it). */
final case class GmailSendTask(
    id: UUID,
    tenantId: UUID,
    threadId: UUID,
    messageId: UUID,
    attempts: Int = 0,
    maxAttempts: Int = 5
)

/** Queue inspection row surfaced in Workspace queue health (#12). */
final case class GmailQueueItemView(
    id: UUID,
    threadId: UUID,
    messageId: UUID,
    status: String,
    attempts: Int,
    maxAttempts: Int,
    lastError: Option[String],
    nextAttemptAt: Instant,
    deadLetteredAt: Option[Instant]
)

object GmailSendQueueRepo {

  /** Enqueue a dispatch for a recorded outbound message (idempotent on `message_id`; tenant from the thread). */
  def enqueue(threadId: UUID, messageId: UUID): ConnectionIO[Int] =
    sql"""insert into gmail_send_queue (tenant_id, thread_id, message_id, idempotency_key)
          values (coalesce((select tenant_id from email_threads where id = $threadId),
                           '7e000000-0000-0000-0000-000000000001'::uuid),
                  $threadId,
                  $messageId,
                  ${s"<kanzen-$messageId@kanzen>"})
          on conflict (message_id) do nothing""".update.run

  def eligible(limit: Int, now: Instant): ConnectionIO[List[GmailSendTask]] =
    sql"""select id, tenant_id, thread_id, message_id, attempts, max_attempts from gmail_send_queue
          where status in ('pending', 'retrying') and next_attempt_at <= $now
          order by next_attempt_at, created_at limit $limit"""
      .query[GmailSendTask]
      .to[List]

  def pending(limit: Int): ConnectionIO[List[GmailSendTask]] =
    eligible(limit, Instant.now())

  def markSent(id: UUID, providerMessageId: String): ConnectionIO[Int] =
    sql"""update gmail_send_queue set status = 'sent', provider_message_id = $providerMessageId,
          attempts = attempts + 1, sent_at = now(), last_error = null, dead_lettered_at = null
          where id = $id""".update.run

  /** Permanent failure (e.g. Workspace not connected or non-retryable 400/403). */
  def markFailed(id: UUID, err: String): ConnectionIO[Int] =
    sql"""update gmail_send_queue set status = 'failed', attempts = attempts + 1, last_error = $err
          where id = $id""".update.run

  /** Bounded retry with exponential backoff: stays `retrying` with future `next_attempt_at` until `attempts + 1 >=
    * max_attempts`, at which point it transitions to `dead_letter`.
    */
  def recordRetryOrDeadLetter(
      id: UUID,
      currentAttempts: Int,
      maxAttempts: Int,
      err: String,
      now: Instant,
      baseDelaySeconds: Long = QueueRetryPolicy.DefaultBaseDelaySeconds,
      retryAfterSeconds: Option[Long] = None
  ): ConnectionIO[String] = {
    val nextAttempts = currentAttempts + 1
    if (nextAttempts >= maxAttempts) {
      sql"""update gmail_send_queue
            set status = 'dead_letter', attempts = $nextAttempts, last_error = $err, dead_lettered_at = $now
            where id = $id""".update.run.as("dead_letter")
    } else {
      val delaySec =
        QueueRetryPolicy.backoffSeconds(nextAttempts, baseDelaySeconds, retryAfterSeconds = retryAfterSeconds)
      val nextAt = now.plusSeconds(delaySec)
      sql"""update gmail_send_queue
            set status = 'retrying', attempts = $nextAttempts, last_error = $err, next_attempt_at = $nextAt
            where id = $id""".update.run.as("retrying")
    }
  }

  def countsByStatus(tenantId: UUID): ConnectionIO[Map[String, Long]] =
    sql"""select status, count(*) from gmail_send_queue
          where tenant_id = $tenantId group by status"""
      .query[(String, Long)]
      .to[List]
      .map(_.toMap)

  def listAttentionItems(tenantId: UUID, limit: Int = 25): ConnectionIO[List[GmailQueueItemView]] =
    sql"""select id, thread_id, message_id, status, attempts, max_attempts, last_error, next_attempt_at, dead_lettered_at
          from gmail_send_queue
          where tenant_id = $tenantId and status in ('pending', 'retrying', 'dead_letter', 'failed')
          order by created_at desc limit $limit"""
      .query[GmailQueueItemView]
      .to[List]

  /** Operator recovery (#12): re-arm `dead_letter`, `failed`, or `retrying` queue items for immediate pickup. */
  def operatorRetry(tenantId: UUID, itemId: Option[UUID], now: Instant = Instant.now()): ConnectionIO[Int] =
    itemId match {
      case Some(id) =>
        sql"""update gmail_send_queue
              set status = 'pending', attempts = 0, next_attempt_at = $now, dead_lettered_at = null, last_error = null
              where tenant_id = $tenantId and id = $id and status in ('retrying', 'dead_letter', 'failed')""".update.run
      case None =>
        sql"""update gmail_send_queue
              set status = 'pending', attempts = 0, next_attempt_at = $now, dead_lettered_at = null, last_error = null
              where tenant_id = $tenantId and status in ('retrying', 'dead_letter', 'failed')""".update.run
    }
}

trait GmailSender {
  def send(tenantId: UUID, threadId: UUID, messageId: UUID): IO[String]
}

final class StubGmailSender(wsAuth: WorkspaceAuth) extends GmailSender {
  def send(tenantId: UUID, threadId: UUID, messageId: UUID): IO[String] =
    wsAuth
      .tokenFor(tenantId, "gmail-sender@kanzen", List("https://www.googleapis.com/auth/gmail.send"))
      .as(s"stub-gmail:$messageId")
}

/** Issue #12 — Live outbound Gmail sender (`users.messages.send`) using delegated Workspace OAuth2 tokens and
  * deterministic RFC-2822 `Message-ID` + `provider_thread_id` headers so retries never duplicate sent messages.
  */
final class HttpGmailSender(
    xa: Transactor[IO],
    wsAuth: WorkspaceAuth,
    apiBaseUrl: String = "https://gmail.googleapis.com",
    httpClient: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
) extends GmailSender {

  private val Scopes = List("https://www.googleapis.com/auth/gmail.send")

  def send(tenantId: UUID, threadId: UUID, messageId: UUID): IO[String] =
    loadEnvelope(tenantId, threadId, messageId).transact(xa).flatMap {
      case None =>
        IO.raiseError(PermanentIntegrationError("gmail-send", 404, s"outbound message $messageId not found"))
      case Some(env) =>
        env.existingProviderId match {
          case Some(alreadySentId) if alreadySentId.nonEmpty =>
            IO.pure(alreadySentId) // Already dispatched to Gmail — idempotent no-op!
          case _ =>
            val senderEmail = if (env.fromAddr.contains("@")) env.fromAddr else s"concierge@${env.domain}"
            val rfcId = env.rfcMessageId.getOrElse(s"<kanzen-$messageId@${env.domain}>")
            val rawMime = buildRfc2822Mime(
              fromAddr = senderEmail,
              toAddr = env.toAddr.getOrElse(""),
              subject = env.subject.getOrElse("(No subject)"),
              rfcMessageId = rfcId,
              inReplyTo = env.inReplyToRfcId,
              bodyText = env.bodyText.getOrElse(""),
              bodyHtml = env.bodyHtml.map(HtmlSanitizer.sanitize)
            )
            val rawB64Url =
              Base64.getUrlEncoder.withoutPadding().encodeToString(rawMime.getBytes(StandardCharsets.UTF_8))
            val payloadFields = List(
              Some("raw" -> rawB64Url.asJson),
              env.providerThreadId.filter(_.nonEmpty).map(ptid => "threadId" -> ptid.asJson)
            ).flatten
            val reqJson = Json.obj(payloadFields: _*).noSpaces

            for {
              token <- wsAuth.tokenFor(tenantId, senderEmail, Scopes)
              result <- postSend(token, reqJson)
              (providerMsgId, providerThreadOpt) = result
              _ <- persistProviderIds(tenantId, threadId, messageId, providerMsgId, rfcId, providerThreadOpt)
                .transact(xa)
            } yield providerMsgId
        }
    }

  private def loadEnvelope(
      tenantId: UUID,
      threadId: UUID,
      messageId: UUID
  ): ConnectionIO[Option[HttpGmailSender.OutboundEnvelope]] =
    sql"""select coalesce(m.from_addr, ''), m.to_addrs, m.subject, m.body_text, m.body_html,
                 m.provider_message_id, m.rfc_message_id, t.provider_thread_id,
                 (select m2.rfc_message_id from email_messages m2
                   where m2.thread_id = t.id and m2.tenant_id = $tenantId and m2.direction = 'inbound'
                     and m2.rfc_message_id is not null order by m2.sent_at desc limit 1),
                 coalesce((select w.domain from workspace_integrations w where w.tenant_id = $tenantId and w.deleted_at is null limit 1), 'kanzen.local')
          from email_messages m
          join email_threads t on t.id = m.thread_id and t.tenant_id = $tenantId
          where m.id = $messageId and m.thread_id = $threadId and m.tenant_id = $tenantId"""
      .query[HttpGmailSender.OutboundEnvelope]
      .option

  private def persistProviderIds(
      tenantId: UUID,
      threadId: UUID,
      messageId: UUID,
      providerMsgId: String,
      rfcMessageId: String,
      providerThreadOpt: Option[String]
  ): ConnectionIO[Unit] =
    for {
      _ <- sql"""update email_messages
                 set provider_message_id = $providerMsgId, rfc_message_id = coalesce(rfc_message_id, $rfcMessageId)
                 where id = $messageId and tenant_id = $tenantId""".update.run
      _ <- providerThreadOpt.filter(_.nonEmpty).traverse_ { ptid =>
        sql"""update email_threads
              set provider_thread_id = coalesce(provider_thread_id, $ptid)
              where id = $threadId and tenant_id = $tenantId""".update.run
      }
    } yield ()

  private def buildRfc2822Mime(
      fromAddr: String,
      toAddr: String,
      subject: String,
      rfcMessageId: String,
      inReplyTo: Option[String],
      bodyText: String,
      bodyHtml: Option[String]
  ): String = {
    val cleanSubj = subject.replaceAll("[\\r\\n]+", " ")
    val baseHeaders = List(
      Some(s"From: $fromAddr"),
      Some(s"To: $toAddr"),
      Some(s"Subject: $cleanSubj"),
      Some(s"Message-ID: $rfcMessageId"),
      inReplyTo.map(irt => s"In-Reply-To: $irt"),
      inReplyTo.map(irt => s"References: $irt"),
      Some("MIME-Version: 1.0")
    ).flatten

    bodyHtml match {
      case Some(html) if html.nonEmpty =>
        val boundary = s"kanzen_alt_${UUID.nameUUIDFromBytes(rfcMessageId.getBytes(StandardCharsets.UTF_8))}"
        (baseHeaders :+ s"""Content-Type: multipart/alternative; boundary="$boundary"""").mkString("\r\n") +
          s"\r\n\r\n--$boundary\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n$bodyText\r\n" +
          s"--$boundary\r\nContent-Type: text/html; charset=UTF-8\r\n\r\n$html\r\n--$boundary--\r\n"
      case _ =>
        (baseHeaders :+ "Content-Type: text/plain; charset=UTF-8").mkString("\r\n") + s"\r\n\r\n$bodyText"
    }
  }

  private def postSend(token: String, reqJson: String): IO[(String, Option[String])] =
    IO.blocking {
      val req = HttpRequest
        .newBuilder(URI.create(s"${apiBaseUrl.stripSuffix("/")}/gmail/v1/users/me/messages/send"))
        .timeout(Duration.ofSeconds(10))
        .header("Authorization", s"Bearer $token")
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(reqJson, StandardCharsets.UTF_8))
        .build()
      httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
    }.redeemWith(
      ex =>
        IO.raiseError(RetryableIntegrationError("gmail-send", None, s"network error: ${ex.getClass.getSimpleName}")),
      resp => {
        val code = resp.statusCode()
        val retryAfter =
          if (resp.headers().firstValue("Retry-After").isPresent)
            Try(resp.headers().firstValue("Retry-After").get().trim.toLong).toOption
          else None
        val parsed = parser.parse(resp.body()).getOrElse(Json.Null)
        if (code >= 200 && code < 300) {
          val c = parsed.hcursor
          c.get[String]("id").toOption match {
            case Some(id) => IO.pure((id, c.get[String]("threadId").toOption))
            case None =>
              IO.raiseError(RetryableIntegrationError("gmail-send", Some(code), "missing id in send response"))
          }
        } else {
          val msg = parsed.hcursor.downField("error").get[String]("message").getOrElse(s"HTTP $code")
          if (code == 429 || code >= 500)
            IO.raiseError(RetryableIntegrationError("gmail-send", Some(code), msg, retryAfter))
          else IO.raiseError(PermanentIntegrationError("gmail-send", code, msg))
        }
      }
    )
}

object HttpGmailSender {
  final case class OutboundEnvelope(
      fromAddr: String,
      toAddr: Option[String],
      subject: Option[String],
      bodyText: Option[String],
      bodyHtml: Option[String],
      existingProviderId: Option[String],
      rfcMessageId: Option[String],
      providerThreadId: Option[String],
      inReplyToRfcId: Option[String],
      domain: String
  )
}

/** Drains the outbound-Gmail queue with bounded exponential backoff + dead-letter transitions (#12). */
object GmailSendWorker {
  import scala.concurrent.duration._

  def drainOnce(
      xa: Transactor[IO],
      sender: GmailSender,
      nowOverride: Option[Instant] = None,
      baseDelaySeconds: Long = QueueRetryPolicy.DefaultBaseDelaySeconds
  ): IO[Int] =
    nowOverride.fold(IO.realTimeInstant)(IO.pure).flatMap { now =>
      GmailSendQueueRepo.eligible(100, now).transact(xa).flatMap { tasks =>
        tasks
          .traverse_ { t =>
            sender.send(t.tenantId, t.threadId, t.messageId).attempt.flatMap {
              case Right(pid) =>
                GmailSendQueueRepo.markSent(t.id, pid).transact(xa).void
              case Left(e) if QueueRetryPolicy.isRetryable(e) =>
                GmailSendQueueRepo
                  .recordRetryOrDeadLetter(
                    t.id,
                    t.attempts,
                    t.maxAttempts,
                    Option(e.getMessage).getOrElse(e.getClass.getSimpleName),
                    now,
                    baseDelaySeconds,
                    QueueRetryPolicy.retryAfterOf(e)
                  )
                  .transact(xa)
                  .void
              case Left(e) =>
                GmailSendQueueRepo
                  .markFailed(t.id, Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
                  .transact(xa)
                  .void
            }
          }
          .as(tasks.size)
      }
    }

  def run(xa: Transactor[IO], sender: GmailSender, every: FiniteDuration = 3.seconds): IO[Unit] =
    (drainOnce(xa, sender).attempt *> IO.sleep(every)).foreverM
}
