package com.kanzen.events

import cats.syntax.all._
import com.kanzen.auth.Principal
import com.kanzen.authz.{Authorizer, Authz}
import com.kanzen.docs.{Document, DocumentRepo}
import com.kanzen.notify.{NotificationRepo, Subscription, SubscriptionRepo}
import doobie.ConnectionIO

import java.util.UUID

/** F34 / Issue #20 — fans a domain event out to in-app notifications (+ push/email channels) for every matching
  * subscription **in the same tenant**, **honouring F02 and document visibility (`hr_private` / `principal_private` /
  * `private`) at delivery** (AC5): a recipient is never told about a subject they cannot read, and events never cross
  * tenant boundaries.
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
      case "product" => Some("product")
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
    case "product.low" => "A product is running low"
    case "bill.variance_flagged" => "A bill is outside its expected range"
    case "document.uploaded" => "Document uploaded"
    case other => other
  }

  def handle(evt: EventRepo.OutboxRow): ConnectionIO[Unit] = {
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
          docOpt <- (subjType, subjId) match {
            case (Some("document"), Some(did)) => DocumentRepo.find(did, evt.tenantId)
            case _ => Option.empty[Document].pure[ConnectionIO]
          }
          authzBySub <- subs
            .traverse(s => Authz.forUser(s.userId, s.role, evt.tenantId).map(s.userId -> _))
            .map(_.toMap)
          _ <- subs.traverse_(s => fanOne(evt, owner, subjType, subjId, gate, docOpt, payloadVisibility, s, authzBySub))
        } yield ()
    }
  }

  private def fanOne(
      evt: EventRepo.OutboxRow,
      owner: UUID,
      subjType: Option[String],
      subjId: Option[UUID],
      gate: Option[String],
      docOpt: Option[Document],
      payloadVisibility: Option[String],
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
    else
      NotificationRepo
        .insert(
          s.userId,
          owner,
          evt.id,
          evt.eventType,
          title(evt.eventType),
          None,
          subjType,
          subjId,
          s.channels,
          evt.tenantId
        )
        .void
  }
}

/** The standard sandbox consumer set wired into the relay. */
object Consumers {
  val sandbox: List[Consumer] =
    List(NotificationFanout, com.kanzen.index.IndexConsumer, com.kanzen.calendar.CalendarSyncConsumer)
}
