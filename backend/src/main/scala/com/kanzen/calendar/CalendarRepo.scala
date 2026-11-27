package com.kanzen.calendar

import cats.data.NonEmptyList
import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json
import io.circe.syntax._

import java.time.{Instant, LocalDate, LocalTime}
import java.util.UUID

/** A merged-view row: a native/Google event (single, expanded recurring occurrence, or override), or a read-only
  * overlay from a task / maintenance plan.
  */
final case class CalEvent(
    id: UUID,
    title: String,
    startOn: Option[LocalDate],
    startTime: Option[LocalTime],
    endTime: Option[LocalTime],
    category: String,
    source: String,
    timezone: String = "Europe/London",
    allDay: Boolean = false,
    rrule: Option[String] = None,
    exdates: List[String] = Nil,
    recurrenceMasterId: Option[UUID] = None,
    occurrenceAt: Option[Instant] = None,
    isOverride: Boolean = false
)

/** Full native/Google event row used by bidirectional sync, conflict resolution (#12), and RFC 5545 recurrence (#34).
  */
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
    deletedAt: Option[Instant],
    allDay: Boolean = false,
    rrule: Option[String] = None,
    exdates: List[String] = Nil,
    recurrenceMasterId: Option[UUID] = None,
    originalOccurrenceAt: Option[Instant] = None,
    propertyId: Option[UUID] = None
)

/** F07 / Issues #12 & #34 — calendar event repository supporting Google sync, IANA timezones, `all_day` local dates,
  * RFC 5545 `RRULE` + `EXDATE`, and `this` | `future` | `series` override instances.
  */
object CalendarRepo {

  private type RawRecRow = (
      UUID,
      UUID,
      Option[String],
      String,
      Option[LocalDate],
      Option[LocalTime],
      Option[LocalTime],
      String,
      Option[String],
      String,
      Option[String],
      Option[Instant],
      Instant,
      Option[Instant],
      Boolean,
      Option[String],
      Json,
      Option[UUID],
      Option[Instant],
      Option[UUID]
  )

  private def parseExdates(j: Json): List[String] =
    j.asArray.map(_.flatMap(_.asString).map(_.trim).filter(_.nonEmpty).toList).getOrElse(Nil)

  private def toRecord(r: RawRecRow): CalendarEventRecord = {
    val (
      id,
      tid,
      gid,
      title,
      sOn,
      sTime,
      eTime,
      tz,
      cat,
      src,
      etag,
      remUpd,
      upd,
      del,
      allDay,
      rrule,
      exJson,
      masterId,
      origOcc,
      propId
    ) = r
    CalendarEventRecord(
      id = id,
      tenantId = tid,
      googleEventId = gid,
      title = title,
      startOn = sOn,
      startTime = sTime,
      endTime = eTime,
      timezone = tz,
      category = cat,
      source = src,
      etag = etag,
      remoteUpdatedAt = remUpd,
      updatedAt = upd,
      deletedAt = del,
      allDay = allDay || sTime.isEmpty,
      rrule = rrule,
      exdates = parseExdates(exJson),
      recurrenceMasterId = masterId,
      originalOccurrenceAt = origOcc,
      propertyId = propId
    )
  }

  private val recCols =
    fr"""id, tenant_id, google_event_id, title, start_on, start_time, end_time,
         coalesce(nullif(time_zone, ''), timezone, 'Europe/London'),
         category, source, etag, remote_updated_at, updated_at, deleted_at,
         all_day, rrule, exdates, recurrence_master_id, original_occurrence_at, property_id"""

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
      remoteUpdatedAt: Option[Instant] = None,
      rrule: Option[String] = None,
      exdates: List[String] = Nil,
      recurrenceMasterId: Option[UUID] = None,
      originalOccurrenceAt: Option[Instant] = None,
      allDay: Option[Boolean] = None
  ): ConnectionIO[Int] = {
    val isAllDay = allDay.getOrElse(startTime.isEmpty)
    val effStart = if (isAllDay) None else startTime
    val effEnd = if (isAllDay) None else endTime
    val exJson = exdates.asJson
    sql"""insert into calendar_event_refs
            (tenant_id, google_event_id, title, start_on, start_time, end_time, timezone, time_zone, all_day,
             rrule, exdates, recurrence_master_id, original_occurrence_at, source, etag, remote_updated_at, updated_at)
          values
            ($tenantId, $googleEventId, $title, $startOn, $effStart, $effEnd, $timezone, $timezone, $isAllDay,
             $rrule, $exJson, $recurrenceMasterId, $originalOccurrenceAt, $source, $etag, $remoteUpdatedAt, now())
          on conflict (tenant_id, google_event_id) where google_event_id is not null
          do update set
            title = excluded.title,
            start_on = excluded.start_on,
            start_time = excluded.start_time,
            end_time = excluded.end_time,
            timezone = excluded.timezone,
            time_zone = excluded.time_zone,
            all_day = excluded.all_day,
            rrule = coalesce(excluded.rrule, calendar_event_refs.rrule),
            exdates = case when jsonb_array_length(excluded.exdates) > 0 then excluded.exdates else calendar_event_refs.exdates end,
            recurrence_master_id = coalesce(excluded.recurrence_master_id, calendar_event_refs.recurrence_master_id),
            original_occurrence_at = coalesce(excluded.original_occurrence_at, calendar_event_refs.original_occurrence_at),
            etag = coalesce(excluded.etag, calendar_event_refs.etag),
            remote_updated_at = coalesce(excluded.remote_updated_at, calendar_event_refs.remote_updated_at),
            deleted_at = null,
            updated_at = now()""".update.run
  }

  def list(tenantId: UUID): ConnectionIO[List[(String, String)]] =
    sql"select coalesce(google_event_id, ''), title from calendar_event_refs where tenant_id = $tenantId and deleted_at is null order by start_on"
      .query[(String, String)]
      .to[List]

  def list: ConnectionIO[List[(String, String)]] = list(Tenant.DefaultId)

  def findRecord(id: UUID, tenantId: UUID): ConnectionIO[Option[CalendarEventRecord]] =
    (fr"select" ++ recCols ++ fr"from calendar_event_refs where id = $id and tenant_id = $tenantId")
      .query[RawRecRow]
      .option
      .map(_.map(toRecord))

  def findActiveRecord(id: UUID, tenantId: UUID): ConnectionIO[Option[CalendarEventRecord]] =
    findRecord(id, tenantId).map(_.filter(_.deletedAt.isEmpty))

  def findByGoogleEventId(googleEventId: String, tenantId: UUID): ConnectionIO[Option[CalendarEventRecord]] =
    (fr"select" ++ recCols ++ fr"from calendar_event_refs where google_event_id = $googleEventId and tenant_id = $tenantId")
      .query[RawRecRow]
      .option
      .map(_.map(toRecord))

  def listOverridesForMasters(
      masterIds: List[UUID],
      tenantId: UUID
  ): ConnectionIO[Map[UUID, List[CalendarEventRecord]]] =
    NonEmptyList.fromList(masterIds.distinct) match {
      case None => Map.empty[UUID, List[CalendarEventRecord]].pure[ConnectionIO]
      case Some(nel) =>
        (fr"select" ++ recCols ++ fr"from calendar_event_refs where tenant_id = $tenantId and" ++
          Fragments.in(fr"recurrence_master_id", nel))
          .query[RawRecRow]
          .to[List]
          .map(_.map(toRecord).groupBy(_.recurrenceMasterId.get))
    }

  def listFeedRecords(tenantId: UUID, from: LocalDate, to: LocalDate): ConnectionIO[List[CalendarEventRecord]] =
    (fr"select" ++ recCols ++ fr"""from calendar_event_refs
          where tenant_id = $tenantId
            and deleted_at is null
            and (
              rrule is not null
              or recurrence_master_id is not null
              or start_on between $from and $to
            )
          order by start_on asc nulls last, created_at asc""")
      .query[RawRecRow]
      .to[List]
      .map(_.map(toRecord))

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

  /** Native event authoring (with optional `rrule`, `exdates`, `all_day`, and override linkage). */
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
      timezone: Option[String] = None,
      allDay: Option[Boolean] = None,
      rrule: Option[String] = None,
      exdates: List[String] = Nil,
      recurrenceMasterId: Option[UUID] = None,
      originalOccurrenceAt: Option[Instant] = None
  ): ConnectionIO[UUID] =
    for {
      tz <- timezone.map(_.trim).filter(_.nonEmpty) match {
        case Some(explicitTz) => doobie.free.connection.pure(explicitTz)
        case None => defaultTimezoneForProperty(propertyId, tenantId)
      }
      isAllDay = allDay.getOrElse(startTime.isEmpty)
      effStart = if (isAllDay) None else startTime
      effEnd = if (isAllDay) None else endTime
      exJson = exdates.asJson
      id <-
        sql"""insert into calendar_event_refs
                (owner_id, tenant_id, title, start_on, start_time, end_time, timezone, time_zone, all_day,
                 rrule, exdates, recurrence_master_id, original_occurrence_at,
                 category, source, source_id, property_id, updated_at)
              values
                ($ownerId, $tenantId, $title, $on, $effStart, $effEnd, $tz, $tz, $isAllDay,
                 $rrule, $exJson, $recurrenceMasterId, $originalOccurrenceAt,
                 $category, $source, $sourceId, $propertyId, now())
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
      timezone: Option[String] = None,
      allDay: Option[Boolean] = None,
      rruleOpt: Option[Option[String]] = None,
      exdatesOpt: Option[List[String]] = None
  ): ConnectionIO[Int] = {
    val isAllDay = allDay.getOrElse(startTime.isEmpty)
    val effStart = if (isAllDay) None else startTime
    val effEnd = if (isAllDay) None else endTime
    for {
      n <- sql"""update calendar_event_refs
                 set title = $title,
                     start_on = $on,
                     start_time = $effStart,
                     end_time = $effEnd,
                     all_day = $isAllDay,
                     timezone = coalesce($timezone, timezone),
                     time_zone = coalesce($timezone, time_zone, timezone),
                     category = $category,
                     updated_at = now()
                 where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run
      _ <- rruleOpt.traverse_ { rr =>
        sql"update calendar_event_refs set rrule = $rr where id = $id and tenant_id = $tenantId".update.run.void
      }
      _ <- exdatesOpt.traverse_ { exs =>
        val j = exs.distinct.asJson
        sql"update calendar_event_refs set exdates = $j where id = $id and tenant_id = $tenantId".update.run.void
      }
    } yield n
  }

  def upsertOverrideInstance(
      ownerId: UUID,
      tenantId: UUID,
      master: CalendarEventRecord,
      originalOccurrenceAt: Instant,
      title: String,
      on: LocalDate,
      category: String,
      startTime: Option[LocalTime],
      endTime: Option[LocalTime],
      timezone: String,
      allDay: Boolean
  ): ConnectionIO[UUID] = {
    val effStart = if (allDay) None else startTime
    val effEnd = if (allDay) None else endTime
    sql"""select id from calendar_event_refs
          where tenant_id = $tenantId
            and recurrence_master_id = ${master.id}
            and original_occurrence_at = $originalOccurrenceAt
          limit 1"""
      .query[UUID]
      .option
      .flatMap {
        case Some(existingId) =>
          sql"""update calendar_event_refs
                set title = $title,
                    start_on = $on,
                    start_time = $effStart,
                    end_time = $effEnd,
                    all_day = $allDay,
                    timezone = $timezone,
                    time_zone = $timezone,
                    category = $category,
                    deleted_at = null,
                    updated_at = now()
                where id = $existingId and tenant_id = $tenantId""".update.run.as(existingId)
        case None =>
          createNative(
            ownerId = ownerId,
            tenantId = tenantId,
            title = title,
            on = on,
            category = category,
            propertyId = master.propertyId,
            source = master.source,
            sourceId = None,
            startTime = effStart,
            endTime = effEnd,
            timezone = Some(timezone),
            allDay = Some(allDay),
            rrule = None,
            exdates = Nil,
            recurrenceMasterId = Some(master.id),
            originalOccurrenceAt = Some(originalOccurrenceAt)
          )
      }
  }

  def appendExdate(masterId: UUID, tenantId: UUID, occurrenceKey: String): ConnectionIO[Int] =
    findRecord(masterId, tenantId).flatMap {
      case None => 0.pure[ConnectionIO]
      case Some(rec) =>
        val updated = (rec.exdates :+ occurrenceKey).distinct.asJson
        sql"""update calendar_event_refs
              set exdates = $updated, updated_at = now()
              where id = $masterId and tenant_id = $tenantId and deleted_at is null""".update.run
    }

  def truncateMasterAndCleanOverrides(
      masterId: UUID,
      tenantId: UUID,
      truncatedRRule: String,
      fromOccurrenceAt: Instant
  ): ConnectionIO[Int] =
    for {
      n <- sql"""update calendar_event_refs
                 set rrule = $truncatedRRule, updated_at = now()
                 where id = $masterId and tenant_id = $tenantId and deleted_at is null""".update.run
      _ <- sql"""update calendar_event_refs
                 set deleted_at = now(), updated_at = now()
                 where recurrence_master_id = $masterId
                   and tenant_id = $tenantId
                   and original_occurrence_at >= $fromOccurrenceAt
                   and deleted_at is null""".update.run
    } yield n

  def softDelete(id: UUID, tenantId: UUID): ConnectionIO[Int] =
    sql"update calendar_event_refs set deleted_at = now(), updated_at = now() where id = $id and tenant_id = $tenantId and deleted_at is null".update.run

  def softDeleteSeries(masterId: UUID, tenantId: UUID): ConnectionIO[Int] =
    for {
      n1 <- softDelete(masterId, tenantId)
      n2 <- sql"""update calendar_event_refs
                  set deleted_at = now(), updated_at = now()
                  where recurrence_master_id = $masterId and tenant_id = $tenantId and deleted_at is null""".update.run
    } yield n1 + n2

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

  /** The merged view across `[from, to]`:
    *   1. Standalone non-recurring native/Google events in range 2. Expanded RFC 5545 recurring master events (`rrule
    *      is not null`) with `EXDATE` exclusions, exception overrides, IANA DST gap/overlap handling, and `all_day`
    *      date-only preservation 3. Read-only overlays from due tasks (including recurring task expansion!) and active
    *      maintenance plans.
    */
  def merged(tenantId: UUID, from: LocalDate, to: LocalDate): ConnectionIO[List[CalEvent]] =
    for {
      standalone <- (fr"select" ++ recCols ++ fr"""from calendar_event_refs
          where deleted_at is null
            and tenant_id = $tenantId
            and rrule is null
            and recurrence_master_id is null
            and start_on between $from and $to""")
        .query[RawRecRow]
        .to[List]
        .map(_.map(toRecord))

      masters <- (fr"select" ++ recCols ++ fr"""from calendar_event_refs
          where deleted_at is null
            and tenant_id = $tenantId
            and rrule is not null
            and recurrence_master_id is null
            and start_on <= $to""")
        .query[RawRecRow]
        .to[List]
        .map(_.map(toRecord))

      overridesByMaster <- listOverridesForMasters(masters.map(_.id), tenantId)

      orphanOverrides <- (fr"select" ++ recCols ++ fr"""from calendar_event_refs o
          where o.deleted_at is null
            and o.tenant_id = $tenantId
            and o.recurrence_master_id is not null
            and o.start_on between $from and $to
            and not exists (
              select 1 from calendar_event_refs m
              where m.id = o.recurrence_master_id
                and m.tenant_id = $tenantId
                and m.deleted_at is null
                and m.rrule is not null
            )""")
        .query[RawRecRow]
        .to[List]
        .map(_.map(toRecord))

      tasksOverlay <- sql"""select id, title, due_on, coalesce(nullif(time_zone, ''), 'Europe/London'),
                                   coalesce(rrule, recurrence), exdates
                            from tasks
                            where tenant_id = $tenantId
                              and status not in ('done', 'cancelled')
                              and due_on is not null
                              and due_on <= $to"""
        .query[(UUID, String, LocalDate, String, Option[String], Json)]
        .to[List]

      maintOverlay <- sql"""select id, title, next_due
                            from maintenance_plans
                            where tenant_id = $tenantId
                              and next_due between $from and $to
                              and active"""
        .query[(UUID, String, LocalDate)]
        .to[List]
    } yield {
      val standaloneEvents: List[CalEvent] = (standalone ++ orphanOverrides).map { r =>
        CalEvent(
          id = r.id,
          title = r.title,
          startOn = r.startOn,
          startTime = if (r.allDay) None else r.startTime,
          endTime = if (r.allDay) None else r.endTime,
          category = r.category.getOrElse("manual"),
          source = r.source,
          timezone = r.timezone,
          allDay = r.allDay,
          rrule = r.rrule,
          exdates = r.exdates,
          recurrenceMasterId = r.recurrenceMasterId,
          occurrenceAt = r.originalOccurrenceAt,
          isOverride = r.recurrenceMasterId.isDefined
        )
      }

      val recurringEvents: List[CalEvent] = masters.flatMap { m =>
        val ovRows = overridesByMaster.getOrElse(m.id, Nil).flatMap { ov =>
          ov.originalOccurrenceAt.map { origAt =>
            RRuleEngine.OverrideInstance(
              id = ov.id,
              originalOccurrenceAt = origAt,
              title = ov.title,
              startOn = ov.startOn,
              startTime = ov.startTime,
              endTime = ov.endTime,
              allDay = ov.allDay,
              timeZone = ov.timezone,
              category = ov.category.getOrElse(m.category.getOrElse("manual")),
              deleted = ov.deletedAt.isDefined
            )
          }
        }
        (m.startOn, m.rrule) match {
          case (Some(startOn), Some(rr)) =>
            RRuleEngine
              .expandEventSeries(
                masterId = m.id,
                title = m.title,
                masterStartOn = startOn,
                masterStartTime = m.startTime,
                masterEndTime = m.endTime,
                allDay = m.allDay,
                timeZone = m.timezone,
                category = m.category.getOrElse("manual"),
                rawRRule = rr,
                exdates = m.exdates,
                overrides = ovRows,
                windowFrom = from,
                windowTo = to
              )
              .map { occ =>
                CalEvent(
                  id = occ.id,
                  title = occ.title,
                  startOn = Some(occ.startOn),
                  startTime = occ.startTime,
                  endTime = occ.endTime,
                  category = occ.category,
                  source = m.source,
                  timezone = occ.timeZone,
                  allDay = occ.allDay,
                  rrule = occ.rrule,
                  exdates = m.exdates,
                  recurrenceMasterId = occ.masterId,
                  occurrenceAt = Some(occ.occurrenceAt),
                  isOverride = occ.isOverride
                )
              }
          case _ => Nil
        }
      }

      val taskEvents: List[CalEvent] = tasksOverlay.flatMap { case (tid, title, dueOn, tz, recOpt, exJ) =>
        val exs = parseExdates(exJ)
        recOpt.map(_.trim).filter(_.nonEmpty) match {
          case None =>
            if (!dueOn.isBefore(from) && !dueOn.isAfter(to))
              List(CalEvent(tid, title, Some(dueOn), None, None, "task", "task", tz, allDay = true))
            else Nil
          case Some(rawRec) =>
            RRuleEngine.fromLegacyOrRRule(rawRec) match {
              case Left(_) =>
                if (!dueOn.isBefore(from) && !dueOn.isAfter(to))
                  List(CalEvent(tid, title, Some(dueOn), None, None, "task", "task", tz, allDay = true))
                else Nil
              case Right(parsed) =>
                val exSet = exs.flatMap(s => scala.util.Try(LocalDate.parse(s.take(10))).toOption).toSet
                RRuleEngine
                  .generateDates(dueOn, parsed, to)
                  .filter(d => !d.isBefore(from) && !d.isAfter(to) && !exSet.contains(d))
                  .map { d =>
                    CalEvent(
                      id = tid,
                      title = title,
                      startOn = Some(d),
                      startTime = None,
                      endTime = None,
                      category = "task",
                      source = "task",
                      timezone = tz,
                      allDay = true,
                      rrule = Some(RRuleEngine.format(parsed))
                    )
                  }
            }
        }
      }

      val maintEvents: List[CalEvent] = maintOverlay.map { case (mid, title, nextDue) =>
        CalEvent(mid, title, Some(nextDue), None, None, "maintenance", "maintenance", "Europe/London", allDay = true)
      }

      (standaloneEvents ++ recurringEvents ++ taskEvents ++ maintEvents).sortBy { e =>
        (e.startOn.map(_.toEpochDay).getOrElse(Long.MaxValue), e.startTime.map(_.toSecondOfDay).getOrElse(-1))
      }
    }
}
