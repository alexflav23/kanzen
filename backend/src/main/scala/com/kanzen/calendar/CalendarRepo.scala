package com.kanzen.calendar

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.{Instant, LocalDate, LocalTime}
import java.util.UUID

/** A merged-view row: a native/Google event, or a read-only overlay from a task / maintenance plan. */
final case class CalEvent(
    id: UUID,
    title: String,
    startOn: Option[LocalDate],
    startTime: Option[LocalTime],
    endTime: Option[LocalTime],
    category: String,
    source: String,
    timezone: String = "Europe/London"
)

/** Full native/Google event row used by bidirectional sync and conflict resolution (#12). */
final case class CalendarEventRecord(
    id: UUID,
    tenantId: UUID,
    googleEventId: Option[String],
    title: String,
    startOn: Option[LocalDate],
    startTime: Option[LocalTime],
    endTime: Option[LocalTime],
    timezone: String,
    category: Option[String],
    source: String,
    etag: Option[String],
    remoteUpdatedAt: Option[Instant],
    updatedAt: Instant,
    deletedAt: Option[Instant]
)

/** F07 / Issue #12 — calendar event refs synced with Google; idempotent by `(tenant_id, google_event_id)`. */
object CalendarRepo {
  def defaultTimezoneForProperty(propertyId: Option[UUID], tenantId: UUID): ConnectionIO[String] =
    propertyId match {
      case None => doobie.free.connection.pure("Europe/London")
      case Some(pid) =>
        sql"select lower(coalesce(jurisdiction, '')) from properties where id = $pid and tenant_id = $tenantId"
          .query[String]
          .option
          .map {
            case Some("sg" | "singapore") => "Asia/Singapore"
            case _ => "Europe/London"
          }
    }

  def upsert(
      googleEventId: String,
      title: String,
      startOn: LocalDate,
      source: String,
      tenantId: UUID = Tenant.DefaultId,
      startTime: Option[LocalTime] = None,
      endTime: Option[LocalTime] = None,
      timezone: String = "Europe/London",
      etag: Option[String] = None,
      remoteUpdatedAt: Option[Instant] = None
  ): ConnectionIO[Int] =
    sql"""insert into calendar_event_refs
            (tenant_id, google_event_id, title, start_on, start_time, end_time, timezone, source, etag, remote_updated_at, updated_at)
          values ($tenantId, $googleEventId, $title, $startOn, $startTime, $endTime, $timezone, $source, $etag, $remoteUpdatedAt, now())
          on conflict (tenant_id, google_event_id) where google_event_id is not null
          do update set
            title = excluded.title,
            start_on = excluded.start_on,
            start_time = coalesce(excluded.start_time, calendar_event_refs.start_time),
            end_time = coalesce(excluded.end_time, calendar_event_refs.end_time),
            timezone = excluded.timezone,
            etag = coalesce(excluded.etag, calendar_event_refs.etag),
            remote_updated_at = coalesce(excluded.remote_updated_at, calendar_event_refs.remote_updated_at),
            deleted_at = null,
            updated_at = now()""".update.run

  def list(tenantId: UUID): ConnectionIO[List[(String, String)]] =
    sql"select coalesce(google_event_id, ''), title from calendar_event_refs where tenant_id = $tenantId and deleted_at is null order by start_on"
      .query[(String, String)]
      .to[List]

  def list: ConnectionIO[List[(String, String)]] = list(Tenant.DefaultId)

  def findRecord(id: UUID, tenantId: UUID): ConnectionIO[Option[CalendarEventRecord]] =
    sql"""select id, tenant_id, google_event_id, title, start_on, start_time, end_time, timezone,
                 category, source, etag, remote_updated_at, updated_at, deleted_at
          from calendar_event_refs where id = $id and tenant_id = $tenantId"""
      .query[CalendarEventRecord]
      .option

  def findByGoogleEventId(googleEventId: String, tenantId: UUID): ConnectionIO[Option[CalendarEventRecord]] =
    sql"""select id, tenant_id, google_event_id, title, start_on, start_time, end_time, timezone,
                 category, source, etag, remote_updated_at, updated_at, deleted_at
          from calendar_event_refs where google_event_id = $googleEventId and tenant_id = $tenantId"""
      .query[CalendarEventRecord]
      .option

  def setGoogleSyncState(
      id: UUID,
      tenantId: UUID,
      googleEventId: String,
      etag: Option[String],
      remoteUpdatedAt: Option[Instant]
  ): ConnectionIO[Int] =
    sql"""update calendar_event_refs
          set google_event_id = $googleEventId, etag = $etag, remote_updated_at = $remoteUpdatedAt
          where id = $id and tenant_id = $tenantId""".update.run

  def softDeleteByGoogleId(googleEventId: String, tenantId: UUID): ConnectionIO[Int] =
    sql"""update calendar_event_refs set deleted_at = now(), updated_at = now()
          where google_event_id = $googleEventId and tenant_id = $tenantId and deleted_at is null""".update.run

  /** Native event authoring (no google_event_id until pushed to Google). Times are property-local with IANA timezone.
    */
  def createNative(
      ownerId: UUID,
      tenantId: UUID,
      title: String,
      on: LocalDate,
      category: String,
      propertyId: Option[UUID],
      source: String,
      sourceId: Option[UUID],
      startTime: Option[LocalTime] = None,
      endTime: Option[LocalTime] = None,
      timezone: Option[String] = None
  ): ConnectionIO[UUID] =
    for {
      tz <- timezone.map(_.trim).filter(_.nonEmpty) match {
        case Some(explicitTz) => doobie.free.connection.pure(explicitTz)
        case None => defaultTimezoneForProperty(propertyId, tenantId)
      }
      id <-
        sql"""insert into calendar_event_refs
                (owner_id, tenant_id, title, start_on, start_time, end_time, timezone, category, source, source_id, property_id, updated_at)
              values ($ownerId, $tenantId, $title, $on, $startTime, $endTime, $tz, $category, $source, $sourceId, $propertyId, now())
              returning id"""
          .query[UUID]
          .unique
    } yield id

  def update(
      id: UUID,
      tenantId: UUID,
      title: String,
      on: LocalDate,
      category: String,
      startTime: Option[LocalTime] = None,
      endTime: Option[LocalTime] = None,
      timezone: Option[String] = None
  ): ConnectionIO[Int] =
    sql"""update calendar_event_refs
          set title = $title,
              start_on = $on,
              start_time = $startTime,
              end_time = $endTime,
              timezone = coalesce($timezone, timezone),
              category = $category,
              updated_at = now()
          where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run

  def softDelete(id: UUID, tenantId: UUID): ConnectionIO[Int] =
    sql"update calendar_event_refs set deleted_at = now(), updated_at = now() where id = $id and tenant_id = $tenantId and deleted_at is null".update.run

  def exists(id: UUID, tenantId: UUID): ConnectionIO[Boolean] =
    sql"select exists(select 1 from calendar_event_refs where id = $id and tenant_id = $tenantId and deleted_at is null)"
      .query[Boolean]
      .unique

  /** Source-paired event for `(tenant_id, source, source_id)` — keeps maintenance/agent events idempotent. */
  def bySource(source: String, sourceId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[UUID]] =
    sql"""select id from calendar_event_refs
          where tenant_id = $tenantId and source = $source and source_id = $sourceId and deleted_at is null"""
      .query[UUID]
      .option

  /** The merged view: native/Google events in range + read-only overlays from due tasks and maintenance plans. */
  def merged(tenantId: UUID, from: LocalDate, to: LocalDate): ConnectionIO[List[CalEvent]] =
    sql"""select id, title, start_on, start_time, end_time, coalesce(category, 'manual'), source, timezone
            from calendar_event_refs
            where deleted_at is null and tenant_id = $tenantId and start_on between $from and $to
          union all
          select id, title, due_on, null::time, null::time, 'task', 'task', 'Europe/London'
            from tasks where tenant_id = $tenantId and due_on between $from and $to and status not in ('done', 'cancelled')
          union all
          select id, title, next_due, null::time, null::time, 'maintenance', 'maintenance', 'Europe/London'
            from maintenance_plans where tenant_id = $tenantId and next_due between $from and $to and active
          order by 3, 4 nulls first""".query[CalEvent].to[List]
}
