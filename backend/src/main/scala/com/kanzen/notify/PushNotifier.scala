package com.kanzen.notify

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.obs.Observability
import doobie.implicits._
import doobie.util.transactor.Transactor

final case class PushDeliveryResult(
    providerId: Option[String] = None,
    unregisteredTokens: List[String] = Nil
)

final case class PushTransportException(
    statusCode: Int,
    detail: String,
    retryable: Boolean,
    unregisteredTokens: List[String] = Nil
) extends RuntimeException(s"Push transport failed ($statusCode): $detail")

/** F34 / #15 — device-push seam (SAM-compatible for single-method test stubs). */
trait PushTransport {
  def push(p: NotificationRepo.PushPending): IO[Unit]
  def pushWithResult(p: NotificationRepo.PushPending): IO[PushDeliveryResult] =
    push(p).as(PushDeliveryResult())
}

object StubPushTransport extends PushTransport {
  def push(p: NotificationRepo.PushPending): IO[Unit] = IO.unit
  override def pushWithResult(p: NotificationRepo.PushPending): IO[PushDeliveryResult] =
    IO.pure(PushDeliveryResult(Some(s"stub-push-${p.id}"), Nil))
}

/** Drains due push notifications through [[PushTransport]], auto-deactivating unregistered device tokens, applying
  * bounded exponential backoff, transitioning exhausted rows to `dead_letter`, and recording Prometheus metrics (#15).
  */
object PushDeliveryWorker {
  import scala.concurrent.duration._

  def drainOnce(xa: Transactor[IO], transport: PushTransport): IO[Int] =
    NotificationRepo.pendingPush(100).transact(xa).flatMap { pending =>
      pending
        .traverse_ { n =>
          transport.pushWithResult(n).attempt.flatMap {
            case Right(res) =>
              (res.unregisteredTokens.traverse_(tok => DeviceRepo.deactivateUnregistered(n.tenantId, tok)) *>
                NotificationRepo.markPushed(n.id, res.providerId))
                .transact(xa)
                .flatTap(updated => IO(if (updated > 0) Observability.recordDelivery("push", "sent")))
                .void
            case Left(e) =>
              val (retryable, deadTokens) = e match {
                case PushTransportException(_, _, r, toks) => (r, toks)
                case _ => (true, Nil)
              }
              val msg = Option(e.getMessage).getOrElse(e.getClass.getSimpleName)
              (deadTokens.traverse_(tok => DeviceRepo.deactivateUnregistered(n.tenantId, tok)) *>
                NotificationRepo.markPushFailure(n.id, msg, retryable))
                .transact(xa)
                .flatTap { nextSt =>
                  IO {
                    if (nextSt == "dead_letter") Observability.recordDelivery("push", "dead_letter")
                    else if (nextSt == "retrying") Observability.recordDelivery("push", "retry")
                  }
                }
                .void
          }
        }
        .as(pending.size)
    }

  def run(xa: Transactor[IO], transport: PushTransport, every: FiniteDuration = 5.seconds): IO[Unit] =
    (drainOnce(xa, transport).attempt *> IO.sleep(every)).foreverM
}
