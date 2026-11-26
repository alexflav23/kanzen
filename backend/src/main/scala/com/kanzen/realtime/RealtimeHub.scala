package com.kanzen.realtime

import cats.effect.{IO, Ref}
import cats.syntax.all._
import com.kanzen.events.EventRepo
import com.kanzen.tenant.Tenant
import fs2.concurrent.Topic
import io.circe.Json
import io.circe.syntax._

import java.util.UUID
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

final class RealtimeHub(transport: RtTransport, presence: Ref[IO, Map[String, Map[UUID, Int]]]) {

  def publish(row: EventRepo.OutboxRow): IO[Unit] = transport.publish(RtEvent.fromRow(row))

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
    } yield new RealtimeHub(transport, presence)
}
