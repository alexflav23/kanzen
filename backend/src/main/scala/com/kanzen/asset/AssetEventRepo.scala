package com.kanzen.asset

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

final case class AssetEvent(
    id: UUID,
    assetId: UUID,
    eventType: String,
    occurredAt: String,
    costMinor: Option[Long],
    currency: Option[String],
    note: Option[String],
    party: Option[String]
)

/** F19 — asset lifecycle events + lifetime-cost rollup (acquisition + operating). */
object AssetEventRepo {
  // occurred_at as text avoids a timestamp Meta dependency; events render newest-first.
  private val cols = fr"id, asset_id, type, occurred_at::text, cost_minor, currency, note, party"

  def add(
      assetId: UUID,
      eventType: String,
      costMinor: Option[Long],
      currency: Option[String],
      note: Option[String],
      party: Option[String] = None,
      occurredAt: Option[String] = None, // ISO date/timestamp; None = now() (so backdated events re-sort, F19 AC5)
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[AssetEvent] =
    (fr"""insert into asset_events (tenant_id, asset_id, type, cost_minor, currency, note, party, occurred_at)
          values ($tenantId, $assetId, $eventType, $costMinor, $currency, $note, $party,
                  coalesce($occurredAt::timestamptz, now()))
          returning""" ++ cols).query[AssetEvent].unique

  def timeline(assetId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[AssetEvent]] =
    (fr"select" ++ cols ++ fr"from asset_events where asset_id = $assetId and tenant_id = $tenantId order by occurred_at desc")
      .query[AssetEvent]
      .to[List]

  /** Lifetime cost = sum of all cost-bearing events within `tenantId`. */
  def lifetimeCostMinor(assetId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Long] =
    sql"select coalesce(sum(cost_minor), 0) from asset_events where asset_id = $assetId and tenant_id = $tenantId"
      .query[Long]
      .unique
}
