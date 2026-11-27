package com.kanzen.notify

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.mail.{EmailTransport, OutboundEmailRepo, StubEmailTransport}
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.syntax._

import java.time.{Instant, LocalTime, ZoneId, ZonedDateTime}
import java.time.format.DateTimeFormatter
import java.util.UUID
import scala.util.Try

final case class TenantNotificationPolicy(
    tenantId: UUID,
    allowedChannels: List[String],
    mandatoryEventTypes: List[String],
    urgentEventTypes: List[String],
    updatedBy: Option[UUID] = None,
    updatedAt: Option[Instant] = None
)

final case class UserNotificationPreferences(
    userId: UUID,
    tenantId: UUID,
    timeZone: String,
    quietHoursEnabled: Boolean,
    quietStartLocal: String,
    quietEndLocal: String,
    channelMatrix: Map[String, List[String]],
    updatedAt: Option[Instant] = None
)

final case class DeferredNotificationRow(
    id: UUID,
    tenantId: UUID,
    userId: UUID,
    channel: String,
    eventType: String,
    title: String,
    body: Option[String],
    entityType: Option[String],
    entityId: Option[UUID],
    payload: Json,
    dedupeKey: String,
    deliverAfter: Instant,
    status: String,
    attempts: Int,
    lastError: Option[String],
    createdAt: Instant,
    deliveredAt: Option[Instant]
)

final case class ReleaseSummary(
    processed: Int,
    delivered: Int,
    cancelledByPreference: Int,
    skippedRevokedDevice: Int,
    retried: Int,
    failed: Int
)

/** Issue #36 — Pure policy & IANA timezone/DST quiet-hours evaluator. */
object QuietHoursPolicy {
  val ValidChannels: Set[String] = Set("in_app", "email", "push")
  val DefaultAllowedChannels: List[String] = List("in_app", "email", "push")
  val DefaultMandatoryEvents: List[String] = List("security.alert", "defect.urgent", "offboarding.started")
  val DefaultUrgentEvents: List[String] = List("security.alert", "defect.urgent", "offboarding.started")

  private val hhmmFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

  def isValidZoneId(tz: String): Boolean =
    tz != null && tz.trim.nonEmpty && Try(ZoneId.of(tz.trim)).isSuccess

  def parseLocalTime(hhmm: String): Option[LocalTime] =
    if (hhmm == null) None
    else Try(LocalTime.parse(hhmm.trim, hhmmFormatter)).toOption

  def isValidLocalTime(hhmm: String): Boolean = parseLocalTime(hhmm).isDefined

  def matchesPattern(pattern: String, eventType: String): Boolean = {
    val p = pattern.trim
    if (p.isEmpty) false
    else if (p == "*") true
    else if (p.endsWith(".*")) {
      val prefix = p.dropRight(1) // keeps trailing '.'
      eventType.startsWith(prefix) || eventType == p.dropRight(2)
    } else p == eventType
  }

  def isMandatory(eventType: String, policy: TenantNotificationPolicy): Boolean =
    policy.mandatoryEventTypes.exists(pat => matchesPattern(pat, eventType))

  def isUrgent(eventType: String, payload: Json, policy: TenantNotificationPolicy): Boolean = {
    val byPolicy = policy.urgentEventTypes.exists(pat => matchesPattern(pat, eventType))
    val byPayload =
      payload.hcursor.downField("payload").get[Boolean]("urgent").getOrElse(false) ||
        payload.hcursor.get[Boolean]("urgent").getOrElse(false) ||
        payload.hcursor.downField("payload").get[String]("priority").toOption.contains("urgent")
    byPolicy || byPayload
  }

  /** Lookup the most specific matching entry in `channelMatrix` (exact -> longest prefix `foo.*` -> `*`). */
  def lookupMatrixOverride(matrix: Map[String, List[String]], eventType: String): Option[Set[String]] =
    matrix
      .get(eventType)
      .orElse {
        matrix
          .collect {
            case (pat, chans) if pat != "*" && pat.endsWith(".*") && matchesPattern(pat, eventType) =>
              (pat, chans)
          }
          .toList
          .sortBy { case (pat, _) => -pat.length }
          .headOption
          .map(_._2)
      }
      .orElse(matrix.get("*"))
      .map(_.toSet)

  /** Resolve effective delivery channels for `(eventType, subscribedChannels)` within administrator policy:
    *   - Intersects with `policy.allowedChannels`.
    *   - Applies user's `channelMatrix` override when present (otherwise defaults to `subscribedChannels`).
    *   - Enforces `policy.mandatoryEventTypes`: mandatory events cannot be silenced by user opt-out (preserving
    *     `in_app` and subscribed allowed channels).
    */
  def effectiveChannelsForEvent(
      eventType: String,
      subscribedChannels: Set[String],
      prefs: UserNotificationPreferences,
      policy: TenantNotificationPolicy
  ): Set[String] = {
    val allowed = policy.allowedChannels.toSet & ValidChannels
    if (allowed.isEmpty) Set.empty
    else {
      val userChosen = lookupMatrixOverride(prefs.channelMatrix, eventType).getOrElse(subscribedChannels)
      if (isMandatory(eventType, policy)) {
        val baseline = (subscribedChannels + "in_app") & allowed
        val combined = (userChosen & allowed) ++ baseline
        if (combined.nonEmpty) combined else allowed.take(1)
      } else {
        userChosen & allowed
      }
    }
  }

  /** If `now` falls inside the user's configured local quiet window in `prefs.timeZone`, returns `Some(deliverAfter)`
    * representing the exact UTC instant when the quiet window ends (handling overnight spans and IANA DST
    * spring-forward gaps / autumn-fallback overlaps). Returns `None` when quiet hours are disabled or `now` is outside
    * the window.
    */
  def quietWindowEnd(now: Instant, prefs: UserNotificationPreferences): Option[Instant] =
    if (!prefs.quietHoursEnabled) None
    else {
      for {
        zone <- Try(ZoneId.of(prefs.timeZone.trim)).toOption
        start <- parseLocalTime(prefs.quietStartLocal)
        end <- parseLocalTime(prefs.quietEndLocal)
        if start != end
        zdt = now.atZone(zone)
        localDate = zdt.toLocalDate
        localTime = zdt.toLocalTime
        endZdtOpt =
          if (start.isAfter(end)) {
            // Overnight window, e.g. 22:00 -> 07:00
            if (!localTime.isBefore(start)) Some(ZonedDateTime.of(localDate.plusDays(1), end, zone))
            else if (localTime.isBefore(end)) Some(ZonedDateTime.of(localDate, end, zone))
            else None
          } else {
            // Same-day window, e.g. 13:00 -> 15:00
            if (!localTime.isBefore(start) && localTime.isBefore(end))
              Some(ZonedDateTime.of(localDate, end, zone))
            else None
          }
        endZdt <- endZdtOpt
      } yield {
        val candidate = endZdt.toInstant
        if (candidate.isAfter(now)) candidate
        else endZdt.withLaterOffsetAtOverlap().toInstant
      }
    }
}

/** Issue #36 — Persistence for `tenant_notification_policies` and `user_notification_preferences`, strictly scoped to
  * `tenantId`.
  */
object NotificationPreferencesRepo {

  private def jsonStringList(j: Json): List[String] =
    j.asArray.map(_.flatMap(_.asString).toList).getOrElse(Nil)

  private def jsonChannelMatrix(j: Json): Map[String, List[String]] =
    j.asObject
      .map { obj =>
        obj.toMap.map { case (k, v) => k -> jsonStringList(v) }
      }
      .getOrElse(Map.empty)

  private def encodeMatrix(m: Map[String, List[String]]): Json =
    Json.fromFields(m.toList.sortBy(_._1).map { case (k, vs) =>
      k -> Json.fromValues(vs.distinct.map(Json.fromString))
    })

  def defaultPolicy(tenantId: UUID): TenantNotificationPolicy =
    TenantNotificationPolicy(
      tenantId = tenantId,
      allowedChannels = QuietHoursPolicy.DefaultAllowedChannels,
      mandatoryEventTypes = QuietHoursPolicy.DefaultMandatoryEvents,
      urgentEventTypes = QuietHoursPolicy.DefaultUrgentEvents
    )

  def defaultUserPreferences(tenantId: UUID, userId: UUID): UserNotificationPreferences =
    UserNotificationPreferences(
      userId = userId,
      tenantId = tenantId,
      timeZone = "Europe/London",
      quietHoursEnabled = false,
      quietStartLocal = "22:00",
      quietEndLocal = "07:00",
      channelMatrix = Map.empty
    )

  def getPolicy(tenantId: UUID): ConnectionIO[TenantNotificationPolicy] =
    sql"""select allowed_channels, mandatory_event_types, urgent_event_types, updated_by, updated_at
          from tenant_notification_policies
          where tenant_id = $tenantId"""
      .query[(Json, Json, Json, Option[UUID], Instant)]
      .option
      .map {
        case None => defaultPolicy(tenantId)
        case Some((allowedJ, mandatoryJ, urgentJ, updatedBy, updatedAt)) =>
          TenantNotificationPolicy(
            tenantId = tenantId,
            allowedChannels = jsonStringList(allowedJ),
            mandatoryEventTypes = jsonStringList(mandatoryJ),
            urgentEventTypes = jsonStringList(urgentJ),
            updatedBy = updatedBy,
            updatedAt = Some(updatedAt)
          )
      }

  def upsertPolicy(
      tenantId: UUID,
      allowedChannels: List[String],
      mandatoryEventTypes: List[String],
      urgentEventTypes: List[String],
      updatedBy: UUID
  ): ConnectionIO[TenantNotificationPolicy] = {
    val allowedJ = Json.fromValues(allowedChannels.distinct.map(Json.fromString))
    val mandatoryJ = Json.fromValues(mandatoryEventTypes.map(_.trim).filter(_.nonEmpty).distinct.map(Json.fromString))
    val urgentJ = Json.fromValues(urgentEventTypes.map(_.trim).filter(_.nonEmpty).distinct.map(Json.fromString))
    sql"""insert into tenant_notification_policies
            (tenant_id, allowed_channels, mandatory_event_types, urgent_event_types, updated_by, updated_at)
          values ($tenantId, $allowedJ, $mandatoryJ, $urgentJ, $updatedBy, now())
          on conflict (tenant_id) do update set
            allowed_channels = excluded.allowed_channels,
            mandatory_event_types = excluded.mandatory_event_types,
            urgent_event_types = excluded.urgent_event_types,
            updated_by = excluded.updated_by,
            updated_at = now()""".update.run *> getPolicy(tenantId)
  }

  def getUserPreferences(tenantId: UUID, userId: UUID): ConnectionIO[UserNotificationPreferences] =
    sql"""select time_zone, quiet_hours_enabled, quiet_start_local, quiet_end_local, channel_matrix, updated_at
          from user_notification_preferences
          where tenant_id = $tenantId and user_id = $userId"""
      .query[(String, Boolean, String, String, Json, Instant)]
      .option
      .map {
        case None => defaultUserPreferences(tenantId, userId)
        case Some((tz, qEnabled, qStart, qEnd, matrixJ, updatedAt)) =>
          UserNotificationPreferences(
            userId = userId,
            tenantId = tenantId,
            timeZone = tz,
            quietHoursEnabled = qEnabled,
            quietStartLocal = qStart,
            quietEndLocal = qEnd,
            channelMatrix = jsonChannelMatrix(matrixJ),
            updatedAt = Some(updatedAt)
          )
      }

  def upsertUserPreferences(
      tenantId: UUID,
      userId: UUID,
      timeZone: String,
      quietHoursEnabled: Boolean,
      quietStartLocal: String,
      quietEndLocal: String,
      channelMatrix: Map[String, List[String]]
  ): ConnectionIO[(UUID, UserNotificationPreferences)] = {
    val matrixJ = encodeMatrix(channelMatrix)
    for {
      rowId <- sql"""insert into user_notification_preferences
                       (tenant_id, user_id, time_zone, quiet_hours_enabled, quiet_start_local, quiet_end_local, channel_matrix, updated_at)
                     values ($tenantId, $userId, ${timeZone.trim}, $quietHoursEnabled, ${quietStartLocal.trim}, ${quietEndLocal.trim}, $matrixJ, now())
                     on conflict (tenant_id, user_id) do update set
                       time_zone = excluded.time_zone,
                       quiet_hours_enabled = excluded.quiet_hours_enabled,
                       quiet_start_local = excluded.quiet_start_local,
                       quiet_end_local = excluded.quiet_end_local,
                       channel_matrix = excluded.channel_matrix,
                       updated_at = now()
                     returning id"""
        .query[UUID]
        .unique
      prefs <- getUserPreferences(tenantId, userId)
    } yield (rowId, prefs)
  }
}

/** Issue #36 — Idempotent quiet-hours deferral queue (`deferred_notifications`) and post-window release worker.
  *
  * Guarantees:
  *   - `enqueueIdempotent` deduplicates on `(tenant_id, user_id, channel, dedupe_key)`.
  *   - `releaseDue` re-evaluates **current** tenant policy & user preferences at release time (cancelling items whose
  *     channel/event was disabled mid-queue, unless mandatory).
  *   - `releaseDue` checks active `device_tokens` at release time (skipping push deliveries when all devices were
  *     revoked mid-queue).
  *   - Transient transport errors increment `attempts` + persist `last_error` for bounded retry up to `maxAttempts`
  *     (`3`), after which the row transitions to `failed`.
  *   - Delivered rows transition atomically to `status = 'delivered'` and never deliver twice.
  */
object DeferredNotificationRepo {
  val MaxAttempts: Int = 3

  private val selectCols =
    fr"""select id, tenant_id, user_id, channel, event_type, title, body, entity_type, entity_id,
                payload, dedupe_key, deliver_after, status, attempts, last_error, created_at, delivered_at
         from deferred_notifications"""

  def enqueueIdempotent(
      tenantId: UUID,
      userId: UUID,
      channel: String,
      eventType: String,
      title: String,
      body: Option[String],
      entityType: Option[String],
      entityId: Option[UUID],
      payload: Json,
      dedupeKey: String,
      deliverAfter: Instant
  ): ConnectionIO[Int] =
    sql"""insert into deferred_notifications
            (tenant_id, user_id, channel, event_type, title, body, entity_type, entity_id, payload, dedupe_key, deliver_after, status)
          values
            ($tenantId, $userId, $channel, $eventType, $title, $body, $entityType, $entityId, $payload, $dedupeKey, $deliverAfter, 'queued')
          on conflict (tenant_id, user_id, channel, dedupe_key) do nothing""".update.run

  def listForUser(tenantId: UUID, userId: UUID, limit: Int = 50): ConnectionIO[List[DeferredNotificationRow]] =
    (selectCols ++ fr"where tenant_id = $tenantId and user_id = $userId order by created_at desc limit $limit")
      .query[DeferredNotificationRow]
      .to[List]

  def listDue(
      now: Instant,
      tenantIdOpt: Option[UUID] = None,
      limit: Int = 100
  ): ConnectionIO[List[DeferredNotificationRow]] = {
    val tenantFrag = tenantIdOpt.fold(Fragment.empty)(tid => fr"and tenant_id = $tid")
    (selectCols ++
      fr"where status = 'queued' and deliver_after <= $now" ++
      tenantFrag ++
      fr"order by deliver_after asc, created_at asc limit $limit")
      .query[DeferredNotificationRow]
      .to[List]
  }

  private def markStatus(
      id: UUID,
      tenantId: UUID,
      nextStatus: String,
      deliveredAt: Option[Instant] = None,
      lastError: Option[String] = None,
      incrementAttempts: Boolean = false
  ): ConnectionIO[Int] =
    if (incrementAttempts)
      sql"""update deferred_notifications
            set status = $nextStatus,
                attempts = attempts + 1,
                delivered_at = coalesce($deliveredAt, delivered_at),
                last_error = $lastError
            where id = $id and tenant_id = $tenantId and status = 'queued'""".update.run
    else
      sql"""update deferred_notifications
            set status = $nextStatus,
                delivered_at = coalesce($deliveredAt, delivered_at),
                last_error = $lastError
            where id = $id and tenant_id = $tenantId and status = 'queued'""".update.run

  private def upsertInAppOrPushNotification(
      row: DeferredNotificationRow,
      channelToAdd: String,
      pushSentProviderId: Option[String]
  ): ConnectionIO[UUID] = {
    val eventId = row.payload.hcursor.get[UUID]("eventId").toOption.getOrElse(row.id)
    val ownerId = row.payload.hcursor.get[UUID]("ownerId").toOption.getOrElse(row.userId)
    val chanArr = Json.arr(Json.fromString(channelToAdd))
    val pushSt = if (channelToAdd == "push") "sent" else "not_applicable"
    val pushedAtOpt: Option[Instant] = if (channelToAdd == "push") Some(Instant.now()) else None

    sql"""insert into notifications
            (tenant_id, user_id, owner_id, event_id, type, title, body, subject_type, subject_id, channels_sent, push_status, pushed_at, push_provider_id)
          values
            (${row.tenantId}, ${row.userId}, $ownerId, $eventId, ${row.eventType}, ${row.title}, ${row.body}, ${row.entityType}, ${row.entityId}, $chanArr, $pushSt, $pushedAtOpt, $pushSentProviderId)
          on conflict (event_id, user_id) do update set
            channels_sent = (
              select jsonb_agg(distinct elem)
              from jsonb_array_elements_text(notifications.channels_sent || excluded.channels_sent) as t(elem)
            ),
            push_status = case when $channelToAdd = 'push' then 'sent' else notifications.push_status end,
            pushed_at = coalesce(notifications.pushed_at, $pushedAtOpt),
            push_provider_id = coalesce($pushSentProviderId, notifications.push_provider_id)
          returning id"""
      .query[UUID]
      .unique
  }

  def releaseDue(
      xa: Transactor[IO],
      now: Instant,
      tenantIdOpt: Option[UUID] = None,
      limit: Int = 100,
      emailTransport: EmailTransport = StubEmailTransport,
      pushTransport: PushTransport = StubPushTransport
  ): IO[ReleaseSummary] =
    listDue(now, tenantIdOpt, limit).transact(xa).flatMap { rows =>
      rows
        .foldLeftM(ReleaseSummary(0, 0, 0, 0, 0, 0)) { (acc, row) =>
          releaseOne(xa, now, row, emailTransport, pushTransport).map {
            case "delivered" => acc.copy(processed = acc.processed + 1, delivered = acc.delivered + 1)
            case "cancelled_by_preference" =>
              acc.copy(processed = acc.processed + 1, cancelledByPreference = acc.cancelledByPreference + 1)
            case "skipped_revoked_device" =>
              acc.copy(processed = acc.processed + 1, skippedRevokedDevice = acc.skippedRevokedDevice + 1)
            case "retried" => acc.copy(processed = acc.processed + 1, retried = acc.retried + 1)
            case "failed" => acc.copy(processed = acc.processed + 1, failed = acc.failed + 1)
            case _ => acc
          }
        }
    }

  private def releaseOne(
      xa: Transactor[IO],
      now: Instant,
      row: DeferredNotificationRow,
      emailTransport: EmailTransport,
      pushTransport: PushTransport
  ): IO[String] = {
    val precheckTx
        : ConnectionIO[(Boolean, TenantNotificationPolicy, UserNotificationPreferences, List[Device], Option[String])] =
      for {
        stillQueued <-
          sql"select exists(select 1 from deferred_notifications where id = ${row.id} and tenant_id = ${row.tenantId} and status = 'queued')"
            .query[Boolean]
            .unique
        policy <- NotificationPreferencesRepo.getPolicy(row.tenantId)
        prefs <- NotificationPreferencesRepo.getUserPreferences(row.tenantId, row.userId)
        devices <-
          if (row.channel == "push") DeviceRepo.forUser(row.userId, row.tenantId)
          else List.empty[Device].pure[ConnectionIO]
        userEmail <-
          if (row.channel == "email")
            sql"select email from users where id = ${row.userId} and tenant_id = ${row.tenantId}".query[String].option
          else Option.empty[String].pure[ConnectionIO]
      } yield (stillQueued, policy, prefs, devices, userEmail)

    precheckTx.transact(xa).flatMap { case (stillQueued, policy, prefs, devices, userEmailOpt) =>
      if (!stillQueued) IO.pure("noop")
      else {
        val allowedNow = QuietHoursPolicy.effectiveChannelsForEvent(row.eventType, Set(row.channel), prefs, policy)
        if (!allowedNow.contains(row.channel)) {
          markStatus(row.id, row.tenantId, "cancelled_by_preference").transact(xa).as("cancelled_by_preference")
        } else if (row.channel == "push" && devices.isEmpty) {
          markStatus(row.id, row.tenantId, "skipped_revoked_device").transact(xa).as("skipped_revoked_device")
        } else {
          deliverChannel(xa, now, row, userEmailOpt, emailTransport, pushTransport)
        }
      }
    }
  }

  private def deliverChannel(
      xa: Transactor[IO],
      now: Instant,
      row: DeferredNotificationRow,
      userEmailOpt: Option[String],
      emailTransport: EmailTransport,
      pushTransport: PushTransport
  ): IO[String] =
    row.channel match {
      case "in_app" =>
        (upsertInAppOrPushNotification(row, "in_app", None) *>
          markStatus(row.id, row.tenantId, "delivered", deliveredAt = Some(now), incrementAttempts = true))
          .transact(xa)
          .as("delivered")

      case "email" =>
        userEmailOpt.map(_.trim).filter(_.nonEmpty) match {
          case None =>
            markStatus(
              row.id,
              row.tenantId,
              "failed",
              lastError = Some("recipient email missing"),
              incrementAttempts = true
            ).transact(xa).as("failed")
          case Some(toEmail) =>
            val eventId = row.payload.hcursor.get[UUID]("eventId").toOption.getOrElse(row.id)
            val idemKey = s"notif:$eventId:${row.userId}"
            val recordAndFetch = for {
              eid <- OutboundEmailRepo.recordIdempotent(
                Some(row.tenantId),
                toEmail,
                row.title,
                row.body.getOrElse(row.title),
                "notification",
                Some(idemKey)
              )
              emailRow <- sql"""select id, tenant_id, to_email, subject, body, kind, created_at,
                                       status, attempts, max_attempts, next_attempt_at, provider_message_id, idempotency_key, last_error
                                from outbound_emails where id = $eid"""
                .query[com.kanzen.mail.OutboundEmail]
                .unique
            } yield emailRow

            recordAndFetch.transact(xa).flatMap { emailRow =>
              if (emailRow.status == "sent") {
                markStatus(row.id, row.tenantId, "delivered", deliveredAt = Some(now), incrementAttempts = true)
                  .transact(xa)
                  .as("delivered")
              } else {
                emailTransport.deliverWithReceipt(emailRow).attempt.flatMap {
                  case Right(receiptOpt) =>
                    (OutboundEmailRepo.markDelivered(emailRow.id, receiptOpt) *>
                      markStatus(row.id, row.tenantId, "delivered", deliveredAt = Some(now), incrementAttempts = true))
                      .transact(xa)
                      .as("delivered")
                  case Left(err) =>
                    handleDeliveryFailure(xa, row, err, deadTokens = Nil)
                }
              }
            }
        }

      case "push" =>
        val pending = NotificationRepo.PushPending(
          id = row.id,
          userId = row.userId,
          title = row.title,
          body = row.body,
          tenantId = row.tenantId,
          pushStatus = "pending",
          pushAttempts = row.attempts,
          pushMaxAttempts = MaxAttempts
        )
        pushTransport.pushWithResult(pending).attempt.flatMap {
          case Right(res) =>
            val tx = for {
              _ <- res.unregisteredTokens.traverse_(tok => DeviceRepo.deactivateUnregistered(row.tenantId, tok))
              remaining <-
                if (res.unregisteredTokens.nonEmpty) DeviceRepo.forUser(row.userId, row.tenantId)
                else List(Device(row.id, "push", "ok", "")).pure[ConnectionIO]
              outcome <-
                if (res.unregisteredTokens.nonEmpty && remaining.isEmpty)
                  markStatus(row.id, row.tenantId, "skipped_revoked_device").as("skipped_revoked_device")
                else
                  (upsertInAppOrPushNotification(row, "push", res.providerId) *>
                    markStatus(row.id, row.tenantId, "delivered", deliveredAt = Some(now), incrementAttempts = true))
                    .as("delivered")
            } yield outcome
            tx.transact(xa)

          case Left(err) =>
            val deadTokens = err match {
              case PushTransportException(_, _, _, toks) => toks
              case _ => Nil
            }
            handleDeliveryFailure(xa, row, err, deadTokens)
        }

      case _ =>
        markStatus(
          row.id,
          row.tenantId,
          "failed",
          lastError = Some(s"unsupported channel ${row.channel}"),
          incrementAttempts = true
        )
          .transact(xa)
          .as("failed")
    }

  private def handleDeliveryFailure(
      xa: Transactor[IO],
      row: DeferredNotificationRow,
      err: Throwable,
      deadTokens: List[String]
  ): IO[String] = {
    val retryable = err match {
      case PushTransportException(_, _, r, _) => r
      case com.kanzen.mail.EmailTransportException(_, _, r) => r
      case _ => true
    }
    val msg = Option(err.getMessage).getOrElse(err.getClass.getSimpleName)
    val tx = for {
      _ <- deadTokens.traverse_(tok => DeviceRepo.deactivateUnregistered(row.tenantId, tok))
      remainingDevices <-
        if (row.channel == "push" && deadTokens.nonEmpty) DeviceRepo.forUser(row.userId, row.tenantId)
        else List(Device(row.id, "push", "ok", "")).pure[ConnectionIO]
      outcome <-
        if (row.channel == "push" && deadTokens.nonEmpty && remainingDevices.isEmpty) {
          markStatus(row.id, row.tenantId, "skipped_revoked_device", lastError = Some(msg)).as("skipped_revoked_device")
        } else {
          val nextAttempts = row.attempts + 1
          val exhausted = !retryable || nextAttempts >= MaxAttempts
          val nextSt = if (exhausted) "failed" else "queued"
          markStatus(row.id, row.tenantId, nextSt, lastError = Some(msg), incrementAttempts = true)
            .as(if (exhausted) "failed" else "retried")
        }
    } yield outcome
    tx.transact(xa)
  }
}

/** Background loop draining due `deferred_notifications` rows after user quiet hours end. */
object DeferredNotificationWorker {
  import scala.concurrent.duration._

  def run(
      xa: Transactor[IO],
      emailTransport: EmailTransport,
      pushTransport: PushTransport,
      every: FiniteDuration = 5.seconds
  ): IO[Unit] =
    (IO.realTimeInstant
      .flatMap(now =>
        DeferredNotificationRepo.releaseDue(
          xa = xa,
          now = now,
          emailTransport = emailTransport,
          pushTransport = pushTransport
        )
      )
      .attempt *> IO.sleep(every)).foreverM
}
