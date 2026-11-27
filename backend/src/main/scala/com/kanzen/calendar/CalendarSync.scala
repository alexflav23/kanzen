package com.kanzen.calendar

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.workspace.{PermanentIntegrationError, QueueRetryPolicy, RetryableIntegrationError, WorkspaceAuth}
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.{ACursor, Json, parser}
import io.circe.syntax._

import java.net.{URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.time._
import java.time.format.DateTimeFormatter
import java.util.UUID
import scala.util.Try

/** F07 Path B / Issue #12 — operator-configured mapping from a tenant's calendar scope to a Google calendar id,
  * including incremental `syncToken` cursor and webhook watch renewal state.
  */
final case class CalendarMap(
    googleCalendarId: String,
    direction: String,
    syncToken: Option[String] = None,
    watchChannelId: Option[String] = None,
    watchResourceId: Option[String] = None,
    watchExpiresAt: Option[Instant] = None,
    lastSyncedAt: Option[Instant] = None
)

object WorkspaceCalendarMapRepo {
  def find(tenantId: UUID, scope: String = "all"): ConnectionIO[Option[CalendarMap]] =
    sql"""select google_calendar_id, direction, sync_token, watch_channel_id, watch_resource_id, watch_expires_at, last_synced_at
          from workspace_calendar_map
          where tenant_id = $tenantId and scope = $scope""".query[CalendarMap].option

  def connect(tenantId: UUID, scope: String, googleCalendarId: String, direction: String, by: UUID): ConnectionIO[Int] =
    sql"""insert into workspace_calendar_map (tenant_id, scope, google_calendar_id, direction, created_by)
          values ($tenantId, $scope, $googleCalendarId, $direction, $by)
          on conflict (tenant_id, scope) do update set
            google_calendar_id = excluded.google_calendar_id,
            direction = excluded.direction""".update.run

  def updateSyncToken(tenantId: UUID, scope: String, syncToken: Option[String]): ConnectionIO[Int] =
    sql"""update workspace_calendar_map
          set sync_token = $syncToken, last_synced_at = now()
          where tenant_id = $tenantId and scope = $scope""".update.run

  def updateWatch(
      tenantId: UUID,
      scope: String,
      channelId: String,
      resourceId: Option[String],
      expiresAt: Instant
  ): ConnectionIO[Int] =
    sql"""update workspace_calendar_map
          set watch_channel_id = $channelId, watch_resource_id = $resourceId, watch_expires_at = $expiresAt
          where tenant_id = $tenantId and scope = $scope""".update.run
}

/** Per-event IANA timezone & DST conversion between Kanzen property-local wall-clock slots and Google Calendar RFC-3339
  * zoned timestamps (`Europe/London` GMT/BST vs `Asia/Singapore` UTC+8).
  */
object CalendarTimezone {
  val SupportedFallback = "Europe/London"

  def validZone(tz: String): ZoneId =
    Try(ZoneId.of(tz.trim)).getOrElse(ZoneId.of(SupportedFallback))

  def isValidZoneId(tz: String): Boolean =
    Try(ZoneId.of(tz.trim)).isSuccess

  /** Convert local `(date, startTime, endTime, tz)` into Google Calendar `{start, end}` JSON objects. Uses
    * `ZonedDateTime.of` so BST spring-forward / autumn-fallback transitions in `Europe/London` and fixed `+08:00` in
    * `Asia/Singapore` produce exact RFC-3339 offsets alongside explicit `"timeZone"`.
    */
  def toGoogleStartEnd(
      on: LocalDate,
      startTime: Option[LocalTime],
      endTime: Option[LocalTime],
      timezone: String
  ): (Json, Json) = {
    val zone = validZone(timezone)
    val zoneStr = zone.getId
    startTime match {
      case None =>
        val startObj = Json.obj("date" -> on.toString.asJson)
        val endObj = Json.obj("date" -> on.plusDays(1).toString.asJson)
        (startObj, endObj)
      case Some(st) =>
        val startZdt = ZonedDateTime.of(on, st, zone)
        val endZdt = endTime match {
          case Some(et) if !et.isBefore(st) => ZonedDateTime.of(on, et, zone)
          case Some(et) => ZonedDateTime.of(on.plusDays(1), et, zone)
          case None => startZdt.plusHours(1)
        }
        val fmt = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        val startObj = Json.obj(
          "dateTime" -> fmt.format(startZdt).asJson,
          "timeZone" -> zoneStr.asJson
        )
        val endObj = Json.obj(
          "dateTime" -> fmt.format(endZdt).asJson,
          "timeZone" -> zoneStr.asJson
        )
        (startObj, endObj)
    }
  }

  /** Parse Google Calendar `start` / `end` into Kanzen `(startOn, startTime, endTime, timezone)`. */
  def fromGoogleStartEnd(
      startCursor: ACursor,
      endCursor: ACursor,
      fallbackTimezone: String = SupportedFallback
  ): Option[(LocalDate, Option[LocalTime], Option[LocalTime], String)] = {
    val tzStr = startCursor
      .get[String]("timeZone")
      .toOption
      .filter(isValidZoneId)
      .orElse(endCursor.get[String]("timeZone").toOption.filter(isValidZoneId))
      .getOrElse(if (isValidZoneId(fallbackTimezone)) fallbackTimezone else SupportedFallback)
    val zone = validZone(tzStr)

    startCursor.get[String]("dateTime").toOption match {
      case Some(dtStr) =>
        Try(OffsetDateTime.parse(dtStr).atZoneSameInstant(zone)).toOption.map { startZdt =>
          val endLocalOpt = endCursor
            .get[String]("dateTime")
            .toOption
            .flatMap(e => Try(OffsetDateTime.parse(e).atZoneSameInstant(zone).toLocalTime).toOption)
          (startZdt.toLocalDate, Some(startZdt.toLocalTime), endLocalOpt, zone.getId)
        }
      case None =>
        startCursor.get[String]("date").toOption.flatMap(d => Try(LocalDate.parse(d)).toOption).map { ld =>
          (ld, None, None, zone.getId)
        }
    }
  }
}

/** A queued outbound push (durable; the worker drains it). */
final case class SyncTask(
    id: UUID,
    tenantId: UUID,
    eventId: UUID,
    op: String,
    attempts: Int = 0,
    maxAttempts: Int = 5
)

/** Queue inspection row surfaced in Workspace queue health (#12). */
final case class CalendarQueueItemView(
    id: UUID,
    eventId: UUID,
    op: String,
    status: String,
    attempts: Int,
    maxAttempts: Int,
    lastError: Option[String],
    nextAttemptAt: Instant,
    deadLetteredAt: Option[Instant]
)

object CalendarSyncQueueRepo {

  /** Enqueue a push; re-emitting the same (event, op) coalesces (re-arms to pending) rather than duplicating. */
  def enqueue(tenantId: UUID, eventId: UUID, op: String): ConnectionIO[Int] =
    sql"""insert into calendar_sync_queue (tenant_id, event_id, op, next_attempt_at)
          values ($tenantId, $eventId, $op, now())
          on conflict (event_id, op) do update
            set status = 'pending', attempts = 0, next_attempt_at = now(), dead_lettered_at = null, last_error = null""".update.run

  def eligible(limit: Int, now: Instant): ConnectionIO[List[SyncTask]] =
    sql"""select id, tenant_id, event_id, op, attempts, max_attempts from calendar_sync_queue
          where status in ('pending', 'retrying') and next_attempt_at <= $now
          order by next_attempt_at, created_at limit $limit"""
      .query[SyncTask]
      .to[List]

  def pending(limit: Int): ConnectionIO[List[SyncTask]] =
    eligible(limit, Instant.now())

  def markSynced(id: UUID, googleEventId: String): ConnectionIO[Int] =
    sql"""update calendar_sync_queue set status = 'synced', google_event_id = $googleEventId,
          attempts = attempts + 1, synced_at = now(), last_error = null, dead_lettered_at = null
          where id = $id""".update.run

  def markFailed(id: UUID, err: String): ConnectionIO[Int] =
    sql"""update calendar_sync_queue set status = 'failed', attempts = attempts + 1, last_error = $err
          where id = $id""".update.run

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
      sql"""update calendar_sync_queue
            set status = 'dead_letter', attempts = $nextAttempts, last_error = $err, dead_lettered_at = $now
            where id = $id""".update.run.as("dead_letter")
    } else {
      val delaySec =
        QueueRetryPolicy.backoffSeconds(nextAttempts, baseDelaySeconds, retryAfterSeconds = retryAfterSeconds)
      val nextAt = now.plusSeconds(delaySec)
      sql"""update calendar_sync_queue
            set status = 'retrying', attempts = $nextAttempts, last_error = $err, next_attempt_at = $nextAt
            where id = $id""".update.run.as("retrying")
    }
  }

  def hasPendingLocalChange(tenantId: UUID, eventId: UUID): ConnectionIO[Boolean] =
    sql"""select exists(
            select 1 from calendar_sync_queue
            where tenant_id = $tenantId and event_id = $eventId and status in ('pending', 'retrying')
          )""".query[Boolean].unique

  def countsByStatus(tenantId: UUID): ConnectionIO[Map[String, Long]] =
    sql"""select status, count(*) from calendar_sync_queue
          where tenant_id = $tenantId group by status"""
      .query[(String, Long)]
      .to[List]
      .map(_.toMap)

  def listAttentionItems(tenantId: UUID, limit: Int = 25): ConnectionIO[List[CalendarQueueItemView]] =
    sql"""select id, event_id, op, status, attempts, max_attempts, last_error, next_attempt_at, dead_lettered_at
          from calendar_sync_queue
          where tenant_id = $tenantId and status in ('pending', 'retrying', 'dead_letter', 'failed')
          order by created_at desc limit $limit"""
      .query[CalendarQueueItemView]
      .to[List]

  def operatorRetry(tenantId: UUID, itemId: Option[UUID], now: Instant = Instant.now()): ConnectionIO[Int] =
    itemId match {
      case Some(id) =>
        sql"""update calendar_sync_queue
              set status = 'pending', attempts = 0, next_attempt_at = $now, dead_lettered_at = null, last_error = null
              where tenant_id = $tenantId and id = $id and status in ('retrying', 'dead_letter', 'failed')""".update.run
      case None =>
        sql"""update calendar_sync_queue
              set status = 'pending', attempts = 0, next_attempt_at = $now, dead_lettered_at = null, last_error = null
              where tenant_id = $tenantId and status in ('retrying', 'dead_letter', 'failed')""".update.run
    }
}

final case class CalendarPullResult(
    upserted: Int,
    deleted: Int,
    conflictsLocalWon: Int,
    nextSyncToken: Option[String]
)

final case class CalendarWatchState(
    channelId: String,
    resourceId: Option[String],
    expiresAt: Instant,
    renewed: Boolean
)

trait CalendarSync {
  def push(tenantId: UUID, googleCalendarId: String, eventId: UUID, op: String): IO[String]
  def pull(tenantId: UUID, scope: String = "all"): IO[CalendarPullResult] =
    IO.pure(CalendarPullResult(0, 0, 0, None))
  def ensureWatch(
      tenantId: UUID,
      webhookUrl: String,
      scope: String = "all",
      now: Instant = Instant.now()
  ): IO[Option[CalendarWatchState]] =
    IO.pure(None)
}

final class StubCalendarSync(wsAuth: WorkspaceAuth) extends CalendarSync {
  def push(tenantId: UUID, googleCalendarId: String, eventId: UUID, op: String): IO[String] =
    wsAuth
      .tokenFor(tenantId, "calendar-sync@kanzen", List("https://www.googleapis.com/auth/calendar"))
      .as(s"stub-gcal:$googleCalendarId:$eventId:$op")
}

/** Issue #12 — Bidirectional Google Calendar sync adapter:
  *   - **Push**: inserts/updates/deletes native Kanzen events in Google Calendar with per-event IANA timezone/DST,
  *     `If-Match` etag optimistic concurrency, and deterministic `412` conflict resolution (last-writer-wins comparing
  *     `local.updated_at` vs `remote.updated`).
  *   - **Pull**: incremental `syncToken` cursor sync (with automatic `410 Gone` full-resync recovery), soft-deleting
  *     cancelled remote events and preserving newer pending local edits on conflict.
  *   - **Watch renewal**: renews Google Calendar push channels before expiry (`watch_expires_at <= now + 24h`).
  */
final class HttpCalendarSync(
    xa: Transactor[IO],
    wsAuth: WorkspaceAuth,
    apiBaseUrl: String = "https://www.googleapis.com/calendar/v3",
    httpClient: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
) extends CalendarSync {

  private val Scopes = List("https://www.googleapis.com/auth/calendar")

  private def actorEmail(tenantId: UUID): ConnectionIO[String] =
    sql"""select coalesce(
            (select 'concierge@' || domain from workspace_integrations where tenant_id = $tenantId and deleted_at is null limit 1),
            'calendar-sync@kanzen'
          )""".query[String].unique

  override def push(tenantId: UUID, googleCalendarId: String, eventId: UUID, op: String): IO[String] =
    (CalendarRepo.findRecord(eventId, tenantId), actorEmail(tenantId)).tupled.transact(xa).flatMap {
      case (None, _) =>
        IO.raiseError(PermanentIntegrationError("calendar-sync", 404, s"calendar event $eventId not found"))
      case (Some(rec), actor) =>
        wsAuth.tokenFor(tenantId, actor, Scopes).flatMap { token =>
          val encCal = URLEncoder.encode(googleCalendarId, "UTF-8")
          if (op == "delete" || rec.deletedAt.isDefined) {
            rec.googleEventId.filter(_.nonEmpty) match {
              case None => IO.pure(s"local-deleted:$eventId")
              case Some(gid) =>
                val encEv = URLEncoder.encode(gid, "UTF-8")
                request(token, "DELETE", s"/calendars/$encCal/events/$encEv", None, None).flatMap {
                  case (code, _, _) if (code >= 200 && code < 300) || code == 404 || code == 410 =>
                    IO.pure(gid)
                  case (code, json, retryAfter) =>
                    raiseHttpError("calendar-push", code, json, retryAfter)
                }
            }
          } else {
            val payload = eventToGoogleJson(rec).noSpaces
            rec.googleEventId.filter(_.nonEmpty) match {
              case None =>
                request(token, "POST", s"/calendars/$encCal/events", Some(payload), None).flatMap {
                  case (code, json, _) if code >= 200 && code < 300 =>
                    persistPushSuccess(rec.id, tenantId, json)
                  case (code, json, retryAfter) =>
                    raiseHttpError("calendar-push", code, json, retryAfter)
                }
              case Some(gid) =>
                val encEv = URLEncoder.encode(gid, "UTF-8")
                request(token, "PUT", s"/calendars/$encCal/events/$encEv", Some(payload), rec.etag).flatMap {
                  case (code, json, _) if code >= 200 && code < 300 =>
                    persistPushSuccess(rec.id, tenantId, json)
                  case (412, _, _) =>
                    resolveConflictOnPush(token, encCal, encEv, gid, rec, tenantId, payload)
                  case (code, json, retryAfter) =>
                    raiseHttpError("calendar-push", code, json, retryAfter)
                }
            }
          }
        }
    }

  private def resolveConflictOnPush(
      token: String,
      encCal: String,
      encEv: String,
      gid: String,
      local: CalendarEventRecord,
      tenantId: UUID,
      payload: String
  ): IO[String] =
    request(token, "GET", s"/calendars/$encCal/events/$encEv", None, None).flatMap {
      case (code, remoteJson, retryAfter) if code < 200 || code >= 300 =>
        raiseHttpError("calendar-push", code, remoteJson, retryAfter)
      case (_, remoteJson, _) =>
        val remoteUpdated = parseRemoteUpdated(remoteJson)
        val remoteEtag = remoteJson.hcursor.get[String]("etag").toOption
        val localWins = remoteUpdated.forall(ru => !local.updatedAt.isBefore(ru))
        if (localWins) {
          // Local edit is newer or equal -> overwrite remote using fresh etag
          request(token, "PUT", s"/calendars/$encCal/events/$encEv", Some(payload), remoteEtag).flatMap {
            case (code, updatedJson, _) if code >= 200 && code < 300 =>
              persistPushSuccess(local.id, tenantId, updatedJson)
            case (code, errJson, retryAfter) =>
              raiseHttpError("calendar-push", code, errJson, retryAfter)
          }
        } else {
          // Remote edit is strictly newer -> accept remote into Kanzen without clobbering
          applyRemoteEventToLocal(tenantId, remoteJson, local.timezone).transact(xa).as(gid)
        }
    }

  override def pull(tenantId: UUID, scope: String = "all"): IO[CalendarPullResult] =
    (WorkspaceCalendarMapRepo.find(tenantId, scope), actorEmail(tenantId)).tupled.transact(xa).flatMap {
      case (None, _) => IO.pure(CalendarPullResult(0, 0, 0, None))
      case (Some(map), _) if map.direction == "push" => IO.pure(CalendarPullResult(0, 0, 0, map.syncToken))
      case (Some(map), actor) =>
        wsAuth.tokenFor(tenantId, actor, Scopes).flatMap { token =>
          val encCal = URLEncoder.encode(map.googleCalendarId, "UTF-8")
          fetchEventsList(token, encCal, map.syncToken).flatMap { case (items, nextSyncToken, calTz) =>
            items
              .foldLeftM((0, 0, 0)) { case ((ups, dels, localWins), item) =>
                val c = item.hcursor
                val gidOpt = c.get[String]("id").toOption.filter(_.nonEmpty)
                val status = c.get[String]("status").getOrElse("confirmed")
                gidOpt match {
                  case None => IO.pure((ups, dels, localWins))
                  case Some(gid) if status == "cancelled" =>
                    CalendarRepo.softDeleteByGoogleId(gid, tenantId).transact(xa).map(n => (ups, dels + n, localWins))
                  case Some(gid) =>
                    val remoteUpd = parseRemoteUpdated(item)
                    (for {
                      existing <- CalendarRepo.findByGoogleEventId(gid, tenantId)
                      pendingLocal <- existing.fold(false.pure[ConnectionIO])(ex =>
                        CalendarSyncQueueRepo.hasPendingLocalChange(tenantId, ex.id)
                      )
                      outcome <- existing match {
                        case Some(ex) if pendingLocal && remoteUpd.forall(ru => ex.updatedAt.isAfter(ru)) =>
                          (ups, dels, localWins + 1).pure[ConnectionIO]
                        case _ =>
                          applyRemoteEventToLocal(tenantId, item, calTz.getOrElse("Europe/London"))
                            .map(n => (ups + n, dels, localWins))
                      }
                    } yield outcome).transact(xa)
                }
              }
              .flatMap { case (ups, dels, lw) =>
                WorkspaceCalendarMapRepo
                  .updateSyncToken(tenantId, scope, nextSyncToken.orElse(map.syncToken))
                  .transact(xa)
                  .as(CalendarPullResult(ups, dels, lw, nextSyncToken.orElse(map.syncToken)))
              }
          }
        }
    }

  override def ensureWatch(
      tenantId: UUID,
      webhookUrl: String,
      scope: String = "all",
      now: Instant = Instant.now()
  ): IO[Option[CalendarWatchState]] =
    (WorkspaceCalendarMapRepo.find(tenantId, scope), actorEmail(tenantId)).tupled.transact(xa).flatMap {
      case (None, _) => IO.pure(None)
      case (Some(map), actor) =>
        val stillFresh = for {
          cid <- map.watchChannelId
          exp <- map.watchExpiresAt if exp.isAfter(now.plusSeconds(86400L))
        } yield CalendarWatchState(cid, map.watchResourceId, exp, renewed = false)

        stillFresh match {
          case Some(existing) => IO.pure(Some(existing))
          case None =>
            wsAuth.tokenFor(tenantId, actor, Scopes).flatMap { token =>
              val encCal = URLEncoder.encode(map.googleCalendarId, "UTF-8")
              val newChannelId = s"kanzen-cal-${UUID.randomUUID()}"
              val requestedExp = now.plusSeconds(7L * 86400L)
              val body = Json
                .obj(
                  "id" -> newChannelId.asJson,
                  "type" -> "web_hook".asJson,
                  "address" -> webhookUrl.asJson,
                  "expiration" -> requestedExp.toEpochMilli.toString.asJson
                )
                .noSpaces
              request(token, "POST", s"/calendars/$encCal/events/watch", Some(body), None).flatMap {
                case (code, json, _) if code >= 200 && code < 300 =>
                  val c = json.hcursor
                  val cid = c.get[String]("id").getOrElse(newChannelId)
                  val rid = c.get[String]("resourceId").toOption
                  val exp = c
                    .get[String]("expiration")
                    .toOption
                    .flatMap(s => Try(Instant.ofEpochMilli(s.toLong)).toOption)
                    .orElse(c.get[Long]("expiration").toOption.map(Instant.ofEpochMilli))
                    .getOrElse(requestedExp)
                  WorkspaceCalendarMapRepo
                    .updateWatch(tenantId, scope, cid, rid, exp)
                    .transact(xa)
                    .as(Some(CalendarWatchState(cid, rid, exp, renewed = true)))
                case (code, json, retryAfter) =>
                  raiseHttpError("calendar-watch", code, json, retryAfter)
              }
            }
        }
    }

  private def fetchEventsList(
      token: String,
      encCal: String,
      syncToken: Option[String]
  ): IO[(List[Json], Option[String], Option[String])] = {
    val query = syncToken.filter(_.nonEmpty) match {
      case Some(st) => s"?syncToken=${URLEncoder.encode(st, "UTF-8")}"
      case None => "?singleEvents=true&maxResults=100"
    }
    request(token, "GET", s"/calendars/$encCal/events$query", None, None).flatMap {
      case (410, _, _) if syncToken.isDefined =>
        // Google syncToken expired -> automatic clean full resync
        fetchEventsList(token, encCal, None)
      case (code, json, _) if code >= 200 && code < 300 =>
        val c = json.hcursor
        val items = c.downField("items").values.getOrElse(Iterable.empty).toList
        val nextTok = c.get[String]("nextSyncToken").toOption.filter(_.nonEmpty)
        val calTz = c.get[String]("timeZone").toOption.filter(CalendarTimezone.isValidZoneId)
        IO.pure((items, nextTok, calTz))
      case (code, json, retryAfter) =>
        raiseHttpError("calendar-pull", code, json, retryAfter)
    }
  }

  private def applyRemoteEventToLocal(tenantId: UUID, item: Json, fallbackTz: String): ConnectionIO[Int] = {
    val c = item.hcursor
    val gidOpt = c.get[String]("id").toOption.filter(_.nonEmpty)
    val title = c.get[String]("summary").toOption.filter(_.trim.nonEmpty).getOrElse("Calendar event")
    val etag = c.get[String]("etag").toOption
    val remoteUpdated = parseRemoteUpdated(item)
    val parsedTimes = CalendarTimezone.fromGoogleStartEnd(c.downField("start"), c.downField("end"), fallbackTz)
    val recurrenceLines = c
      .downField("recurrence")
      .as[List[String]]
      .toOption
      .getOrElse(Nil)
    val rruleOpt = recurrenceLines
      .collectFirst { case l if l.toUpperCase.startsWith("RRULE:") => l.substring(6).trim }
      .filter(_.nonEmpty)
    val exdates = recurrenceLines.flatMap { l =>
      if (l.toUpperCase.startsWith("EXDATE")) {
        val parsed = CalendarFeed.parseIcs(
          s"BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nDTSTART:20260101T000000Z\r\n$l\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        )
        parsed.headOption.map(_.exdates).getOrElse(Nil)
      } else Nil
    }
    val recurringParentGid = c.get[String]("recurringEventId").toOption.filter(_.nonEmpty)
    val origStartCursor = c.downField("originalStartTime")
    val origOccurrenceOpt: Option[Instant] =
      origStartCursor
        .get[String]("dateTime")
        .toOption
        .flatMap(dt => Try(OffsetDateTime.parse(dt).toInstant).toOption)
        .orElse(
          origStartCursor
            .get[String]("date")
            .toOption
            .flatMap(d => Try(LocalDate.parse(d).atStartOfDay(ZoneOffset.UTC).toInstant).toOption)
        )

    (gidOpt, parsedTimes) match {
      case (Some(gid), Some((on, st, et, tz))) =>
        for {
          masterIdOpt <- recurringParentGid.flatTraverse(pgid =>
            CalendarRepo.findByGoogleEventId(pgid, tenantId).map(_.map(_.id))
          )
          n <- CalendarRepo.upsert(
            googleEventId = gid,
            title = title,
            startOn = on,
            source = "google",
            tenantId = tenantId,
            startTime = st,
            endTime = et,
            timezone = tz,
            etag = etag,
            remoteUpdatedAt = remoteUpdated,
            rrule = rruleOpt,
            exdates = exdates,
            recurrenceMasterId = masterIdOpt,
            originalOccurrenceAt = origOccurrenceOpt,
            allDay = Some(st.isEmpty)
          )
        } yield n
      case _ => 0.pure[ConnectionIO]
    }
  }

  private def persistPushSuccess(eventId: UUID, tenantId: UUID, json: Json): IO[String] = {
    val c = json.hcursor
    val gid = c.get[String]("id").getOrElse(eventId.toString)
    val etag = c.get[String]("etag").toOption
    val remoteUpdated = parseRemoteUpdated(json)
    CalendarRepo.setGoogleSyncState(eventId, tenantId, gid, etag, remoteUpdated).transact(xa).as(gid)
  }

  private def parseRemoteUpdated(json: Json): Option[Instant] =
    json.hcursor.get[String]("updated").toOption.flatMap(s => Try(Instant.parse(s)).toOption)

  def eventToGoogleJson(rec: CalendarEventRecord, masterGoogleIdOpt: Option[String] = None): Json = {
    val on = rec.startOn.getOrElse(LocalDate.now())
    val (startObj, endObj) =
      CalendarTimezone.toGoogleStartEnd(
        on,
        if (rec.allDay) None else rec.startTime,
        if (rec.allDay) None else rec.endTime,
        rec.timezone
      )
    val recurrenceArr: List[String] = {
      val rr = rec.rrule.map(_.trim.replaceFirst("(?i)^RRULE:", "")).filter(_.nonEmpty).map(r => s"RRULE:$r").toList
      val dtFmt = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
      val dFmt = DateTimeFormatter.ofPattern("yyyyMMdd")
      val zone = CalendarTimezone.validZone(rec.timezone)
      val exs = rec.exdates.flatMap { rawEx =>
        if (rec.allDay) {
          Try(LocalDate.parse(rawEx.take(10))).toOption.map(ld => s"EXDATE;VALUE=DATE:${ld.format(dFmt)}")
        } else {
          Try(Instant.parse(rawEx)).toOption.map { inst =>
            s"EXDATE;TZID=${zone.getId}:${inst.atZone(zone).format(dtFmt)}"
          }
        }
      }
      rr ++ exs
    }
    val baseFields = List(
      Some("summary" -> rec.title.asJson),
      Some("start" -> startObj),
      Some("end" -> endObj),
      if (recurrenceArr.nonEmpty) Some("recurrence" -> recurrenceArr.asJson) else None,
      masterGoogleIdOpt.map(mgid => "recurringEventId" -> mgid.asJson),
      rec.originalOccurrenceAt.map { origInst =>
        val origObj =
          if (rec.allDay) Json.obj("date" -> origInst.atZone(ZoneOffset.UTC).toLocalDate.toString.asJson)
          else {
            val zdt = origInst.atZone(CalendarTimezone.validZone(rec.timezone))
            Json.obj(
              "dateTime" -> DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(zdt).asJson,
              "timeZone" -> zdt.getZone.getId.asJson
            )
          }
        "originalStartTime" -> origObj
      }
    ).flatten
    Json.obj(baseFields: _*)
  }

  private def request(
      token: String,
      method: String,
      pathAndQuery: String,
      bodyOpt: Option[String],
      ifMatchEtag: Option[String]
  ): IO[(Int, Json, Option[Long])] =
    IO.blocking {
      val b = HttpRequest
        .newBuilder(URI.create(s"${apiBaseUrl.stripSuffix("/")}$pathAndQuery"))
        .timeout(Duration.ofSeconds(10))
        .header("Authorization", s"Bearer $token")
        .header("Accept", "application/json")
      val withEtag = ifMatchEtag.fold(b)(et => b.header("If-Match", et))
      val withMethod = bodyOpt match {
        case Some(body) =>
          withEtag
            .header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
        case None =>
          withEtag.method(method, HttpRequest.BodyPublishers.noBody())
      }
      httpClient.send(withMethod.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
    }.redeemWith(
      ex =>
        IO.raiseError(RetryableIntegrationError("calendar-sync", None, s"network error: ${ex.getClass.getSimpleName}")),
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

  private def raiseHttpError[A](service: String, code: Int, json: Json, retryAfter: Option[Long]): IO[A] = {
    val msg = json.hcursor.downField("error").get[String]("message").getOrElse(s"HTTP $code")
    if (code == 429 || code >= 500) IO.raiseError(RetryableIntegrationError(service, Some(code), msg, retryAfter))
    else IO.raiseError(PermanentIntegrationError(service, code, msg))
  }
}

/** The IO worker that drains the calendar push queue with bounded exponential backoff + dead-letter handling (#12). */
object CalendarSyncWorker {
  import scala.concurrent.duration._

  def drainOnce(
      xa: Transactor[IO],
      sync: CalendarSync,
      nowOverride: Option[Instant] = None,
      baseDelaySeconds: Long = QueueRetryPolicy.DefaultBaseDelaySeconds
  ): IO[Int] =
    nowOverride.fold(IO.realTimeInstant)(IO.pure).flatMap { now =>
      CalendarSyncQueueRepo.eligible(100, now).transact(xa).flatMap { tasks =>
        tasks
          .traverse_ { t =>
            WorkspaceCalendarMapRepo.find(t.tenantId).transact(xa).flatMap {
              case None =>
                CalendarSyncQueueRepo.markFailed(t.id, "no calendar mapping").transact(xa).void
              case Some(m) =>
                sync.push(t.tenantId, m.googleCalendarId, t.eventId, t.op).attempt.flatMap {
                  case Right(gid) =>
                    CalendarSyncQueueRepo.markSynced(t.id, gid).transact(xa).void
                  case Left(e) if QueueRetryPolicy.isRetryable(e) =>
                    CalendarSyncQueueRepo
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
                    CalendarSyncQueueRepo
                      .markFailed(t.id, Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
                      .transact(xa)
                      .void
                }
            }
          }
          .as(tasks.size)
      }
    }

  def run(xa: Transactor[IO], sync: CalendarSync, every: FiniteDuration = 2.seconds): IO[Unit] =
    (drainOnce(xa, sync).attempt *> IO.sleep(every)).foreverM
}
