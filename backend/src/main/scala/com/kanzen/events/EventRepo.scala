package com.kanzen.events

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.util.UUID

/** F34 — transactional outbox: events written in the same tx as the domain change, then relayed (to Pulsar in
  * production; in-process [[Relay]] in sandbox). The relay marks rows published; a crash before commit leaves them
  * unpublished to resume next drain (AC3). Every row is strictly tenant-scoped (`tenant_id`).
  */
object EventRepo {

  /** A raw outbox row; `payload` is the serialised [[Envelope]]. `seq` is the monotonic cursor (F48 RT.1b) used for
    * websocket resume — a reconnecting client replays every row in its tenant with `seq` greater than the last it saw.
    */
  final case class OutboxRow(
      id: UUID,
      eventType: String,
      aggregateType: String,
      aggregateId: Option[UUID],
      payload: Json,
      seq: Long,
      tenantId: UUID = Tenant.DefaultId
  )

  /** Emit a unified envelope — the producer path used by domain writes. */
  def emit(env: Envelope): ConnectionIO[UUID] =
    sql"""insert into event_outbox (tenant_id, event_type, aggregate_type, aggregate_id, payload)
          values (${env.tenantId}, ${env.eventType}, ${env.subject.`type`}, ${env.subject.id}, ${env.toJson})
          returning id""".query[UUID].unique

  /** Low-level emit (kept for callers/tests that build their own payload). */
  def emit(
      eventType: String,
      aggregateType: String,
      aggregateId: UUID,
      payload: Json,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into event_outbox (tenant_id, event_type, aggregate_type, aggregate_id, payload)
          values ($tenantId, $eventType, $aggregateType, $aggregateId, $payload) returning id""".query[UUID].unique

  def unpublished: ConnectionIO[List[(UUID, String)]] =
    sql"select id, event_type from event_outbox where published_at is null order by created_at"
      .query[(UUID, String)]
      .to[List]

  def unpublishedRows: ConnectionIO[List[OutboxRow]] =
    sql"""select id, event_type, aggregate_type, aggregate_id, payload, seq, tenant_id
          from event_outbox where published_at is null order by seq""".query[OutboxRow].to[List]

  /** F48 RT.1b — the rows a reconnecting websocket missed in `tenantId`: everything after the cursor it last saw,
    * oldest-first, bounded.
    */
  def rowsSince(cursor: Long, limit: Int, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[OutboxRow]] =
    sql"""select id, event_type, aggregate_type, aggregate_id, payload, seq, tenant_id
          from event_outbox where seq > $cursor and tenant_id = $tenantId order by seq limit $limit"""
      .query[OutboxRow]
      .to[List]

  /** Issue #15 — Cross-instance durable outbox cursor scan across all tenants (`seq > cursor`, regardless of
    * `published_at`, so every backend instance receives events committed on peer instances).
    */
  def allRowsSince(cursor: Long, limit: Int): ConnectionIO[List[OutboxRow]] =
    sql"""select id, event_type, aggregate_type, aggregate_id, payload, seq, tenant_id
          from event_outbox where seq > $cursor order by seq limit $limit"""
      .query[OutboxRow]
      .to[List]

  def maxSeq: ConnectionIO[Long] =
    sql"select coalesce(max(seq), 0) from event_outbox".query[Long].unique

  def markPublished(id: UUID): ConnectionIO[Int] =
    sql"update event_outbox set published_at = now() where id = $id".update.run
}
