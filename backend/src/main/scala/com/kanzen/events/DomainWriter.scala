package com.kanzen.events

import com.kanzen.audit.{AuditRepo, SensitiveRedactor}
import com.kanzen.auth.Principal
import com.kanzen.tenant.Tenant
import doobie.ConnectionIO
import io.circe.Json

import java.util.UUID

/** F34 — pairs the audit-log write and the event-outbox emit so the two views of the same truth stay aligned. Both
  * writes run inside the caller's `ConnectionIO` — same transaction as the domain mutation, with sensitive keys
  * redacted and tenant/impersonation context preserved.
  */
object DomainWriter {
  def write[A](
      actor: Actor,
      action: String,
      eventType: String,
      ownerId: UUID,
      propertyId: Option[UUID] = None,
      tenantId: UUID = Tenant.DefaultId,
      realActorId: Option[UUID] = None,
      correlationId: Option[String] = None
  )(body: ConnectionIO[A])(
      subjectOf: A => Subject,
      payloadOf: A => Json = (_: A) => Json.obj()
  ): ConnectionIO[A] =
    for {
      a <- body
      subject = subjectOf(a)
      safePayload = SensitiveRedactor.redact(payloadOf(a))
      _ <- AuditRepo.write(
        actorType = actor.`type`,
        actorId = actor.id,
        action = action,
        targetType = Some(subject.`type`),
        targetId = Some(subject.id),
        detail = safePayload,
        ownerId = Some(ownerId),
        tenantId = tenantId,
        realActorId = realActorId.orElse(actor.id),
        correlationId = correlationId,
        outcome = "allow"
      )
      _ <- EventRepo.emit(
        Envelope(
          eventType = eventType,
          actor = actor,
          subject = subject,
          ownerId = ownerId,
          propertyId = propertyId,
          payload = safePayload,
          tenantId = tenantId
        )
      )
    } yield a

  def writeForPrincipal[A](
      p: Principal,
      action: String,
      eventType: String,
      propertyId: Option[UUID] = None,
      correlationId: Option[String] = None
  )(body: ConnectionIO[A])(
      subjectOf: A => Subject,
      payloadOf: A => Json = (_: A) => Json.obj()
  ): ConnectionIO[A] =
    write(
      actor = Actor.user(p.userId),
      action = action,
      eventType = eventType,
      ownerId = p.userId,
      propertyId = propertyId,
      tenantId = p.tenantId,
      realActorId = p.impersonatedBy.orElse(Some(p.userId)),
      correlationId = correlationId
    )(body)(subjectOf, payloadOf)
}
