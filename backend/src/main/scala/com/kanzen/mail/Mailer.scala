package com.kanzen.mail

import cats.data.NonEmptyList
import cats.effect.IO
import cats.syntax.all._
import com.kanzen.obs.Observability
import com.kanzen.s3.BlobToken
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor

import java.time.Instant
import java.util.UUID
import scala.util.Try

/** One outbound email tracked in `outbound_emails` with delivery state, idempotency, backoff & DLQ metadata (#15). */
final case class OutboundEmail(
    id: UUID,
    tenantId: Option[UUID],
    toEmail: String,
    subject: String,
    body: String,
    kind: String,
    createdAt: Instant,
    status: String = "pending",
    attempts: Int = 0,
    maxAttempts: Int = 5,
    nextAttemptAt: Instant = Instant.EPOCH,
    providerMessageId: Option[String] = None,
    idempotencyKey: Option[String] = None,
    lastError: Option[String] = None
)

object OutboundEmailRepo {
  private val cols =
    fr"""id, tenant_id, to_email, subject, body, kind, created_at,
         status, attempts, max_attempts, next_attempt_at, provider_message_id, idempotency_key, last_error"""

  /** Bounded exponential backoff in seconds: 2s, 4s, 8s, 16s, ..., capped at 300s. */
  def computeBackoffSeconds(attemptAfterIncrement: Int): Long = {
    val exp = math.max(0, math.min(attemptAfterIncrement - 1, 8))
    math.min(300L, (1L << exp) * 2L)
  }

  def record(
      tenantId: Option[UUID],
      to: String,
      subject: String,
      body: String,
      kind: String
  ): ConnectionIO[UUID] =
    recordIdempotent(tenantId, to, subject, body, kind, idempotencyKey = None)

  /** Idempotent enqueue: duplicate calls with the same `(tenantId, idempotencyKey)` return the existing row ID without
    * creating a second delivery.
    */
  def recordIdempotent(
      tenantId: Option[UUID],
      to: String,
      subject: String,
      body: String,
      kind: String,
      idempotencyKey: Option[String],
      maxAttempts: Int = 5
  ): ConnectionIO[UUID] =
    idempotencyKey.map(_.trim).filter(_.nonEmpty) match {
      case None =>
        sql"""insert into outbound_emails (tenant_id, to_email, subject, body, kind, max_attempts)
              values ($tenantId, $to, $subject, $body, $kind, $maxAttempts) returning id""".query[UUID].unique
      case Some(key) =>
        val existingQ = tenantId match {
          case Some(tid) =>
            sql"select id from outbound_emails where tenant_id = $tid and idempotency_key = $key limit 1"
              .query[UUID]
              .option
          case None =>
            sql"select id from outbound_emails where tenant_id is null and idempotency_key = $key limit 1"
              .query[UUID]
              .option
        }
        existingQ.flatMap {
          case Some(existingId) => existingId.pure[ConnectionIO]
          case None =>
            sql"""insert into outbound_emails (tenant_id, to_email, subject, body, kind, idempotency_key, max_attempts)
                  values ($tenantId, $to, $subject, $body, $kind, $key, $maxAttempts)
                  on conflict (coalesce(tenant_id, '00000000-0000-0000-0000-000000000000'::uuid), idempotency_key)
                  where idempotency_key is not null
                  do update set to_email = outbound_emails.to_email
                  returning id""".query[UUID].unique
        }
    }

  /** The most-recent recorded emails (dev outbox viewer); optionally filtered to a recipient. */
  def recent(to: Option[String], limit: Int): ConnectionIO[List[OutboundEmail]] = {
    val where = to.fold(Fragment.empty)(t => fr"where to_email = $t")
    (fr"select" ++ cols ++ fr"from outbound_emails" ++ where ++ fr"order by created_at desc limit $limit")
      .query[OutboundEmail]
      .to[List]
  }

  // ── F46 / #15 SES delivery queue ──────────────────────────────────────────────
  def undelivered(limit: Int): ConnectionIO[List[OutboundEmail]] =
    (fr"select" ++ cols ++ fr"""from outbound_emails
        where status in ('pending', 'retrying') and delivered_at is null and next_attempt_at <= now()
        order by next_attempt_at, created_at limit $limit""")
      .query[OutboundEmail]
      .to[List]

  def markDelivered(id: UUID, providerMessageId: Option[String] = None): ConnectionIO[Int] =
    sql"""update outbound_emails
          set status = 'sent',
              delivered_at = now(),
              attempts = attempts + 1,
              provider_message_id = coalesce($providerMessageId, provider_message_id),
              delivery_error = null,
              last_error = null
          where id = $id and status <> 'sent'""".update.run

  /** Record a failed attempt with bounded exponential backoff, transitioning to `dead_letter` once `max_attempts` is
    * reached or `retryable == false`. Returns the new status (`retrying` or `dead_letter`).
    */
  def markDeliveryFailure(id: UUID, err: String, retryable: Boolean = true): ConnectionIO[String] =
    sql"select attempts, max_attempts from outbound_emails where id = $id"
      .query[(Int, Int)]
      .option
      .flatMap {
        case None => "missing".pure[ConnectionIO]
        case Some((prevAttempts, maxAttempts)) =>
          val nextAttempts = prevAttempts + 1
          val isDead = !retryable || nextAttempts >= maxAttempts
          val nextStatus = if (isDead) "dead_letter" else "retrying"
          val backoffSec = if (isDead) 0L else computeBackoffSeconds(nextAttempts)
          sql"""update outbound_emails
                set status = $nextStatus,
                    attempts = $nextAttempts,
                    next_attempt_at = now() + make_interval(secs => ${backoffSec.toDouble}),
                    delivery_error = $err,
                    last_error = $err
                where id = $id""".update.run.as(nextStatus)
      }

  def markDeliveryError(id: UUID, err: String): ConnectionIO[Int] =
    markDeliveryFailure(id, err, retryable = true).map(st => if (st == "missing") 0 else 1)

  def deadLetters(tenantId: UUID, limit: Int = 100): ConnectionIO[List[OutboundEmail]] =
    (fr"select" ++ cols ++ fr"""from outbound_emails
        where tenant_id = $tenantId and status = 'dead_letter'
        order by created_at desc limit $limit""")
      .query[OutboundEmail]
      .to[List]

  def replayDeadLetters(tenantId: UUID, ids: Option[List[UUID]] = None): ConnectionIO[Int] = {
    val idPred = ids.flatMap(NonEmptyList.fromList) match {
      case None => Fragment.empty
      case Some(nel) => fr"and" ++ Fragments.in(fr"id", nel)
    }
    (fr"""update outbound_emails
          set status = 'pending',
              attempts = 0,
              next_attempt_at = now(),
              delivery_error = null,
              last_error = null
          where tenant_id = $tenantId and status = 'dead_letter'""" ++ idPred).update.run
  }
}

/** F46/SES — the platform mail seam: verification magic-links, notifications, digests all send through this one
  * interface.
  */
trait Mailer {
  def send(tenantId: Option[UUID], to: String, subject: String, body: String, kind: String): IO[Unit]
}

final class StubMailer(xa: Transactor[IO]) extends Mailer {
  def send(tenantId: Option[UUID], to: String, subject: String, body: String, kind: String): IO[Unit] =
    OutboundEmailRepo.record(tenantId, to, subject, body, kind).transact(xa).void
}

/** F46 / #15 — delivery seam (SAM-compatible for single-method test stubs). */
trait EmailTransport {
  def deliver(email: OutboundEmail): IO[Unit]
  def deliverWithReceipt(email: OutboundEmail): IO[Option[String]] = deliver(email).as(None)
}

object StubEmailTransport extends EmailTransport {
  def deliver(email: OutboundEmail): IO[Unit] = IO.unit
  override def deliverWithReceipt(email: OutboundEmail): IO[Option[String]] =
    IO.pure(Some(s"stub-ses-${email.id}"))
}

/** Drains due `outbound_emails` rows through [[EmailTransport]] with idempotency, bounded backoff, DLQ transition, and
  * Prometheus metrics (#15).
  */
object MailDeliveryWorker {
  import scala.concurrent.duration._

  def drainOnce(xa: Transactor[IO], transport: EmailTransport): IO[Int] =
    OutboundEmailRepo.undelivered(100).transact(xa).flatMap { pending =>
      pending
        .traverse_ { e =>
          transport.deliverWithReceipt(e).attempt.flatMap {
            case Right(providerMsgId) =>
              OutboundEmailRepo
                .markDelivered(e.id, providerMsgId)
                .transact(xa)
                .flatTap { updated =>
                  IO(if (updated > 0) Observability.recordDelivery("email", "sent"))
                }
                .void
            case Left(err) =>
              val retryable = err match {
                case EmailTransportException(_, _, r) => r
                case _ => true
              }
              val msg = Option(err.getMessage).getOrElse(err.getClass.getSimpleName)
              OutboundEmailRepo
                .markDeliveryFailure(e.id, msg, retryable)
                .transact(xa)
                .flatTap { nextSt =>
                  IO {
                    if (nextSt == "dead_letter") Observability.recordDelivery("email", "dead_letter")
                    else if (nextSt == "retrying") Observability.recordDelivery("email", "retry")
                  }
                }
                .void
          }
        }
        .as(pending.size)
    }

  def run(xa: Transactor[IO], transport: EmailTransport, every: FiniteDuration = 5.seconds): IO[Unit] =
    (drainOnce(xa, transport).attempt *> IO.sleep(every)).foreverM
}

/** F46 — the email-verification magic-link capability token (HMAC-SHA256). 7-day TTL. */
object VerifyToken {
  private val prefix = "verify"
  private val ttlSeconds = 7L * 24 * 3600

  def mint(tenantId: UUID, userId: UUID, secret: String, nowEpochSec: Long): String =
    BlobToken.sign(s"$prefix:$tenantId:$userId", nowEpochSec + ttlSeconds, secret)

  def parse(token: String, secret: String, nowEpochSec: Long): Option[(UUID, UUID)] =
    BlobToken.verify(token, secret, nowEpochSec).flatMap { key =>
      key.split(":", 3) match {
        case Array(`prefix`, t, u) => Try((UUID.fromString(t), UUID.fromString(u))).toOption
        case _ => None
      }
    }
}
