package com.kanzen.realtime

import cats.effect.IO
import com.kanzen.auth.Principal
import com.kanzen.authz.Authorizer
import com.kanzen.inbox.CollabInboxRepo
import com.kanzen.people.AssigneeScope
import doobie.implicits._
import doobie.util.transactor.Transactor

import java.util.UUID

/** F48 §3.4 & F45 — every realtime push is tenant-isolated and authz-filtered, server-side, before it leaves the JVM. A
  * dropped event is silent (no existence probe).
  */
object RealtimeFilter {

  private val resourceOf: Map[String, String] = Map(
    "asset" -> "asset",
    "expense" -> "expense",
    "bill" -> "bill",
    "payment" -> "bill",
    "calendar_event" -> "calendar",
    "task" -> "task",
    "maintenance" -> "maintenance",
    "email_thread" -> "inbox",
    "property" -> "property",
    "wealth_account" -> "wealth",
    "document" -> "document",
    "person" -> "person",
    "vendor" -> "vendor",
    "product" -> "product",
    "list" -> "list",
    "defect" -> "defect"
  )

  def visible(
      ev: RtEvent,
      p: Principal,
      authz: Authorizer,
      scope: Option[AssigneeScope],
      xa: Transactor[IO]
  ): IO[Boolean] = {
    val tenantOk = ev.tenantId.orElse(ev.payload.hcursor.get[UUID]("tenant_id").toOption).forall(_ == p.tenantId)
    val resourceGate = resourceOf.get(ev.subjectType).forall(authz.canRead(_))
    if (!tenantOk || !resourceGate) IO.pure(false)
    else
      ev.subjectType match {
        case "email_thread" =>
          ev.subjectId.fold(IO.pure(true))(tid => CollabInboxRepo.visible(tid, p.tenantId, scope, p.role).transact(xa))
        case _ => IO.pure(true)
      }
  }
}
