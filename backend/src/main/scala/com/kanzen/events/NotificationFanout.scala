package com.kanzen.events

import cats.syntax.all._
import com.kanzen.auth.Principal
import com.kanzen.authz.{Authorizer, Authz}
import com.kanzen.docs.{Document, DocumentRepo}
import com.kanzen.mail.OutboundEmailRepo
import com.kanzen.notify.{
  DeferredNotificationRepo,
  NotificationPreferencesRepo,
  NotificationRepo,
  QuietHoursPolicy,
  Subscription,
  SubscriptionRepo,
  TenantNotificationPolicy
}
import doobie.ConnectionIO
import doobie.free.{connection => conn}
import doobie.implicits._
import doobie.postgres.implicits._
import io.circe.Json
import io.circe.syntax._

import java.time.Instant
import java.util.UUID

/** F34 / Issues #20 & #36 — fans a domain event out to notifications (`in_app`, `email`, `push`) for every matching
  * subscription **in the same tenant**, **honouring F02, document visibility (`hr_private` / `principal_private` /
  * `private`), tenant administrator channel/mandatory-event policies, and user IANA-timezone quiet hours** (deferring
  * non-urgent deliveries during quiet hours into `deferred_notifications` while allowing urgent events to bypass
  * immediately).
  */
object NotificationFanout extends Consumer {
  val name = "NotificationFanout"

  /** The F02 resource a recipient must be able to read to be told about this event. `None` ⇒ a platform event with no
    * subject gate (everyone subscribed in the tenant may receive it).
    */
  private def gateResource(eventType: String): Option[String] =
    eventType.takeWhile(_ != '.') match {
      case "bill" | "expense" | "reconciliation" | "ledger" | "payment" | "bank" =>
        Some("bill") // finance family — Staff have none
      case "asset" => Some("asset")
      case "product" | "replenishment" => Some("product")
      case "list" => Some("list")
      case "task" => Some("task")
      case "document" => Some("document")
      case "person" | "leave" | "offboarding" => Some("person")
      case _ => None
    }

  private def title(eventType: String): String = eventType match {
    case "task.completed" => "Task completed"
    case "task.assigned" => "Task assigned to you"
    case "task.comment.added" => "New comment on a task"
    case "product.out_of_stock" => "A product has run out"
    case "product.low" | "product.low_stock" => "A product is running low"
    case "replenishment.suggested" => "Replenishment suggestion ready for review"
    case "list.item_proposed" => "Purchase request awaiting review"
    case "bill.variance_flagged" => "A bill is outside its expected range"
    case "document.uploaded" => "Document uploaded"
    case "security.alert" => "Security alert"
    case "defect.urgent" => "Urgent property defect"
    case other => other
  }

  def handle(evt: EventRepo.OutboxRow): ConnectionIO[Unit] =
    conn.delay(Instant.now()).flatMap(now => handleAt(evt, now))

  /** Deterministic clock entrypoint for timezone/DST quiet-hours integration tests as well as live relay delivery. */
  def handleAt(evt: EventRepo.OutboxRow, now: Instant): ConnectionIO[Unit] = {
    val c = evt.payload.hcursor
    val ownerId = c.get[UUID]("owner_id").toOption
    val subjType = c.downField("subject").get[String]("type").toOption
    val subjId = c.downField("subject").get[UUID]("id").toOption
    val payloadVisibility =
      c.downField("payload")
        .get[String]("visibility")
        .toOption
        .orElse(c.get[String]("visibility").toOption)
    val gate = gateResource(evt.eventType)

    ownerId match {
      case None => ().pure[ConnectionIO]
      case Some(owner) =>
        for {
          subs <- SubscriptionRepo.matching(evt.eventType, evt.tenantId)
          policy <-
            if (subs.nonEmpty) NotificationPreferencesRepo.getPolicy(evt.tenantId)
            else NotificationPreferencesRepo.defaultPolicy(evt.tenantId).pure[ConnectionIO]
          docOpt <- (subjType, subjId) match {
            case (Some("document"), Some(did)) => DocumentRepo.find(did, evt.tenantId)
            case _ => Option.empty[Document].pure[ConnectionIO]
          }
          authzBySub <- subs
            .traverse(s => Authz.forUser(s.userId, s.role, evt.tenantId).map(s.userId -> _))
            .map(_.toMap)
          _ <- subs.traverse_(s =>
            fanOne(evt, now, owner, subjType, subjId, gate, docOpt, payloadVisibility, policy, s, authzBySub)
          )
        } yield ()
    }
  }

  private def fanOne(
      evt: EventRepo.OutboxRow,
      now: Instant,
      owner: UUID,
      subjType: Option[String],
      subjId: Option[UUID],
      gate: Option[String],
      docOpt: Option[Document],
      payloadVisibility: Option[String],
      policy: TenantNotificationPolicy,
      s: Subscription,
      authzBySub: Map[UUID, Authorizer]
  ): ConnectionIO[Unit] = {
    val authzOpt = authzBySub.get(s.userId)
    val resourceOk = gate.forall(res => authzOpt.exists(_.canRead(res)))
    val recipientPrincipal = Principal(s.userId, s.userId.toString, "", s.role, None, evt.tenantId)
    val effectiveVis = docOpt.map(_.visibility).orElse(payloadVisibility)
    val effectiveOwner = docOpt.flatMap(_.ownerId).orElse(Some(owner))
    val visibilityOk = (effectiveVis, authzOpt) match {
      case (Some(vis), Some(authz)) =>
        DocumentRepo.canAccessVisibility(recipientPrincipal, authz, vis, effectiveOwner)
      case (Some(_), None) => false
      case (None, _) => true
    }

    if (!resourceOk || !visibilityOk) ().pure[ConnectionIO]
    else {
      val subChannels = s.channels.asArray
        .map(_.flatMap(_.asString).toSet)
        .filter(_.nonEmpty)
        .getOrElse(Set("in_app"))

      NotificationPreferencesRepo.getUserPreferences(evt.tenantId, s.userId).flatMap { prefs =>
        val effChannels = QuietHoursPolicy.effectiveChannelsForEvent(evt.eventType, subChannels, prefs, policy)
        if (effChannels.isEmpty) ().pure[ConnectionIO]
        else {
          val notifTitle = title(evt.eventType)
          val urgent = QuietHoursPolicy.isUrgent(evt.eventType, evt.payload, policy)
          val quietEndOpt = if (urgent) None else QuietHoursPolicy.quietWindowEnd(now, prefs)

          quietEndOpt match {
            case Some(deliverAfter) =>
              val deferPayload = Json.obj(
                "eventId" -> evt.id.asJson,
                "ownerId" -> owner.asJson,
                "eventPayload" -> evt.payload
              )
              effChannels.toList.sorted.traverse_ { ch =>
                DeferredNotificationRepo
                  .enqueueIdempotent(
                    tenantId = evt.tenantId,
                    userId = s.userId,
                    channel = ch,
                    eventType = evt.eventType,
                    title = notifTitle,
                    body = None,
                    entityType = subjType,
                    entityId = subjId,
                    payload = deferPayload,
                    dedupeKey = s"${evt.id}:$ch",
                    deliverAfter = deliverAfter
                  )
                  .void
              }

            case None =>
              val inAppAndPush = (effChannels & Set("in_app", "push")).toList.sorted
              val insertNotif =
                if (inAppAndPush.nonEmpty)
                  NotificationRepo
                    .insert(
                      s.userId,
                      owner,
                      evt.id,
                      evt.eventType,
                      notifTitle,
                      None,
                      subjType,
                      subjId,
                      Json.fromValues(inAppAndPush.map(Json.fromString)),
                      evt.tenantId
                    )
                    .void
                else ().pure[ConnectionIO]

              val recordEmail =
                if (effChannels.contains("email"))
                  sql"select email from users where id = ${s.userId} and tenant_id = ${evt.tenantId}"
                    .query[String]
                    .option
                    .flatMap {
                      case Some(email) if email.trim.nonEmpty =>
                        OutboundEmailRepo
                          .recordIdempotent(
                            Some(evt.tenantId),
                            email.trim,
                            notifTitle,
                            notifTitle,
                            "notification",
                            Some(s"notif:${evt.id}:${s.userId}")
                          )
                          .void
                      case _ => ().pure[ConnectionIO]
                    }
                else ().pure[ConnectionIO]

              insertNotif *> recordEmail
          }
        }
      }
    }
  }
}

/** The standard sandbox consumer set wired into the relay. */
object Consumers {
  val sandbox: List[Consumer] =
    List(
      PurchaseRequestConsumer,
      NotificationFanout,
      com.kanzen.index.IndexConsumer,
      com.kanzen.calendar.CalendarSyncConsumer
    )
}
