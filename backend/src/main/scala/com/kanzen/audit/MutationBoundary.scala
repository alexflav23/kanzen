package com.kanzen.audit

import cats.syntax.all._
import com.kanzen.auth.Principal
import com.kanzen.events.{Actor, Envelope, EventRepo, Subject}
import doobie.ConnectionIO
import io.circe.{Json, JsonObject}
import sttp.model.StatusCode

import java.util.UUID

/** Issue #4 — Recursive redactor for sensitive credentials, keys, and banking/identity secrets before any payload
  * enters `audit_log_entries` or `event_outbox`.
  */
object SensitiveRedactor {
  val RedactedValue: String = "[REDACTED]"

  private val sensitiveNormalizedKeys: Set[String] = Set(
    "password",
    "newpassword",
    "secret",
    "secretkey",
    "accesskey",
    "token",
    "idtoken",
    "invitetoken",
    "refreshtoken",
    "privatekey",
    "serviceaccountjson",
    "jsonkey",
    "ssn",
    "ninumber",
    "iban",
    "sortcode",
    "accountnumber"
  )

  private def normalizeKey(key: String): String =
    key.replace("_", "").replace("-", "").trim.toLowerCase

  def isSensitiveKey(key: String): Boolean =
    sensitiveNormalizedKeys.contains(normalizeKey(key))

  def redact(json: Json): Json =
    json.fold(
      jsonNull = Json.Null,
      jsonBoolean = Json.fromBoolean,
      jsonNumber = Json.fromJsonNumber,
      jsonString = Json.fromString,
      jsonArray = arr => Json.fromValues(arr.map(redact)),
      jsonObject = obj =>
        Json.fromJsonObject(
          JsonObject.fromIterable(
            obj.toIterable.map { case (k, v) =>
              if (isSensitiveKey(k)) k -> Json.fromString(RedactedValue)
              else k -> redact(v)
            }
          )
        )
    )
}

/** Issue #4 — Centralized transactional mutation boundary.
  *
  * Every state-changing API operation runs its domain `ConnectionIO`, appends a redacted, tenant-scoped
  * `audit_log_entries` row recording both the effective principal (`actor_id = p.userId`) and the real driving
  * principal (`real_actor_id = p.impersonatedBy.orElse(Some(p.userId))`), and optionally emits a tenant-scoped
  * `event_outbox` row inside the exact same Doobie database transaction.
  */
object MutationBoundary {

  /** Execute `tx` atomically alongside an `outcome = 'allow'` audit log entry and optional outbox event.
    *
    * @param emitEvent
    *   Optional `(eventType, propertyId, payload)` tuple emitted to `event_outbox` when `targetId` is defined.
    */
  def audited[A](
      p: Principal,
      action: String,
      targetType: String,
      targetId: Option[UUID],
      detail: Json = Json.obj(),
      emitEvent: Option[(String, Option[UUID], Json)] = None,
      correlationId: Option[String] = None
  )(tx: ConnectionIO[A]): ConnectionIO[A] =
    auditedResult(p, action, targetType, correlationId)(tx)(
      targetIdOf = _ => targetId,
      detailOf = _ => detail,
      emitEventOf = _ =>
        for {
          (evType, propId, evPayload) <- emitEvent
          tid <- targetId
        } yield (evType, tid, propId, evPayload)
    )

  /** Variant of [[audited]] for creates where the target ID, audit detail, or outbox payload depend on the result `A`
    * produced by `tx`.
    */
  def auditedResult[A](
      p: Principal,
      action: String,
      targetType: String,
      correlationId: Option[String] = None
  )(tx: ConnectionIO[A])(
      targetIdOf: A => Option[UUID],
      detailOf: A => Json = (_: A) => Json.obj(),
      emitEventOf: A => Option[(String, UUID, Option[UUID], Json)] = (_: A) => None
  ): ConnectionIO[A] = {
    val realActor = p.impersonatedBy.orElse(Some(p.userId))
    for {
      a <- tx
      tid = targetIdOf(a)
      safeDetail = SensitiveRedactor.redact(detailOf(a))
      _ <- AuditRepo.write(
        actorType = "user",
        actorId = Some(p.userId),
        action = action,
        targetType = Some(targetType),
        targetId = tid,
        detail = safeDetail,
        ownerId = Some(p.userId),
        tenantId = p.tenantId,
        realActorId = realActor,
        correlationId = correlationId,
        outcome = "allow"
      )
      _ <- emitEventOf(a).traverse_ { case (evType, subjId, propId, evPayload) =>
        EventRepo
          .emit(
            Envelope(
              eventType = evType,
              actor = Actor.user(p.userId),
              subject = Subject(targetType, subjId),
              ownerId = p.userId,
              propertyId = propId,
              payload = SensitiveRedactor.redact(evPayload),
              tenantId = p.tenantId
            )
          )
          .void
      }
    } yield a
  }

  /** Record a forbidden/denied write attempt (`outcome = 'denied'`) on a sensitive resource and return `Left(err)`. */
  def deny[E, A](
      p: Principal,
      action: String,
      targetType: String,
      targetId: Option[UUID] = None,
      detail: Json = Json.obj(),
      err: (StatusCode, E),
      correlationId: Option[String] = None
  ): ConnectionIO[Either[(StatusCode, E), A]] =
    AuditRepo
      .writeDenied(p, action, Some(targetType), targetId, detail, correlationId)
      .as(Left(err): Either[(StatusCode, E), A])
}
