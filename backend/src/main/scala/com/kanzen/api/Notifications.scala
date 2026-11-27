package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.mail.OutboundEmailRepo
import com.kanzen.notify.{
  DeferredNotificationRepo,
  DeferredNotificationRow,
  Device,
  DeviceRepo,
  Notification,
  NotificationPreferencesRepo,
  NotificationRepo,
  QuietHoursPolicy,
  ReleaseSummary,
  Subscription,
  SubscriptionRepo,
  TenantNotificationPolicy,
  UserNotificationPreferences
}
import doobie.ConnectionIO
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.time.Instant
import java.util.UUID

/** F34 / Issues #15 & #36 — User notification centre, subscription preferences, tenant policy & timezone quiet-hours
  * configuration, deferred delivery queue inspection/release, safe push-device lifecycle, and Principal-only DLQ
  * inspection & replay.
  */
object Notifications {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  val SupportedEventCatalog: List[String] = List(
    "task.assigned",
    "task.completed",
    "list.item_proposed",
    "product.low",
    "product.out_of_stock",
    "replenishment.suggested",
    "bill.variance_flagged",
    "document.uploaded",
    "calendar_event.created",
    "security.alert",
    "defect.urgent",
    "offboarding.started"
  )

  final case class NotificationView(
      id: UUID,
      `type`: String,
      title: String,
      body: Option[String],
      subjectType: Option[String],
      subjectId: Option[UUID],
      channels: List[String],
      read: Boolean,
      createdAt: String
  )
  final case class Inbox(unread: Long, items: List[NotificationView])
  final case class SubscriptionView(id: UUID, eventTypePattern: String, channels: List[String])
  final case class CreateSubReq(eventTypePattern: String, channels: List[String])
  final case class DeviceReq(platform: String, token: String, previousToken: Option[String] = None)
  final case class DeviceView(id: UUID, platform: String, token: String, lastSeenAt: String)
  final case class Ok(ok: Boolean)

  final case class DlqItem(
      id: UUID,
      channel: String,
      recipient: String,
      title: String,
      attempts: Int,
      lastError: Option[String],
      createdAt: String
  )
  final case class DlqOverview(
      emails: List[DlqItem],
      pushes: List[DlqItem],
      totalCount: Int
  )
  final case class ReplayDlqReq(channel: Option[String] = None, ids: Option[List[UUID]] = None)
  final case class ReplayDlqResult(replayedEmails: Int, replayedPushes: Int)

  // ── Issue #36: Preferences, Policy & Deferred Queue DTOs ───────────────────
  final case class TenantPolicyView(
      allowedChannels: List[String],
      mandatoryEventTypes: List[String],
      urgentEventTypes: List[String],
      updatedBy: Option[UUID],
      updatedAt: Option[Instant]
  )

  final case class UpdatePolicyReq(
      allowedChannels: List[String],
      mandatoryEventTypes: List[String],
      urgentEventTypes: List[String]
  )

  final case class UserPreferencesView(
      timeZone: String,
      quietHoursEnabled: Boolean,
      quietStartLocal: String,
      quietEndLocal: String,
      channelMatrix: Map[String, List[String]],
      updatedAt: Option[Instant]
  )

  final case class UpdatePreferencesReq(
      timeZone: String,
      quietHoursEnabled: Boolean,
      quietStartLocal: String,
      quietEndLocal: String,
      channelMatrix: Map[String, List[String]] = Map.empty
  )

  final case class DeferredNotificationView(
      id: UUID,
      channel: String,
      eventType: String,
      title: String,
      deliverAfter: Instant,
      status: String,
      attempts: Int,
      lastError: Option[String],
      createdAt: Instant,
      deliveredAt: Option[Instant]
  )

  final case class PreferencesBundleView(
      preferences: UserPreferencesView,
      policy: TenantPolicyView,
      deferred: List[DeferredNotificationView],
      supportedEventTypes: List[String] = SupportedEventCatalog
  )

  final case class ReleaseDeferredReq(asOf: Option[Instant] = None)

  private def chans(j: Json): List[String] = j.asArray.map(_.flatMap(_.asString).toList).getOrElse(Nil)
  private def nv(n: Notification): NotificationView =
    NotificationView(
      n.id,
      n.`type`,
      n.title,
      n.body,
      n.subjectType,
      n.subjectId,
      chans(n.channelsSent),
      n.readAt.isDefined,
      n.createdAt
    )
  private def sv(s: Subscription): SubscriptionView = SubscriptionView(s.id, s.pattern, chans(s.channels))
  private def dv(d: Device): DeviceView = DeviceView(d.id, d.platform, d.token, d.lastSeenAt)

  private def policyView(p: TenantNotificationPolicy): TenantPolicyView =
    TenantPolicyView(p.allowedChannels, p.mandatoryEventTypes, p.urgentEventTypes, p.updatedBy, p.updatedAt)

  private def prefsView(u: UserNotificationPreferences): UserPreferencesView =
    UserPreferencesView(
      u.timeZone,
      u.quietHoursEnabled,
      u.quietStartLocal,
      u.quietEndLocal,
      u.channelMatrix,
      u.updatedAt
    )

  private def deferredView(d: DeferredNotificationRow): DeferredNotificationView =
    DeferredNotificationView(
      d.id,
      d.channel,
      d.eventType,
      d.title,
      d.deliverAfter,
      d.status,
      d.attempts,
      d.lastError,
      d.createdAt,
      d.deliveredAt
    )

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to notifications"))
  private val principalOnly: (StatusCode, ApiError) =
    (
      StatusCode.Forbidden,
      ApiError(403, "forbidden", "Principal access required for administrative notification operations")
    )
  private val notFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such notification or device."))
  private val tokenConflict: (StatusCode, ApiError) =
    (StatusCode.Conflict, ApiError(409, "conflict", "Push token is already registered to another active user."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private val PLATFORMS = Set("apns", "fcm", "webpush")
  private val DLQ_CHANNELS = Set("email", "push")

  private def authed[A](p: Principal, q: ConnectionIO[A]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(a =>
        if (a.can(Actions.byKey("notification:manage"))) q.map(Right(_): Out[A])
        else (Left(forbidden): Out[A]).pure[ConnectionIO]
      )

  private def authedWrite[A](
      p: Principal,
      auditAction: String,
      targetType: String,
      targetId: Option[UUID] = None,
      deniedDetail: Json = Json.obj()
  )(q: ConnectionIO[Out[A]]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(a =>
        if (a.can(Actions.byKey("notification:manage"))) q
        else MutationBoundary.deny(p, auditAction, targetType, targetId, deniedDetail, forbidden)
      )

  def inbox(xa: Transactor[IO], p: Principal): IO[Out[Inbox]] =
    authed(
      p,
      (NotificationRepo.unreadCount(p.userId, p.tenantId), NotificationRepo.forUser(p.userId, p.tenantId))
        .mapN((u, ns) => Inbox(u, ns.map(nv)))
    ).transact(xa)

  def markRead(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[Ok]] =
    authedWrite(p, "notification.mark_read", "notification", Some(id))(
      MutationBoundary
        .auditedResult(p, "notification.mark_read", "notification")(
          NotificationRepo.markRead(p.userId, id, p.tenantId).map(n => Ok(n > 0))
        )(
          targetIdOf = _ => Some(id),
          detailOf = ok => Json.obj("updated" -> ok.ok.asJson)
        )
        .map(Right(_): Out[Ok])
    ).transact(xa)

  def subscriptions(xa: Transactor[IO], p: Principal): IO[Out[List[SubscriptionView]]] =
    authed(p, SubscriptionRepo.forUser(p.userId, p.tenantId).map(_.map(sv))).transact(xa)

  def createSub(xa: Transactor[IO], p: Principal, r: CreateSubReq): IO[Out[SubscriptionView]] =
    if (r.eventTypePattern.isEmpty) IO.pure(Left(badReq("eventTypePattern required")))
    else
      authedWrite(
        p,
        "notification.subscription.create",
        "notification_subscription",
        deniedDetail = Json.obj("eventTypePattern" -> r.eventTypePattern.asJson)
      ) {
        val channels = Json.fromValues(r.channels.map(Json.fromString))
        MutationBoundary
          .auditedResult(p, "notification.subscription.create", "notification_subscription")(
            SubscriptionRepo
              .create(p.userId, p.userId, r.eventTypePattern, channels, p.tenantId)
              .map(id => SubscriptionView(id, r.eventTypePattern, r.channels))
          )(
            targetIdOf = v => Some(v.id),
            detailOf = v => Json.obj("eventTypePattern" -> v.eventTypePattern.asJson, "channels" -> v.channels.asJson)
          )
          .map(Right(_): Out[SubscriptionView])
      }.transact(xa)

  def deleteSub(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[Ok]] =
    authedWrite(p, "notification.subscription.delete", "notification_subscription", Some(id))(
      SubscriptionRepo.delete(p.userId, id, p.tenantId).flatMap {
        case 0 => (Left(notFound): Out[Ok]).pure[ConnectionIO]
        case _ =>
          MutationBoundary
            .audited(p, "notification.subscription.delete", "notification_subscription", Some(id))(
              Ok(true).pure[ConnectionIO]
            )
            .map(Right(_): Out[Ok])
      }
    ).transact(xa)

  // ── Issue #36: User Preferences, Tenant Policy & Deferred Release ──────────

  def getPreferences(xa: Transactor[IO], p: Principal): IO[Out[PreferencesBundleView]] =
    authed(
      p,
      for {
        prefs <- NotificationPreferencesRepo.getUserPreferences(p.tenantId, p.userId)
        policy <- NotificationPreferencesRepo.getPolicy(p.tenantId)
        deferred <- DeferredNotificationRepo.listForUser(p.tenantId, p.userId, limit = 50)
      } yield PreferencesBundleView(
        preferences = prefsView(prefs),
        policy = policyView(policy),
        deferred = deferred.map(deferredView)
      )
    ).transact(xa)

  def updatePreferences(xa: Transactor[IO], p: Principal, req: UpdatePreferencesReq): IO[Out[PreferencesBundleView]] = {
    val invalidChannels = req.channelMatrix.values.flatten.filterNot(QuietHoursPolicy.ValidChannels.contains).toSet
    if (!QuietHoursPolicy.isValidZoneId(req.timeZone))
      IO.pure(Left(badReq("timeZone must be a valid IANA ZoneId (e.g. Europe/London)")))
    else if (
      !QuietHoursPolicy.isValidLocalTime(req.quietStartLocal) || !QuietHoursPolicy.isValidLocalTime(req.quietEndLocal)
    )
      IO.pure(Left(badReq("quietStartLocal and quietEndLocal must be HH:mm")))
    else if (invalidChannels.nonEmpty)
      IO.pure(Left(badReq(s"unsupported channels: ${invalidChannels.toList.sorted.mkString(", ")}")))
    else {
      val detail = Json.obj(
        "timeZone" -> req.timeZone.trim.asJson,
        "quietHoursEnabled" -> req.quietHoursEnabled.asJson,
        "quietStartLocal" -> req.quietStartLocal.trim.asJson,
        "quietEndLocal" -> req.quietEndLocal.trim.asJson,
        "channelMatrix" -> req.channelMatrix.asJson
      )
      authedWrite(p, "notification.preferences.update", "user_notification_preferences", deniedDetail = detail) {
        NotificationPreferencesRepo.getPolicy(p.tenantId).flatMap { policy =>
          val allowedSet = policy.allowedChannels.toSet
          val disallowedRequested = req.channelMatrix.values.flatten.filterNot(allowedSet.contains).toSet
          val silencedMandatory = req.channelMatrix.keys.filter { k =>
            policy.mandatoryEventTypes.exists(m => QuietHoursPolicy.matchesPattern(m, k) || k == m) &&
            req.channelMatrix.getOrElse(k, Nil).intersect(policy.allowedChannels).isEmpty
          }.toList

          if (disallowedRequested.nonEmpty)
            (Left(
              badReq(
                s"channel(s) disabled by administrator policy: ${disallowedRequested.toList.sorted.mkString(", ")}"
              )
            ): Out[PreferencesBundleView]).pure[ConnectionIO]
          else if (silencedMandatory.nonEmpty)
            (Left(
              badReq(
                s"cannot disable mandatory event type(s): ${silencedMandatory.sorted.mkString(", ")}"
              )
            ): Out[PreferencesBundleView]).pure[ConnectionIO]
          else
            MutationBoundary
              .auditedResult(p, "notification.preferences.update", "user_notification_preferences")(
                for {
                  saved <- NotificationPreferencesRepo.upsertUserPreferences(
                    p.tenantId,
                    p.userId,
                    req.timeZone.trim,
                    req.quietHoursEnabled,
                    req.quietStartLocal.trim,
                    req.quietEndLocal.trim,
                    req.channelMatrix
                  )
                  deferred <- DeferredNotificationRepo.listForUser(p.tenantId, p.userId, limit = 50)
                } yield (
                  saved._1,
                  PreferencesBundleView(prefsView(saved._2), policyView(policy), deferred.map(deferredView))
                )
              )(
                targetIdOf = res => Some(res._1),
                detailOf = _ => detail
              )
              .map(res => Right(res._2): Out[PreferencesBundleView])
        }
      }.transact(xa)
    }
  }

  def getPolicy(xa: Transactor[IO], p: Principal): IO[Out[TenantPolicyView]] =
    authed(p, NotificationPreferencesRepo.getPolicy(p.tenantId).map(policyView)).transact(xa)

  def updatePolicy(xa: Transactor[IO], p: Principal, req: UpdatePolicyReq): IO[Out[TenantPolicyView]] = {
    val cleanAllowed = req.allowedChannels.map(_.trim).filter(_.nonEmpty).distinct
    val unknown = cleanAllowed.filterNot(QuietHoursPolicy.ValidChannels.contains)
    val detail = Json.obj(
      "allowedChannels" -> cleanAllowed.asJson,
      "mandatoryEventTypes" -> req.mandatoryEventTypes.asJson,
      "urgentEventTypes" -> req.urgentEventTypes.asJson
    )
    if (cleanAllowed.isEmpty || unknown.nonEmpty)
      IO.pure(Left(badReq("allowedChannels must be a non-empty subset of in_app, email, push")))
    else if (p.role != "principal")
      MutationBoundary
        .deny[ApiError, TenantPolicyView](
          p,
          "notification.policy.update",
          "tenant_notification_policy",
          Some(p.tenantId),
          detail,
          principalOnly
        )
        .transact(xa)
    else
      MutationBoundary
        .audited(p, "notification.policy.update", "tenant_notification_policy", Some(p.tenantId), detail)(
          NotificationPreferencesRepo
            .upsertPolicy(p.tenantId, cleanAllowed, req.mandatoryEventTypes, req.urgentEventTypes, p.userId)
            .map(policyView)
        )
        .map(Right(_): Out[TenantPolicyView])
        .transact(xa)
  }

  def releaseDeferred(xa: Transactor[IO], p: Principal, req: ReleaseDeferredReq): IO[Out[ReleaseSummary]] =
    Authz.forUser(p.userId, p.role, p.tenantId).transact(xa).flatMap { authz =>
      if (!authz.can(Actions.byKey("notification:manage")))
        MutationBoundary
          .deny[ApiError, ReleaseSummary](
            p,
            "notification.deferred.release",
            "deferred_notifications",
            err = forbidden
          )
          .transact(xa)
      else
        for {
          now <- req.asOf.fold(IO.realTimeInstant)(IO.pure)
          summary <- DeferredNotificationRepo.releaseDue(xa, now, Some(p.tenantId))
          _ <- MutationBoundary
            .audited(
              p,
              "notification.deferred.release",
              "deferred_notifications",
              None,
              Json.obj(
                "asOf" -> now.toString.asJson,
                "processed" -> summary.processed.asJson,
                "delivered" -> summary.delivered.asJson,
                "cancelledByPreference" -> summary.cancelledByPreference.asJson,
                "skippedRevokedDevice" -> summary.skippedRevokedDevice.asJson
              )
            )(().pure[ConnectionIO])
            .transact(xa)
        } yield Right(summary): Out[ReleaseSummary]
    }

  // ── Push Device Lifecycle & DLQ ────────────────────────────────────────────

  def registerDevice(xa: Transactor[IO], p: Principal, r: DeviceReq): IO[Out[DeviceView]] =
    if (!PLATFORMS.contains(r.platform)) IO.pure(Left(badReq(s"platform must be one of ${PLATFORMS.mkString(", ")}")))
    else if (r.token.trim.isEmpty) IO.pure(Left(badReq("token must not be empty")))
    else {
      val cleanToken = r.token.trim
      val detail = Json.obj(
        "platform" -> r.platform.asJson,
        "token" -> cleanToken.asJson,
        "rotated" -> r.previousToken.isDefined.asJson
      )
      authedWrite(p, "notification.device.register", "device_token", deniedDetail = detail)(
        DeviceRepo.registerOrRotate(p.userId, r.platform, cleanToken, r.previousToken, p.tenantId).flatMap {
          case Left(_) =>
            MutationBoundary.deny[ApiError, DeviceView](
              p,
              "notification.device.register",
              "device_token",
              None,
              detail,
              tokenConflict
            )
          case Right(_) =>
            DeviceRepo.forUser(p.userId, p.tenantId).flatMap { ds =>
              ds.find(_.token == cleanToken) match {
                case None => (Left(notFound): Out[DeviceView]).pure[ConnectionIO]
                case Some(d) =>
                  MutationBoundary
                    .audited(p, "notification.device.register", "device_token", Some(d.id), detail)(
                      dv(d).pure[ConnectionIO]
                    )
                    .map(Right(_): Out[DeviceView])
              }
            }
        }
      ).transact(xa)
    }

  def revokeDevice(xa: Transactor[IO], p: Principal, token: String): IO[Out[Ok]] = {
    val cleanToken = token.trim
    val detail = Json.obj("token" -> cleanToken.asJson)
    if (cleanToken.isEmpty) IO.pure(Left(badReq("token required")))
    else
      authedWrite(p, "notification.device.revoke", "device_token", deniedDetail = detail)(
        DeviceRepo.revoke(p.userId, cleanToken, p.tenantId).flatMap {
          case 0 => (Left(notFound): Out[Ok]).pure[ConnectionIO]
          case _ =>
            MutationBoundary
              .audited(p, "notification.device.revoke", "device_token", None, detail)(
                Ok(true).pure[ConnectionIO]
              )
              .map(Right(_): Out[Ok])
        }
      ).transact(xa)
  }

  def dlq(xa: Transactor[IO], p: Principal): IO[Out[DlqOverview]] =
    if (p.role != "principal") IO.pure(Left(principalOnly))
    else
      (for {
        emails <- OutboundEmailRepo.deadLetters(p.tenantId)
        pushes <- NotificationRepo.deadLetters(p.tenantId)
      } yield {
        val emailItems =
          emails.map(e => DlqItem(e.id, "email", e.toEmail, e.subject, e.attempts, e.lastError, e.createdAt.toString))
        val pushItems =
          pushes.map(n => DlqItem(n.id, "push", n.userEmail, n.title, n.attempts, n.lastError, n.createdAt))
        Right(DlqOverview(emailItems, pushItems, emailItems.size + pushItems.size)): Out[DlqOverview]
      }).transact(xa)

  def replayDlq(xa: Transactor[IO], p: Principal, req: ReplayDlqReq): IO[Out[ReplayDlqResult]] =
    if (req.channel.exists(c => !DLQ_CHANNELS.contains(c)))
      IO.pure(Left(badReq("channel must be 'email' or 'push' when specified")))
    else if (p.role != "principal")
      MutationBoundary
        .deny[ApiError, ReplayDlqResult](
          p,
          "notification.dlq.replay",
          "delivery_dlq",
          detail = Json.obj("channel" -> req.channel.asJson),
          err = principalOnly
        )
        .transact(xa)
    else {
      val doEmail = req.channel.forall(_ == "email")
      val doPush = req.channel.forall(_ == "push")
      MutationBoundary
        .auditedResult(p, "notification.dlq.replay", "delivery_dlq")(
          for {
            re <- if (doEmail) OutboundEmailRepo.replayDeadLetters(p.tenantId, req.ids) else 0.pure[ConnectionIO]
            rp <- if (doPush) NotificationRepo.replayDeadLetters(p.tenantId, req.ids) else 0.pure[ConnectionIO]
          } yield ReplayDlqResult(re, rp)
        )(
          targetIdOf = _ => None,
          detailOf = r =>
            Json.obj(
              "channel" -> req.channel.asJson,
              "replayedEmails" -> r.replayedEmails.asJson,
              "replayedPushes" -> r.replayedPushes.asJson
            )
        )
        .map(Right(_): Out[ReplayDlqResult])
        .transact(xa)
    }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val inboxEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "notifications")
    .errorOut(err)
    .out(jsonBody[Inbox])
    .summary("My notifications + unread count")
  val readEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "notifications" / path[UUID]("id") / "read")
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Mark a notification read")
  val getPreferencesEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "notifications" / "preferences")
    .errorOut(err)
    .out(jsonBody[PreferencesBundleView])
    .summary("Get user notification preferences, quiet hours, tenant policy & deferred queue")
  val updatePreferencesEndpoint = sttp.tapir.endpoint.put
    .securityIn(bearer)
    .in("api" / "notifications" / "preferences")
    .in(jsonBody[UpdatePreferencesReq])
    .errorOut(err)
    .out(jsonBody[PreferencesBundleView])
    .summary("Update user per-channel/per-event preferences and timezone quiet hours (audited)")
  val getPolicyEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "notifications" / "policy")
    .errorOut(err)
    .out(jsonBody[TenantPolicyView])
    .summary("Get tenant notification policy (allowed channels, mandatory & urgent event types)")
  val updatePolicyEndpoint = sttp.tapir.endpoint.put
    .securityIn(bearer)
    .in("api" / "notifications" / "policy")
    .in(jsonBody[UpdatePolicyReq])
    .errorOut(err)
    .out(jsonBody[TenantPolicyView])
    .summary("Update tenant notification policy (Principal-only, audited)")
  val releaseDeferredEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "notifications" / "deferred" / "release")
    .in(jsonBody[ReleaseDeferredReq])
    .errorOut(err)
    .out(jsonBody[ReleaseSummary])
    .summary("Release due deferred quiet-hours notifications in this tenant (audited)")
  val dlqEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "notifications" / "dlq")
    .errorOut(err)
    .out(jsonBody[DlqOverview])
    .summary("Inspect dead-lettered outbound email and push deliveries (Principal-only)")
  val replayDlqEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "notifications" / "dlq" / "replay")
    .in(jsonBody[ReplayDlqReq])
    .errorOut(err)
    .out(jsonBody[ReplayDlqResult])
    .summary("Replay dead-lettered email/push deliveries (Principal-only, audited)")
  val subsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "notification-subscriptions")
    .errorOut(err)
    .out(jsonBody[List[SubscriptionView]])
    .summary("My subscriptions")
  val createSubEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "notification-subscriptions")
    .in(jsonBody[CreateSubReq])
    .errorOut(err)
    .out(jsonBody[SubscriptionView])
    .summary("Subscribe to an event type")
  val deleteSubEndpoint = sttp.tapir.endpoint.delete
    .securityIn(bearer)
    .in("api" / "notification-subscriptions" / path[UUID]("id"))
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Unsubscribe")
  val deviceEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "devices")
    .in(jsonBody[DeviceReq])
    .errorOut(err)
    .out(jsonBody[DeviceView])
    .summary("Register or rotate a push device (APNs/FCM/webpush)")
  val revokeDeviceEndpoint = sttp.tapir.endpoint.delete
    .securityIn(bearer)
    .in("api" / "notifications" / "devices" / path[String]("token"))
    .errorOut(err)
    .out(jsonBody[Ok])
    .summary("Revoke a registered push device token")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    inboxEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => inbox(xa, p)),
    readEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => markRead(xa, p, id)),
    getPreferencesEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => getPreferences(xa, p)),
    updatePreferencesEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: UpdatePreferencesReq) => updatePreferences(xa, p, r)),
    getPolicyEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => getPolicy(xa, p)),
    updatePolicyEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: UpdatePolicyReq) => updatePolicy(xa, p, r)),
    releaseDeferredEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: ReleaseDeferredReq) => releaseDeferred(xa, p, r)),
    dlqEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => dlq(xa, p)),
    replayDlqEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: ReplayDlqReq) => replayDlq(xa, p, r)),
    subsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => subscriptions(xa, p)),
    createSubEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateSubReq) => createSub(xa, p, r)),
    deleteSubEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => deleteSub(xa, p, id)),
    deviceEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: DeviceReq) => registerDevice(xa, p, r)),
    revokeDeviceEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (token: String) => revokeDevice(xa, p, token))
  )

  val endpoints: List[AnyEndpoint] =
    List(
      inboxEndpoint,
      readEndpoint,
      getPreferencesEndpoint,
      updatePreferencesEndpoint,
      getPolicyEndpoint,
      updatePolicyEndpoint,
      releaseDeferredEndpoint,
      dlqEndpoint,
      replayDlqEndpoint,
      subsEndpoint,
      createSubEndpoint,
      deleteSubEndpoint,
      deviceEndpoint,
      revokeDeviceEndpoint
    )
}
