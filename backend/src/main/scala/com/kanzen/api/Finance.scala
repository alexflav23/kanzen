package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Action, Actions, Authz}
import com.kanzen.events.Events
import com.kanzen.finance.{Bill, BillPayment, BillRepo, PayQueueService, PaymentRepo}
import com.kanzen.property.PropertyRepo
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

import java.util.UUID

/** F15 bills & recurring + F16 pay queue. Finance carve-out (Manager+/Principal; Staff none). Invariant: Kanzen never
  * moves money — only `manual` payments can be marked paid (recording reality); auto/review settle externally.
  */
object Finance {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class BillView(
      id: UUID,
      payee: String,
      amountMinor: Long,
      currency: String,
      varianceFlag: Boolean,
      propertyId: Option[UUID],
      category: Option[String]
  )
  final case class CreateBillReq(
      payee: String,
      propertyId: Option[UUID],
      category: Option[String],
      amountMinor: Long,
      currency: String,
      frequency: Option[String]
  )
  final case class SeenReq(seenMinor: Long)
  final case class SeenResult(varianceFlag: Boolean)
  final case class PaymentView(id: UUID, mode: String, state: String)
  final case class QueueItem(id: UUID, amountMinor: Long, currency: String, mode: String, state: String)
  final case class ScheduleReq(
      billId: Option[UUID],
      methodId: Option[UUID],
      amountMinor: Long,
      currency: String,
      mode: String
  )
  final case class MethodReq(
      `type`: String,
      displayName: String,
      last4: Option[String],
      currency: Option[String],
      vaultRef: Option[String]
  )
  final case class MethodView(id: UUID, displayName: String, last4: Option[String])

  private def bv(b: Bill): BillView =
    BillView(b.id, b.payee, b.amountMinor, b.currency, b.varianceFlag, b.propertyId, b.category)
  private def pv(b: BillPayment): PaymentView = PaymentView(b.id, b.mode, b.state)

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to finance"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "Not found."))
  private val notMarkable: (StatusCode, ApiError) =
    (
      StatusCode.Conflict,
      ApiError(
        409,
        "not_markable",
        "Kanzen never moves money — only manual payments record reality; auto/review settle externally."
      )
    )

  // F02 v2 — bill + pay-queue actions (the pay queue and payment methods are authorized as part of `bill`).
  private val viewA = Actions.byKey("bill:view")
  private val editA = Actions.byKey("bill:edit")
  private val createA = Actions.byKey("bill:create")
  private val scheduleA = Actions.byKey("bill:schedule")
  private val payA = Actions.byKey("bill:pay")

  private def read[A](p: Principal, q: ConnectionIO[A]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(a => if (a.can(viewA)) q.map(Right(_): Out[A]) else (Left(forbidden): Out[A]).pure[ConnectionIO])

  private def write[A](
      p: Principal,
      auditAction: String,
      targetType: String,
      targetId: Option[UUID] = None,
      deniedDetail: Json = Json.obj(),
      action: Action = editA
  )(q: ConnectionIO[Out[A]]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(a =>
        if (a.can(action)) q
        else MutationBoundary.deny(p, auditAction, targetType, targetId, deniedDetail, forbidden)
      )

  // ---- bills (F15) ----
  def listBills(xa: Transactor[IO], p: Principal): IO[Out[List[BillView]]] =
    read(p, BillRepo.list(p.tenantId).map(_.map(bv))).transact(xa)

  def createBill(xa: Transactor[IO], p: Principal, r: CreateBillReq): IO[Out[BillView]] =
    write(
      p,
      "bill.create",
      "bill",
      deniedDetail = Json.obj("payee" -> r.payee.asJson, "amountMinor" -> r.amountMinor.asJson),
      action = createA
    )(
      r.propertyId
        .fold(true.pure[ConnectionIO])(pid => PropertyRepo.findProperty(pid, p.tenantId).map(_.isDefined))
        .flatMap {
          case false => (Left(notFound): Out[BillView]).pure[ConnectionIO]
          case true =>
            MutationBoundary
              .auditedResult(p, "bill.create", "bill")(
                BillRepo.create(p.tenantId, r.payee, r.propertyId, r.category, r.amountMinor, r.currency, r.frequency)
              )(
                targetIdOf = b => Some(b.id),
                detailOf = b =>
                  Json.obj(
                    "payee" -> b.payee.asJson,
                    "amountMinor" -> b.amountMinor.asJson,
                    "currency" -> b.currency.asJson
                  ),
                emitEventOf = b =>
                  Some(
                    (
                      Events.Bill.Created,
                      b.id,
                      b.propertyId,
                      Json.obj(
                        "payee" -> b.payee.asJson,
                        "amountMinor" -> b.amountMinor.asJson,
                        "currency" -> b.currency.asJson
                      )
                    )
                  )
              )
              .map(b => Right(bv(b)): Out[BillView])
        }
    ).transact(xa)

  def recordSeen(xa: Transactor[IO], p: Principal, id: UUID, seenMinor: Long): IO[Out[SeenResult]] =
    write(p, "bill.record_seen", "bill", Some(id), Json.obj("seenMinor" -> seenMinor.asJson))(
      BillRepo.recordSeenOpt(id, seenMinor, p.tenantId).flatMap {
        case None => (Left(notFound): Out[SeenResult]).pure[ConnectionIO]
        case Some(flag) =>
          MutationBoundary
            .audited(
              p,
              "bill.record_seen",
              "bill",
              Some(id),
              Json.obj("seenMinor" -> seenMinor.asJson, "varianceFlag" -> flag.asJson)
            )(SeenResult(flag).pure[ConnectionIO])
            .map(Right(_): Out[SeenResult])
      }
    ).transact(xa)

  // ---- pay queue (F16) ----
  def queue(xa: Transactor[IO], p: Principal): IO[Out[List[QueueItem]]] =
    read(
      p,
      PaymentRepo.queue(p.tenantId).map(_.map(q => QueueItem(q.id, q.amountMinor, q.currency, q.mode, q.state)))
    ).transact(xa)

  def schedule(xa: Transactor[IO], p: Principal, r: ScheduleReq): IO[Out[PaymentView]] =
    write(
      p,
      "payment.schedule",
      "payment",
      deniedDetail = Json.obj("billId" -> r.billId.asJson, "amountMinor" -> r.amountMinor.asJson),
      action = scheduleA
    )(
      for {
        billOk <- r.billId.fold(true.pure[ConnectionIO])(bid => BillRepo.get(bid, p.tenantId).map(_.isDefined))
        methodOk <- r.methodId.fold(true.pure[ConnectionIO])(mid => PaymentRepo.methodExists(mid, p.tenantId))
        res <-
          if (!billOk || !methodOk) (Left(notFound): Out[PaymentView]).pure[ConnectionIO]
          else
            MutationBoundary
              .auditedResult(p, "payment.schedule", "payment")(
                PaymentRepo.schedule(r.billId, r.methodId, r.amountMinor, r.currency, r.mode, p.tenantId)
              )(
                targetIdOf = b => Some(b.id),
                detailOf = b =>
                  Json.obj("billId" -> r.billId.asJson, "amountMinor" -> r.amountMinor.asJson, "mode" -> b.mode.asJson),
                emitEventOf = b =>
                  Some(
                    (
                      Events.Bill.Scheduled,
                      b.id,
                      None,
                      Json.obj(
                        "billId" -> r.billId.asJson,
                        "amountMinor" -> r.amountMinor.asJson,
                        "mode" -> b.mode.asJson
                      )
                    )
                  )
              )
              .map(b => Right(pv(b)): Out[PaymentView])
      } yield res
    ).transact(xa)

  def createMethod(xa: Transactor[IO], p: Principal, r: MethodReq): IO[Out[MethodView]] =
    write(
      p,
      "payment_method.create",
      "payment_method",
      deniedDetail = Json.obj("type" -> r.`type`.asJson, "displayName" -> r.displayName.asJson)
    )(
      MutationBoundary
        .auditedResult(p, "payment_method.create", "payment_method")(
          PaymentRepo
            .createMethod(r.`type`, r.displayName, r.last4, r.currency, r.vaultRef, p.tenantId)
            .map(m => MethodView(m.id, m.displayName, m.last4))
        )(
          targetIdOf = m => Some(m.id),
          detailOf =
            m => Json.obj("type" -> r.`type`.asJson, "displayName" -> m.displayName.asJson, "last4" -> m.last4.asJson)
        )
        .map(Right(_): Out[MethodView])
    ).transact(xa)

  def listMethods(xa: Transactor[IO], p: Principal): IO[Out[List[MethodView]]] =
    read(p, PaymentRepo.listMethods(p.tenantId).map(_.map(m => MethodView(m.id, m.displayName, m.last4)))).transact(xa)

  /** Mark paid — only for manual payments (never moves money). */
  def markPaid(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[PaymentView]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      res <-
        if (!authz.can(payA))
          MutationBoundary.deny[ApiError, PaymentView](p, "payment.mark_paid", "payment", Some(id), err = forbidden)
        else
          PaymentRepo.get(id, p.tenantId).flatMap {
            case None => (Left(notFound): Out[PaymentView]).pure[ConnectionIO]
            case Some(bp) =>
              if (!PayQueueService.canMarkPaid(bp.mode)) (Left(notMarkable): Out[PaymentView]).pure[ConnectionIO]
              else
                MutationBoundary
                  .audited(
                    p,
                    "payment.mark_paid",
                    "payment",
                    Some(id),
                    Json.obj("mode" -> bp.mode.asJson),
                    emitEvent = Some((Events.Bill.PaidMarked, None, Json.obj("mode" -> bp.mode.asJson)))
                  )(PaymentRepo.markPaid(id, p.tenantId) *> PaymentRepo.get(id, p.tenantId))
                  .map(_.map(pv).toRight(notFound))
          }
    } yield res
    tx.transact(xa)
  }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val billsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "bills")
    .errorOut(err)
    .out(jsonBody[List[BillView]])
    .summary("Recurring bills")
  val createBillEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "bills")
    .in(jsonBody[CreateBillReq])
    .errorOut(err)
    .out(jsonBody[BillView])
    .summary("Add a bill (Manager+)")
  val seenEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "bills" / path[UUID]("id") / "seen")
    .in(jsonBody[SeenReq])
    .errorOut(err)
    .out(jsonBody[SeenResult])
    .summary("Record an observed amount (flags >=±15% variance)")
  val queueEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "payments")
    .errorOut(err)
    .out(jsonBody[List[QueueItem]])
    .summary("The pay queue")
  val scheduleEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "payments")
    .in(jsonBody[ScheduleReq])
    .errorOut(err)
    .out(jsonBody[PaymentView])
    .summary("Schedule a payment (Manager+)")
  val markPaidEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "payments" / path[UUID]("id") / "mark-paid")
    .errorOut(err)
    .out(jsonBody[PaymentView])
    .summary("Mark paid (manual only; never moves money)")
  val methodsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "payment-methods")
    .errorOut(err)
    .out(jsonBody[List[MethodView]])
    .summary("Payment methods")
  val createMethodEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "payment-methods")
    .in(jsonBody[MethodReq])
    .errorOut(err)
    .out(jsonBody[MethodView])
    .summary("Add a payment method (Manager+)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    billsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => listBills(xa, p)),
    createBillEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CreateBillReq) => createBill(xa, p, r)),
    seenEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => recordSeen(xa, p, id, r.seenMinor) }),
    queueEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => queue(xa, p)),
    scheduleEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: ScheduleReq) => schedule(xa, p, r)),
    markPaidEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => markPaid(xa, p, id)),
    methodsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => listMethods(xa, p)),
    createMethodEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: MethodReq) => createMethod(xa, p, r))
  )

  val endpoints: List[AnyEndpoint] =
    List(
      billsEndpoint,
      createBillEndpoint,
      seenEndpoint,
      queueEndpoint,
      scheduleEndpoint,
      markPaidEndpoint,
      methodsEndpoint,
      createMethodEndpoint
    )
}
