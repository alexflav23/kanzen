package com.kanzen.realtime

import cats.effect.{IO, Ref}
import cats.syntax.all._
import com.kanzen.events.EventRepo
import com.kanzen.tenant.Tenant
import fs2.concurrent.Topic
import io.circe.Json
import io.circe.syntax._

import java.util.UUID
import scala.collection.immutable.Queue
import scala.util.Try

/** F48 — one realtime event, derived from an [[EventRepo.OutboxRow]]. `tenantId` scopes every socket delivery to the
  * emitting tenant (F45).
  */
final case class RtEvent(
    eventType: String,
    subjectType: String,
    subjectId: Option[UUID],
    ownerId: Option[UUID],
    propertyId: Option[UUID],
    payload: Json,
    seq: Long = 0L,
    tenantId: Option[UUID] = None
) {
  def wire: Json =
    Json.obj(
      "eventType" -> eventType.asJson,
      "subject" -> Json.obj("type" -> subjectType.asJson, "id" -> subjectId.asJson),
      "seq" -> seq.asJson,
      "payload" -> payload
    )
}

object RtEvent {
  def fromRow(r: EventRepo.OutboxRow): RtEvent = {
    val c = r.payload.hcursor
    RtEvent(
      r.eventType,
      r.aggregateType,
      r.aggregateId,
      c.get[UUID]("owner_id").toOption,
      c.get[UUID]("property_id").toOption,
      r.payload,
      r.seq,
      Some(r.tenantId)
    )
  }
}

trait RtTransport {
  def publish(ev: RtEvent): IO[Unit]
  def subscribe(maxQueued: Int): fs2.Stream[IO, RtEvent]
  def subscribeAwait(maxQueued: Int): cats.effect.Resource[IO, fs2.Stream[IO, RtEvent]]
}

final class InProcessTransport(topic: Topic[IO, RtEvent]) extends RtTransport {
  def publish(ev: RtEvent): IO[Unit] = topic.publish1(ev).void
  def subscribe(maxQueued: Int): fs2.Stream[IO, RtEvent] = topic.subscribe(maxQueued)
  def subscribeAwait(maxQueued: Int): cats.effect.Resource[IO, fs2.Stream[IO, RtEvent]] =
    topic.subscribeAwait(maxQueued)
}

object InProcessTransport {
  def create: IO[InProcessTransport] = Topic[IO, RtEvent].map(new InProcessTransport(_))
}

/** Issue #15 — Local instance hub with bounded `seq` deduplication so self-published outbox rows (emitted by local
  * `Relay`) are never duplicated when `CrossInstanceRealtimeBridge` scans `event_outbox`.
  */
final class RealtimeHub(
    transport: RtTransport,
    presence: Ref[IO, Map[String, Map[UUID, Int]]],
    seenSeqs: Ref[IO, (Set[Long], Queue[Long])]
) {
  private val MaxSeenWindow = 4096

  def this(transport: RtTransport, presence: Ref[IO, Map[String, Map[UUID, Int]]]) =
    this(transport, presence, Ref.unsafe[IO, (Set[Long], Queue[Long])]((Set.empty, Queue.empty)))

  /** Publish an outbox row at-most-once per `seq > 0` on this JVM instance. Returns `true` if newly published. */
  def publishOnce(row: EventRepo.OutboxRow): IO[Boolean] =
    if (row.seq <= 0L) transport.publish(RtEvent.fromRow(row)).as(true)
    else
      seenSeqs
        .modify { case (set, q) =>
          if (set.contains(row.seq)) ((set, q), false)
          else {
            val q1 = q.enqueue(row.seq)
            val (set2, q2) =
              if (q1.size > MaxSeenWindow) {
                val (evicted, rest) = q1.dequeue
                ((set - evicted) + row.seq, rest)
              } else (set + row.seq, q1)
            ((set2, q2), true)
          }
        }
        .flatMap { isNew =>
          if (isNew) transport.publish(RtEvent.fromRow(row)).as(true)
          else IO.pure(false)
        }

  def publish(row: EventRepo.OutboxRow): IO[Unit] = publishOnce(row).void

  private def key(tenantId: UUID, entityType: String, entityId: String) = s"$tenantId:$entityType:$entityId"

  private def publishPresence(tenantId: UUID, entityType: String, entityId: String, viewers: Set[UUID]): IO[Unit] =
    transport.publish(
      RtEvent(
        "presence.snapshot",
        entityType,
        Try(UUID.fromString(entityId)).toOption,
        None,
        None,
        Json.obj("userIds" -> viewers.toList.map(_.toString).asJson),
        seq = 0L,
        tenantId = Some(tenantId)
      )
    )

  def enter(tenantId: UUID, entityType: String, entityId: String, userId: UUID): IO[Unit] =
    presence
      .modify { m =>
        val k = key(tenantId, entityType, entityId)
        val inner = m.getOrElse(k, Map.empty).updatedWith(userId)(c => Some(c.getOrElse(0) + 1))
        (m.updated(k, inner), inner.keySet)
      }
      .flatMap(publishPresence(tenantId, entityType, entityId, _))

  def enter(entityType: String, entityId: String, userId: UUID): IO[Unit] =
    enter(Tenant.DefaultId, entityType, entityId, userId)

  def leave(tenantId: UUID, entityType: String, entityId: String, userId: UUID): IO[Unit] =
    presence
      .modify { m =>
        val k = key(tenantId, entityType, entityId)
        val inner0 = m.getOrElse(k, Map.empty)
        val inner = inner0.updatedWith(userId)(_.map(_ - 1).filter(_ > 0))
        val m2 = if (inner.isEmpty) m - k else m.updated(k, inner)
        (m2, inner.keySet)
      }
      .flatMap(publishPresence(tenantId, entityType, entityId, _))

  def leave(entityType: String, entityId: String, userId: UUID): IO[Unit] =
    leave(Tenant.DefaultId, entityType, entityId, userId)

  def subscribe(maxQueued: Int = 256): fs2.Stream[IO, RtEvent] = transport.subscribe(maxQueued)

  def subscribeAwait(maxQueued: Int = 256): cats.effect.Resource[IO, fs2.Stream[IO, RtEvent]] =
    transport.subscribeAwait(maxQueued)
}

object RealtimeHub {
  def create: IO[RealtimeHub] =
    for {
      transport <- InProcessTransport.create
      presence <- Ref[IO].of(Map.empty[String, Map[UUID, Int]])
      seen <- Ref[IO].of((Set.empty[Long], Queue.empty[Long]))
    } yield new RealtimeHub(transport, presence, seen)
}
