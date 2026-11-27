package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.calendar.{CalEvent, CalendarEventRecord, CalendarFeed, CalendarRepo, CalendarTimezone, RRuleEngine}
import com.kanzen.events.{DomainWriter, Events, Subject}
import com.kanzen.identity.UserRepo
import doobie.ConnectionIO
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.time.{Instant, LocalDate, LocalTime}
import java.util.UUID

/** F07 / Issue #34 — household calendar with RFC 5545 `RRULE` + `EXDATE`, `this | future | series` editing/deletion,
  * accessible keyboard/pointer rescheduling, per-event IANA timezone & `allDay` semantics, and lossless `.ics` feed.
  */
object Calendar {
  private type Out[A] = Either[(StatusCode, ApiError), A]
  private val CATEGORIES = Set("delivery", "maintenance", "booking", "hr", "finance", "manual", "task")
  private val SCOPES = Set("this", "future", "series")

  final case class EventView(
      id: UUID,
      title: String,
      startOn: Option[LocalDate],
      startTime: Option[LocalTime],
      endTime: Option[LocalTime],
      category: String,
      source: String,
      readOnly: Boolean,
      timezone: String = "Europe/London",
      timeZone: String = "Europe/London",
      allDay: Boolean = false,
      rrule: Option[String] = None,
      exdates: List[String] = Nil,
      recurrenceMasterId: Option[UUID] = None,
      occurrenceAt: Option[Instant] = None,
      isOverride: Boolean = false
  )

  final case class CreateReq(
      title: String,
      on: LocalDate,
      category: Option[String],
      propertyId: Option[UUID],
      startTime: Option[LocalTime],
      endTime: Option[LocalTime],
      timezone: Option[String] = None,
      timeZone: Option[String] = None,
      allDay: Option[Boolean] = None,
      rrule: Option[String] = None,
      exdates: Option[List[String]] = None
  )

  final case class UpdateReq(
      title: String,
      on: LocalDate,
      category: String,
      startTime: Option[LocalTime],
      endTime: Option[LocalTime],
      timezone: Option[String] = None,
      timeZone: Option[String] = None,
      allDay: Option[Boolean] = None,
      rrule: Option[String] = None,
      clearRRule: Option[Boolean] = None,
      exdates: Option[List[String]] = None,
      scope: Option[String] = None,
      occurrenceAt: Option[String] = None
  )

  final case class RescheduleReq(
      on: LocalDate,
      startTime: Option[LocalTime] = None,
      endTime: Option[LocalTime] = None,
      allDay: Option[Boolean] = None,
      timeZone: Option[String] = None,
      scope: Option[String] = None,
      occurrenceAt: Option[String] = None
  )

  final case class Ok(ok: Boolean)
  final case class FeedUrl(path: String)

  private def ev(c: CalEvent): EventView = EventView(
    id = c.id,
    title = c.title,
    startOn = c.startOn,
    startTime = if (c.allDay) None else c.startTime,
    endTime = if (c.allDay) None else c.endTime,
    category = c.category,
    source = c.source,
    readOnly = c.source == "task" || c.source == "maintenance",
    timezone = c.timezone,
    timeZone = c.timezone,
    allDay = c.allDay || c.startTime.isEmpty,
    rrule = c.rrule,
    exdates = c.exdates,
    recurrenceMasterId = c.recurrenceMasterId,
    occurrenceAt = c.occurrenceAt,
    isOverride = c.isOverride
  )

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to calendar"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "No such event."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))

  private val viewA = Actions.byKey("calendar:view")
  private val editA = Actions.byKey("calendar:edit")
  private val createA = Actions.byKey("calendar:create")

  private def read[A](p: Principal, q: ConnectionIO[A]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(a => if (a.can(viewA)) q.map(Right(_): Out[A]) else (Left(forbidden): Out[A]).pure[ConnectionIO])

  def recurrenceSpec(xa: Transactor[IO], p: Principal): IO[Out[RRuleEngine.RecurrenceSpec]] =
    read(p, RRuleEngine.spec.pure[ConnectionIO]).transact(xa)

  def events(
      xa: Transactor[IO],
      p: Principal,
      from: LocalDate,
      to: LocalDate,
      category: Option[String]
  ): IO[Out[List[EventView]]] =
    read(p, CalendarRepo.merged(p.tenantId, from, to).map(_.map(ev).filter(e => category.forall(_ == e.category))))
      .transact(xa)

  private def normalizeAndValidateRRule(rawOpt: Option[String]): Either[(StatusCode, ApiError), Option[String]] =
    rawOpt.map(_.trim).filter(_.nonEmpty) match {
      case None => Right(None)
      case Some(raw) =>
        RRuleEngine.parse(raw).left.map(badReq).map(parsed => Some(RRuleEngine.format(parsed)))
    }

  private def pickRequestedTz(tz1: Option[String], tz2: Option[String]): Option[String] =
    tz2.map(_.trim).filter(_.nonEmpty).orElse(tz1.map(_.trim).filter(_.nonEmpty))

  def create(xa: Transactor[IO], p: Principal, r: CreateReq): IO[Out[EventView]] = {
    val cat = r.category.getOrElse("manual")
    val reqTz = pickRequestedTz(r.timezone, r.timeZone)
    if (r.title.trim.isEmpty) IO.pure(Left(badReq("title required")))
    else if (!CATEGORIES.contains(cat)) IO.pure(Left(badReq(s"category must be one of ${CATEGORIES.mkString(", ")}")))
    else if (reqTz.exists(tz => !CalendarTimezone.isValidZoneId(tz)))
      IO.pure(Left(badReq("invalid IANA timezone")))
    else
      normalizeAndValidateRRule(r.rrule) match {
        case Left(err) => IO.pure(Left(err))
        case Right(validRRule) =>
          val isAllDay = r.allDay.getOrElse(r.startTime.isEmpty)
          val effStart = if (isAllDay) None else r.startTime
          val effEnd = if (isAllDay) None else r.endTime
          val exs = r.exdates.getOrElse(Nil).map(_.trim).filter(_.nonEmpty).distinct
          Authz
            .forUser(p.userId, p.role, p.tenantId)
            .flatMap { a =>
              if (!a.can(createA))
                MutationBoundary.deny[ApiError, EventView](
                  p,
                  "calendar.create",
                  "calendar_event",
                  detail = Json.obj("title" -> r.title.asJson),
                  err = forbidden
                )
              else
                for {
                  resolvedTz <- reqTz match {
                    case Some(tz) => CalendarTimezone.validZone(tz).getId.pure[ConnectionIO]
                    case None => CalendarRepo.defaultTimezoneForProperty(r.propertyId, p.tenantId)
                  }
                  id <- DomainWriter
                    .writeForPrincipal(
                      p = p,
                      action = "calendar.create",
                      eventType = Events.Calendar.Created,
                      propertyId = r.propertyId
                    )(
                      CalendarRepo.createNative(
                        ownerId = p.userId,
                        tenantId = p.tenantId,
                        title = r.title.trim,
                        on = r.on,
                        category = cat,
                        propertyId = r.propertyId,
                        source = "manual",
                        sourceId = None,
                        startTime = effStart,
                        endTime = effEnd,
                        timezone = Some(resolvedTz),
                        allDay = Some(isAllDay),
                        rrule = validRRule,
                        exdates = exs
                      )
                    )(
                      subjectOf = id => Subject("calendar_event", id),
                      payloadOf = id =>
                        Json.obj(
                          "id" -> id.asJson,
                          "title" -> r.title.trim.asJson,
                          "on" -> r.on.toString.asJson,
                          "category" -> cat.asJson,
                          "startTime" -> effStart.map(_.toString).asJson,
                          "endTime" -> effEnd.map(_.toString).asJson,
                          "timezone" -> resolvedTz.asJson,
                          "allDay" -> isAllDay.asJson,
                          "rrule" -> validRRule.asJson
                        )
                    )
                } yield Right(
                  EventView(
                    id = id,
                    title = r.title.trim,
                    startOn = Some(r.on),
                    startTime = effStart,
                    endTime = effEnd,
                    category = cat,
                    source = "manual",
                    readOnly = false,
                    timezone = resolvedTz,
                    timeZone = resolvedTz,
                    allDay = isAllDay,
                    rrule = validRRule,
                    exdates = exs
                  )
                ): Out[EventView]
            }
            .transact(xa)
      }
  }

  private def resolveMasterAndOccurrence(
      rec: CalendarEventRecord,
      occurrenceAtOpt: Option[String],
      tenantId: UUID
  ): ConnectionIO[(CalendarEventRecord, Option[Instant])] =
    rec.recurrenceMasterId match {
      case Some(mid) =>
        CalendarRepo.findActiveRecord(mid, tenantId).map {
          case Some(master) => (master, rec.originalOccurrenceAt)
          case None => (rec, rec.originalOccurrenceAt)
        }
      case None =>
        val zone = CalendarTimezone.validZone(rec.timezone)
        val occOpt = occurrenceAtOpt
          .flatMap(raw => RRuleEngine.parseOccurrenceKey(raw, rec.startTime, rec.allDay, zone))
          .orElse(rec.startOn.map(ld => RRuleEngine.occurrenceInstantFor(ld, rec.startTime, rec.allDay, zone)._1))
        (rec, occOpt).pure[ConnectionIO]
    }

  def update(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      r: UpdateReq,
      queryScope: Option[String] = None,
      queryOccurrenceAt: Option[String] = None
  ): IO[Out[Ok]] = {
    val reqTz = pickRequestedTz(r.timezone, r.timeZone)
    val effScope = queryScope.orElse(r.scope).map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("series")
    val effOccurrenceAt = queryOccurrenceAt.orElse(r.occurrenceAt).map(_.trim).filter(_.nonEmpty)

    if (r.title.trim.isEmpty) IO.pure(Left(badReq("title required")))
    else if (!CATEGORIES.contains(r.category))
      IO.pure(Left(badReq(s"category must be one of ${CATEGORIES.mkString(", ")}")))
    else if (!SCOPES.contains(effScope))
      IO.pure(Left(badReq(s"scope must be one of ${SCOPES.mkString(", ")}")))
    else if (reqTz.exists(tz => !CalendarTimezone.isValidZoneId(tz)))
      IO.pure(Left(badReq("invalid IANA timezone")))
    else
      normalizeAndValidateRRule(r.rrule) match {
        case Left(err) => IO.pure(Left(err))
        case Right(validRRule) =>
          val tx = for {
            a <- Authz.forUser(p.userId, p.role, p.tenantId)
            recOpt <- CalendarRepo.findActiveRecord(id, p.tenantId)
            res <-
              if (!a.can(editA))
                MutationBoundary.deny[ApiError, Ok](p, "calendar.update", "calendar_event", Some(id), err = forbidden)
              else
                recOpt match {
                  case None => (Left(notFound): Out[Ok]).pure[ConnectionIO]
                  case Some(rec) =>
                    val isAllDay = r.allDay.getOrElse(r.startTime.isEmpty)
                    val effStart = if (isAllDay) None else r.startTime
                    val effEnd = if (isAllDay) None else r.endTime
                    val resolvedTz = reqTz.map(t => CalendarTimezone.validZone(t).getId).getOrElse(rec.timezone)
                    val rruleUpdateOpt: Option[Option[String]] =
                      if (r.clearRRule.contains(true)) Some(None)
                      else validRRule.map(Some(_))

                    val performMutation: ConnectionIO[Ok] = effScope match {
                      case "this" if rec.rrule.isDefined || rec.recurrenceMasterId.isDefined =>
                        if (rec.recurrenceMasterId.isDefined) {
                          CalendarRepo
                            .update(
                              id = rec.id,
                              tenantId = p.tenantId,
                              title = r.title.trim,
                              on = r.on,
                              category = r.category,
                              startTime = effStart,
                              endTime = effEnd,
                              timezone = Some(resolvedTz),
                              allDay = Some(isAllDay)
                            )
                            .map(n => Ok(n > 0))
                        } else {
                          resolveMasterAndOccurrence(rec, effOccurrenceAt, p.tenantId).flatMap {
                            case (master, Some(occInst)) =>
                              CalendarRepo
                                .upsertOverrideInstance(
                                  ownerId = p.userId,
                                  tenantId = p.tenantId,
                                  master = master,
                                  originalOccurrenceAt = occInst,
                                  title = r.title.trim,
                                  on = r.on,
                                  category = r.category,
                                  startTime = effStart,
                                  endTime = effEnd,
                                  timezone = resolvedTz,
                                  allDay = isAllDay
                                )
                                .as(Ok(true))
                            case _ => Ok(false).pure[ConnectionIO]
                          }
                        }

                      case "future" if rec.rrule.isDefined || rec.recurrenceMasterId.isDefined =>
                        resolveMasterAndOccurrence(rec, effOccurrenceAt, p.tenantId).flatMap {
                          case (master, Some(occInst)) =>
                            val masterZone = CalendarTimezone.validZone(master.timezone)
                            val masterFirstInst = master.startOn.map(ld =>
                              RRuleEngine.occurrenceInstantFor(ld, master.startTime, master.allDay, masterZone)._1
                            )
                            if (masterFirstInst.forall(!occInst.isAfter(_))) {
                              val nextRule = validRRule.orElse(master.rrule)
                              CalendarRepo
                                .update(
                                  id = master.id,
                                  tenantId = p.tenantId,
                                  title = r.title.trim,
                                  on = r.on,
                                  category = r.category,
                                  startTime = effStart,
                                  endTime = effEnd,
                                  timezone = Some(resolvedTz),
                                  allDay = Some(isAllDay),
                                  rruleOpt = Some(nextRule),
                                  exdatesOpt = r.exdates
                                )
                                .map(n => Ok(n > 0))
                            } else {
                              val masterRule = master.rrule.getOrElse("FREQ=WEEKLY")
                              val truncated =
                                RRuleEngine
                                  .truncateBefore(masterRule, occInst, master.allDay, masterZone)
                                  .getOrElse(masterRule)
                              val newSeriesRule = validRRule.orElse(master.rrule)
                              for {
                                _ <- CalendarRepo.truncateMasterAndCleanOverrides(
                                  master.id,
                                  p.tenantId,
                                  truncated,
                                  occInst
                                )
                                _ <- CalendarRepo.createNative(
                                  ownerId = p.userId,
                                  tenantId = p.tenantId,
                                  title = r.title.trim,
                                  on = r.on,
                                  category = r.category,
                                  propertyId = master.propertyId,
                                  source = master.source,
                                  sourceId = None,
                                  startTime = effStart,
                                  endTime = effEnd,
                                  timezone = Some(resolvedTz),
                                  allDay = Some(isAllDay),
                                  rrule = newSeriesRule,
                                  exdates = r.exdates.getOrElse(Nil)
                                )
                              } yield Ok(true)
                            }
                          case _ => Ok(false).pure[ConnectionIO]
                        }

                      case _ =>
                        val targetId = rec.recurrenceMasterId.getOrElse(rec.id)
                        CalendarRepo
                          .update(
                            id = targetId,
                            tenantId = p.tenantId,
                            title = r.title.trim,
                            on = r.on,
                            category = r.category,
                            startTime = effStart,
                            endTime = effEnd,
                            timezone = Some(resolvedTz),
                            allDay = Some(isAllDay),
                            rruleOpt = rruleUpdateOpt,
                            exdatesOpt = r.exdates
                          )
                          .map(n => Ok(n > 0))
                    }

                    DomainWriter
                      .writeForPrincipal(
                        p = p,
                        action = "calendar.update",
                        eventType = Events.Calendar.Updated
                      )(performMutation)(
                        subjectOf = _ => Subject("calendar_event", id),
                        payloadOf = _ =>
                          Json.obj(
                            "id" -> id.asJson,
                            "title" -> r.title.trim.asJson,
                            "on" -> r.on.toString.asJson,
                            "category" -> r.category.asJson,
                            "startTime" -> effStart.map(_.toString).asJson,
                            "endTime" -> effEnd.map(_.toString).asJson,
                            "timezone" -> resolvedTz.asJson,
                            "allDay" -> isAllDay.asJson,
                            "scope" -> effScope.asJson,
                            "occurrenceAt" -> effOccurrenceAt.asJson
                          )
                      )
                      .map(ok => Right(ok): Out[Ok])
                }
          } yield res
          tx.transact(xa)
      }
  }

  /** Accessible keyboard & pointer drag/resize rescheduling endpoint (`POST /api/calendar/events/{id}/reschedule`),
    * strictly audited via `DomainWriter` (`calendar.reschedule`).
    */
  def reschedule(xa: Transactor[IO], p: Principal, id: UUID, req: RescheduleReq): IO[Out[Ok]] = {
    val effScope = req.scope.map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("series")
    if (!SCOPES.contains(effScope))
      IO.pure(Left(badReq(s"scope must be one of ${SCOPES.mkString(", ")}")))
    else if (req.timeZone.exists(tz => !CalendarTimezone.isValidZoneId(tz)))
      IO.pure(Left(badReq("invalid IANA timezone")))
    else {
      CalendarRepo.findActiveRecord(id, p.tenantId).transact(xa).flatMap {
        case None =>
          Authz.forUser(p.userId, p.role, p.tenantId).transact(xa).flatMap { a =>
            if (!a.can(editA))
              MutationBoundary
                .deny[ApiError, Ok](p, "calendar.reschedule", "calendar_event", Some(id), err = forbidden)
                .transact(xa)
            else IO.pure(Left(notFound))
          }
        case Some(existing) =>
          val isAllDay = req.allDay.getOrElse(if (req.startTime.isDefined) false else existing.allDay)
          val nextStart = if (isAllDay) None else req.startTime.orElse(existing.startTime)
          val nextEnd = if (isAllDay) None else req.endTime.orElse(existing.endTime)
          val updReq = UpdateReq(
            title = existing.title,
            on = req.on,
            category = existing.category.getOrElse("manual"),
            startTime = nextStart,
            endTime = nextEnd,
            timezone = req.timeZone.orElse(Some(existing.timezone)),
            timeZone = req.timeZone.orElse(Some(existing.timezone)),
            allDay = Some(isAllDay),
            scope = Some(effScope),
            occurrenceAt = req.occurrenceAt
          )
          update(xa, p, id, updReq, Some(effScope), req.occurrenceAt)
      }
    }
  }

  def delete(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      scopeOpt: Option[String] = None,
      occurrenceAtOpt: Option[String] = None
  ): IO[Out[Ok]] = {
    val effScope = scopeOpt.map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("series")
    if (!SCOPES.contains(effScope)) IO.pure(Left(badReq(s"scope must be one of ${SCOPES.mkString(", ")}")))
    else {
      val tx = for {
        a <- Authz.forUser(p.userId, p.role, p.tenantId)
        recOpt <- CalendarRepo.findActiveRecord(id, p.tenantId)
        res <-
          if (!a.can(editA))
            MutationBoundary.deny[ApiError, Ok](p, "calendar.delete", "calendar_event", Some(id), err = forbidden)
          else
            recOpt match {
              case None => (Left(notFound): Out[Ok]).pure[ConnectionIO]
              case Some(rec) =>
                val performDelete: ConnectionIO[Ok] = effScope match {
                  case "this" if rec.rrule.isDefined || rec.recurrenceMasterId.isDefined =>
                    resolveMasterAndOccurrence(rec, occurrenceAtOpt, p.tenantId).flatMap {
                      case (master, Some(occInst)) =>
                        val exKey =
                          if (master.allDay) occInst.atZone(java.time.ZoneOffset.UTC).toLocalDate.toString
                          else occInst.toString
                        for {
                          _ <- CalendarRepo.appendExdate(master.id, p.tenantId, exKey)
                          _ <-
                            if (rec.recurrenceMasterId.isDefined) CalendarRepo.softDelete(rec.id, p.tenantId)
                            else
                              sql"""update calendar_event_refs
                                    set deleted_at = now(), updated_at = now()
                                    where tenant_id = ${p.tenantId}
                                      and recurrence_master_id = ${master.id}
                                      and original_occurrence_at = $occInst
                                      and deleted_at is null""".update.run
                        } yield Ok(true)
                      case _ => Ok(false).pure[ConnectionIO]
                    }

                  case "future" if rec.rrule.isDefined || rec.recurrenceMasterId.isDefined =>
                    resolveMasterAndOccurrence(rec, occurrenceAtOpt, p.tenantId).flatMap {
                      case (master, Some(occInst)) =>
                        val masterZone = CalendarTimezone.validZone(master.timezone)
                        val masterFirstInst = master.startOn.map(ld =>
                          RRuleEngine.occurrenceInstantFor(ld, master.startTime, master.allDay, masterZone)._1
                        )
                        if (masterFirstInst.forall(!occInst.isAfter(_))) {
                          CalendarRepo.softDeleteSeries(master.id, p.tenantId).map(n => Ok(n > 0))
                        } else {
                          val masterRule = master.rrule.getOrElse("FREQ=WEEKLY")
                          val truncated =
                            RRuleEngine
                              .truncateBefore(masterRule, occInst, master.allDay, masterZone)
                              .getOrElse(masterRule)
                          CalendarRepo
                            .truncateMasterAndCleanOverrides(master.id, p.tenantId, truncated, occInst)
                            .map(n => Ok(n > 0))
                        }
                      case _ => Ok(false).pure[ConnectionIO]
                    }

                  case _ =>
                    val masterId = rec.recurrenceMasterId.getOrElse(rec.id)
                    CalendarRepo.softDeleteSeries(masterId, p.tenantId).map(n => Ok(n > 0))
                }

                DomainWriter
                  .writeForPrincipal(
                    p = p,
                    action = "calendar.delete",
                    eventType = Events.Calendar.Deleted
                  )(performDelete)(
                    subjectOf = _ => Subject("calendar_event", id),
                    payloadOf = _ =>
                      Json.obj(
                        "id" -> id.asJson,
                        "scope" -> effScope.asJson,
                        "occurrenceAt" -> occurrenceAtOpt.asJson
                      )
                  )
                  .map(ok => Right(ok): Out[Ok])
            }
      } yield res
      tx.transact(xa)
    }
  }

  def feedUrl(xa: Transactor[IO], secret: String, p: Principal): IO[Out[FeedUrl]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .transact(xa)
      .flatMap { authz =>
        if (!authz.can(viewA)) IO.pure(Left(forbidden))
        else
          IO.realTimeInstant.map { now =>
            val token = CalendarFeed.tokenFor(p.tenantId, p.userId, secret, now.getEpochSecond)
            Right(FeedUrl(s"/api/calendar/feed/$token.ics"))
          }
      }

  def feed(xa: Transactor[IO], secret: String, token: String): IO[Either[StatusCode, (String, String)]] =
    IO.realTimeInstant.flatMap { now =>
      val raw = if (token.endsWith(".ics")) token.dropRight(4) else token
      CalendarFeed.parse(raw, secret, now.getEpochSecond) match {
        case None => IO.pure(Left(StatusCode.NotFound))
        case Some((tenantId, userId)) =>
          val today = LocalDate.now()
          val from = today.minusDays(30)
          val to = today.plusDays(180)
          val tx: ConnectionIO[Either[StatusCode, (List[CalendarEventRecord], List[CalEvent])]] =
            UserRepo.findById(userId).flatMap {
              case Some(u) if u.tenantId == tenantId && u.status == "active" =>
                Authz.forUser(u.id, u.role, tenantId).flatMap { authz =>
                  if (!authz.can(viewA))
                    (Left(StatusCode.NotFound): Either[StatusCode, (List[CalendarEventRecord], List[CalEvent])])
                      .pure[ConnectionIO]
                  else
                    for {
                      nativeRecs <- CalendarRepo.listFeedRecords(tenantId, from, to)
                      mergedAll <- CalendarRepo.merged(tenantId, from, to)
                    } yield Right((nativeRecs, mergedAll.filter(e => e.source == "task" || e.source == "maintenance")))
                }
              case _ =>
                (Left(StatusCode.NotFound): Either[StatusCode, (List[CalendarEventRecord], List[CalEvent])])
                  .pure[ConnectionIO]
            }
          tx.transact(xa).map {
            case Left(sc) => Left(sc)
            case Right((nativeRecs, overlays)) =>
              val nativeEntries = nativeRecs.collect {
                case r if r.startOn.isDefined =>
                  val uidOpt = r.recurrenceMasterId.map(mid => s"$mid@kanzen")
                  CalendarFeed.Entry(
                    id = r.id,
                    title = r.title,
                    startOn = r.startOn.get,
                    startTime = if (r.allDay) None else r.startTime,
                    endTime = if (r.allDay) None else r.endTime,
                    category = r.category.getOrElse("manual"),
                    timezone = if (r.allDay) None else Some(r.timezone),
                    allDay = r.allDay,
                    rrule = r.rrule,
                    exdates = r.exdates,
                    recurrenceId = r.originalOccurrenceAt,
                    uidOverride = uidOpt
                  )
              }
              val overlayEntries = overlays.collect {
                case c if c.startOn.isDefined =>
                  CalendarFeed.Entry(
                    id = c.id,
                    title = c.title,
                    startOn = c.startOn.get,
                    startTime = None,
                    endTime = None,
                    category = c.category,
                    allDay = true
                  )
              }
              Right(
                (
                  "text/calendar; charset=utf-8",
                  CalendarFeed.ics("Kanzen — Household Calendar", nativeEntries ++ overlayEntries, now)
                )
              )
          }
      }
    }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val recurrenceSpecEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "calendar" / "recurrence-spec")
    .errorOut(err)
    .out(jsonBody[RRuleEngine.RecurrenceSpec])
    .summary("Documented supported and unsupported RFC 5545 RRULE fields, leap-day, DST, and all-day semantics")

  val eventsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "calendar" / "events")
    .in(query[LocalDate]("from"))
    .in(query[LocalDate]("to"))
    .in(query[Option[String]]("category"))
    .errorOut(err)
    .out(jsonBody[List[EventView]])
    .summary("Merged calendar (native events + expanded RFC 5545 series + task & maintenance overlays)")

  val createEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "calendar" / "events")
    .in(jsonBody[CreateReq])
    .errorOut(err)
    .out(jsonBody[EventView])
    .summary("Create a calendar event (single or recurring RFC 5545 RRULE)")

  val updateEndpoint = sttp.tapir.endpoint.patch
    .securityIn(bearer)
    .in("api" / "calendar" / "events" / path[UUID]("id"))
    .in(query[Option[String]]("scope"))
    .in(query[Option[String]]("occurrenceAt"))
    .in(jsonBody[UpdateReq])
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Edit a calendar event or recurring series (scope = this | future | series)")

  val rescheduleEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "calendar" / "events" / path[UUID]("id") / "reschedule")
    .in(jsonBody[RescheduleReq])
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Keyboard/pointer drag or resize rescheduling (audited; supports this | future | series)")

  val deleteEndpoint = sttp.tapir.endpoint.delete
    .securityIn(bearer)
    .in("api" / "calendar" / "events" / path[UUID]("id"))
    .in(query[Option[String]]("scope"))
    .in(query[Option[String]]("occurrenceAt"))
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Delete a calendar event or recurring occurrence/future/series")

  val feedUrlEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "calendar" / "feed-url")
    .errorOut(err)
    .out(jsonBody[FeedUrl])
    .summary("Mint this subscriber's signed iCal feed path")

  val feedEndpoint = sttp.tapir.endpoint.get
    .in("api" / "calendar" / "feed" / path[String]("token"))
    .out(header[String](sttp.model.HeaderNames.ContentType))
    .out(stringBody)
    .errorOut(statusCode)
    .summary("Public read-only iCal subscription feed (with RRULE, EXDATE, RECURRENCE-ID, TZID, VALUE=DATE)")

  def serverEndpoints(a: Auth, xa: Transactor[IO], feedSecret: String): List[ServerEndpoint[Any, IO]] = List(
    recurrenceSpecEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => recurrenceSpec(xa, p)),
    eventsEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (from, to, cat) => events(xa, p, from, to, cat) }),
    createEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateReq) => create(xa, p, r)),
    updateEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, qScope, qOcc, r) => update(xa, p, id, r, qScope, qOcc) }),
    rescheduleEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => reschedule(xa, p, id, r) }),
    deleteEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, qScope, qOcc) => delete(xa, p, id, qScope, qOcc) }),
    feedUrlEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => feedUrl(xa, feedSecret, p))
  )

  def publicServerEndpoints(xa: Transactor[IO], feedSecret: String): List[ServerEndpoint[Any, IO]] =
    List(feedEndpoint.serverLogic(token => feed(xa, feedSecret, token)))

  val endpoints: List[AnyEndpoint] =
    List(
      recurrenceSpecEndpoint,
      eventsEndpoint,
      createEndpoint,
      updateEndpoint,
      rescheduleEndpoint,
      deleteEndpoint,
      feedUrlEndpoint,
      feedEndpoint
    )
}
