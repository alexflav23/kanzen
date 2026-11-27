package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Action, Actions, Authz}
import com.kanzen.events.Events
import com.kanzen.finance._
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

import java.time.LocalDate
import java.util.UUID

/** F15 / Issue #31 — recurring bills (editing, pending-vs-future scoping, variance recalibration, cycle skipping, and
  * idempotent calendar + vehicle/asset due-date reminders) + F16 pay queue.
  *
  * Invariant: Kanzen never moves money — only `manual` payments can be marked paid (recording reality); auto/review
  * settle externally.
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
      category: Option[String],
      frequency: Option[String] = None,
      nextDueOn: Option[LocalDate] = None,
      reminderLeadDays: Int = 5,
      autoPay: Boolean = false,
      status: String = "active"
  )

  final case class CreateBillReq(
      payee: String,
      propertyId: Option[UUID],
      category: Option[String],
      amountMinor: Long,
      currency: String,
      frequency: Option[String],
      nextDueOn: Option[LocalDate] = None,
      reminderLeadDays: Option[Int] = None,
      autoPay: Option[Boolean] = None
  )

  final case class UpdateBillReq(
      payee: Option[String] = None,
      expectedAmountMinor: Option[Long] = None,
      amountMinor: Option[Long] = None,
      currency: Option[String] = None,
      cadence: Option[String] = None,
      frequency: Option[String] = None,
      nextDueOn: Option[LocalDate] = None,
      clearNextDueOn: Option[Boolean] = None,
      reminderLeadDays: Option[Int] = None,
      propertyId: Option[UUID] = None,
      clearPropertyId: Option[Boolean] = None,
      category: Option[String] = None,
      autoPay: Option[Boolean] = None,
      status: Option[String] = None,
      applyScope: Option[String] = None
  )

  final case class UpdateBillResp(
      bill: BillView,
      applyScope: String,
      affectedPendingPayments: Int,
      baselineRecalibrated: Boolean
  )

  final case class SkipCycleReq(applyScope: Option[String] = None)

  final case class SyncRemindersReq(dueWindowDays: Option[Int] = None)

  final case class SeenReq(seenMinor: Long)
  final case class SeenResult(varianceFlag: Boolean)
  final case class PaymentView(id: UUID, mode: String, state: String)
  final case class QueueItem(
      id: UUID,
      amountMinor: Long,
      currency: String,
      mode: String,
      state: String,
      billId: Option[UUID] = None,
      dueDate: Option[LocalDate] = None
  )
  final case class ScheduleReq(
      billId: Option[UUID],
      methodId: Option[UUID],
      amountMinor: Long,
      currency: String,
      mode: String,
      dueDate: Option[LocalDate] = None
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
    BillView(
      id = b.id,
      payee = b.payee,
      amountMinor = b.amountMinor,
      currency = b.currency,
      varianceFlag = b.varianceFlag,
      propertyId = b.propertyId,
      category = b.category,
      frequency = b.frequency,
      nextDueOn = b.nextDue,
      reminderLeadDays = b.leadDays,
      autoPay = b.autoPay,
      status = b.status
    )

  private def pv(b: BillPayment): PaymentView = PaymentView(b.id, b.mode, b.state)

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to finance"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "Not found."))
  private def badReq(msg: String): (StatusCode, ApiError) =
    (StatusCode.BadRequest, ApiError(400, "bad_request", msg))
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

  // ---- bills (F15 / #31) ----
  def listBills(xa: Transactor[IO], p: Principal): IO[Out[List[BillView]]] =
    listBillsFiltered(xa, p, includeCancelled = false)

  def listBillsFiltered(
      xa: Transactor[IO],
      p: Principal,
      includeCancelled: Boolean
  ): IO[Out[List[BillView]]] =
    read(p, BillRepo.list(p.tenantId, includeCancelled).map(_.map(bv))).transact(xa)

  def createBill(xa: Transactor[IO], p: Principal, r: CreateBillReq): IO[Out[BillView]] =
    if (r.payee.trim.isEmpty) IO.pure(Left(badReq("payee is required")))
    else if (r.amountMinor <= 0L) IO.pure(Left(badReq("amountMinor must be positive")))
    else if (r.currency.trim.length != 3) IO.pure(Left(badReq("currency must be a 3-letter ISO code")))
    else if (r.frequency.exists(f => f.trim.nonEmpty && !BillService.ValidCadences.contains(f.trim.toLowerCase)))
      IO.pure(Left(badReq(s"frequency must be one of ${BillService.ValidCadences.mkString(", ")}")))
    else if (r.reminderLeadDays.exists(d => d < 0 || d > 365))
      IO.pure(Left(badReq("reminderLeadDays must be between 0 and 365")))
    else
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
                  for {
                    b <- BillRepo.create(
                      p.tenantId,
                      r.payee.trim,
                      r.propertyId,
                      r.category,
                      r.amountMinor,
                      r.currency.trim.toUpperCase,
                      r.frequency.map(_.trim.toLowerCase).filter(_.nonEmpty),
                      r.nextDueOn,
                      r.reminderLeadDays,
                      r.autoPay.getOrElse(false)
                    )
                    _ <- ReminderSyncService.syncBill(p.tenantId, b, Some(p.userId))
                  } yield b
                )(
                  targetIdOf = b => Some(b.id),
                  detailOf = b =>
                    Json.obj(
                      "payee" -> b.payee.asJson,
                      "amountMinor" -> b.amountMinor.asJson,
                      "currency" -> b.currency.asJson,
                      "frequency" -> b.frequency.asJson,
                      "nextDueOn" -> b.nextDue.map(_.toString).asJson,
                      "reminderLeadDays" -> b.leadDays.asJson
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

  def updateBill(xa: Transactor[IO], p: Principal, id: UUID, r: UpdateBillReq): IO[Out[UpdateBillResp]] = {
    val effectiveAmount = r.expectedAmountMinor.orElse(r.amountMinor)
    val effectiveCadence = r.cadence.orElse(r.frequency)
    val changesScheduleOrAmount =
      effectiveAmount.isDefined ||
        r.currency.isDefined ||
        effectiveCadence.isDefined ||
        r.nextDueOn.isDefined ||
        r.clearNextDueOn.contains(true) ||
        r.autoPay.isDefined ||
        r.status.isDefined

    val scopeValidation: Either[String, String] = r.applyScope.map(_.trim.toLowerCase).filter(_.nonEmpty) match {
      case Some(s) if BillService.ValidApplyScopes.contains(s) => Right(s)
      case Some(other) =>
        Left(s"applyScope must be 'future_only' or 'include_pending' (got '$other')")
      case None if changesScheduleOrAmount =>
        Left(
          "applyScope ('future_only' or 'include_pending') is required when editing bill amount, schedule, or status"
        )
      case None =>
        Right("future_only")
    }

    if (r.payee.exists(_.trim.isEmpty)) IO.pure(Left(badReq("payee cannot be blank")))
    else if (effectiveAmount.exists(_ <= 0L)) IO.pure(Left(badReq("expectedAmountMinor must be positive")))
    else if (r.currency.exists(_.trim.length != 3)) IO.pure(Left(badReq("currency must be a 3-letter ISO code")))
    else if (effectiveCadence.exists(c => !BillService.ValidCadences.contains(c.trim.toLowerCase)))
      IO.pure(Left(badReq(s"cadence must be one of ${BillService.ValidCadences.mkString(", ")}")))
    else if (r.reminderLeadDays.exists(d => d < 0 || d > 365))
      IO.pure(Left(badReq("reminderLeadDays must be between 0 and 365")))
    else if (r.status.exists(s => !BillService.ValidStatuses.contains(s.trim.toLowerCase)))
      IO.pure(Left(badReq(s"status must be one of ${BillService.ValidStatuses.mkString(", ")}")))
    else
      scopeValidation match {
        case Left(scopeErr) => IO.pure(Left(badReq(scopeErr)))
        case Right(scope) =>
          val patch = BillEditPatch(
            payee = r.payee,
            amountMinor = effectiveAmount,
            currency = r.currency,
            frequency = effectiveCadence,
            nextDue = r.nextDueOn,
            clearNextDue = r.clearNextDueOn.contains(true),
            leadDays = r.reminderLeadDays,
            propertyId = r.propertyId,
            clearPropertyId = r.clearPropertyId.contains(true),
            category = r.category,
            autoPay = r.autoPay,
            status = r.status
          )
          write(
            p,
            "bill.update",
            "bill",
            Some(id),
            deniedDetail = Json.obj("applyScope" -> scope.asJson, "status" -> r.status.asJson),
            action = editA
          )(
            r.propertyId
              .fold(true.pure[ConnectionIO])(pid => PropertyRepo.findProperty(pid, p.tenantId).map(_.isDefined))
              .flatMap {
                case false => (Left(notFound): Out[UpdateBillResp]).pure[ConnectionIO]
                case true =>
                  BillRepo.update(id, p.tenantId, patch, scope).flatMap {
                    case None => (Left(notFound): Out[UpdateBillResp]).pure[ConnectionIO]
                    case Some(outcome) =>
                      MutationBoundary
                        .audited(
                          p,
                          "bill.update",
                          "bill",
                          Some(id),
                          Json.obj(
                            "payee" -> outcome.bill.payee.asJson,
                            "amountMinor" -> outcome.bill.amountMinor.asJson,
                            "currency" -> outcome.bill.currency.asJson,
                            "cadence" -> outcome.bill.frequency.asJson,
                            "nextDueOn" -> outcome.bill.nextDue.map(_.toString).asJson,
                            "reminderLeadDays" -> outcome.bill.leadDays.asJson,
                            "status" -> outcome.bill.status.asJson,
                            "applyScope" -> outcome.applyScope.asJson,
                            "affectedPendingPayments" -> outcome.affectedPendingPayments.asJson,
                            "baselineRecalibrated" -> outcome.baselineRecalibrated.asJson
                          )
                        )(
                          ReminderSyncService
                            .syncBill(p.tenantId, outcome.bill, Some(p.userId))
                            .as(
                              UpdateBillResp(
                                bill = bv(outcome.bill),
                                applyScope = outcome.applyScope,
                                affectedPendingPayments = outcome.affectedPendingPayments,
                                baselineRecalibrated = outcome.baselineRecalibrated
                              )
                            )
                        )
                        .map(Right(_): Out[UpdateBillResp])
                  }
              }
          ).transact(xa)
      }
  }

  def skipCycle(xa: Transactor[IO], p: Principal, id: UUID, r: SkipCycleReq): IO[Out[UpdateBillResp]] = {
    val scopeOpt = r.applyScope.map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("future_only")
    if (!BillService.ValidApplyScopes.contains(scopeOpt))
      IO.pure(Left(badReq("applyScope must be 'future_only' or 'include_pending'")))
    else
      write(
        p,
        "bill.skip_cycle",
        "bill",
        Some(id),
        deniedDetail = Json.obj("applyScope" -> scopeOpt.asJson),
        action = editA
      )(
        BillRepo.skipNextCycle(id, p.tenantId, scopeOpt).flatMap {
          case None => (Left(notFound): Out[UpdateBillResp]).pure[ConnectionIO]
          case Some(outcome) =>
            MutationBoundary
              .audited(
                p,
                "bill.skip_cycle",
                "bill",
                Some(id),
                Json.obj(
                  "nextDueOn" -> outcome.bill.nextDue.map(_.toString).asJson,
                  "applyScope" -> outcome.applyScope.asJson,
                  "affectedPendingPayments" -> outcome.affectedPendingPayments.asJson
                )
              )(
                ReminderSyncService
                  .syncBill(p.tenantId, outcome.bill, Some(p.userId))
                  .as(
                    UpdateBillResp(
                      bill = bv(outcome.bill),
                      applyScope = outcome.applyScope,
                      affectedPendingPayments = outcome.affectedPendingPayments,
                      baselineRecalibrated = false
                    )
                  )
              )
              .map(Right(_): Out[UpdateBillResp])
        }
      ).transact(xa)
  }

  def syncReminders(
      xa: Transactor[IO],
      p: Principal,
      req: SyncRemindersReq
  ): IO[Out[ReminderSyncSummary]] = {
    val window = req.dueWindowDays.getOrElse(ReminderSyncService.DefaultDueWindowDays)
    if (window < 0 || window > 90) IO.pure(Left(badReq("dueWindowDays must be between 0 and 90")))
    else
      write(
        p,
        "finance.reminders_sync",
        "calendar_reminder",
        deniedDetail = Json.obj("dueWindowDays" -> window.asJson),
        action = editA
      )(
        MutationBoundary
          .auditedResult(p, "finance.reminders_sync", "calendar_reminder")(
            ReminderSyncService.syncTenant(p.tenantId, Some(p.userId), window)
          )(
            targetIdOf = _ => None,
            detailOf = s =>
              Json.obj(
                "billRemindersActive" -> s.billRemindersActive.asJson,
                "billRemindersRemoved" -> s.billRemindersRemoved.asJson,
                "assetRemindersActive" -> s.assetRemindersActive.asJson,
                "assetRemindersRemoved" -> s.assetRemindersRemoved.asJson,
                "deduplicatedMaintenanceCount" -> s.deduplicatedMaintenanceCount.asJson,
                "deduplicatedManualEventCount" -> s.deduplicatedManualEventCount.asJson
              )
          )
          .map(Right(_): Out[ReminderSyncSummary])
      ).transact(xa)
  }

  def listReminders(xa: Transactor[IO], p: Principal): IO[Out[List[ReminderEventRow]]] =
    IO.realTimeInstant.flatMap { now =>
      read(p, ReminderSyncService.listActiveReminders(p.tenantId, now)).transact(xa)
    }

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
            )(
              for {
                bOpt <- BillRepo.get(id, p.tenantId)
                _ <- bOpt.traverse_(b => ReminderSyncService.syncBill(p.tenantId, b, Some(p.userId)))
              } yield SeenResult(flag)
            )
            .map(Right(_): Out[SeenResult])
      }
    ).transact(xa)

  // ---- pay queue (F16) ----
  def queue(xa: Transactor[IO], p: Principal): IO[Out[List[QueueItem]]] =
    read(
      p,
      PaymentRepo
        .queue(p.tenantId)
        .map(_.map(q => QueueItem(q.id, q.amountMinor, q.currency, q.mode, q.state, q.billId, q.dueDate)))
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
        billOpt <- r.billId.flatTraverse(bid => BillRepo.get(bid, p.tenantId))
        billOk = r.billId.forall(_ => billOpt.isDefined)
        methodOk <- r.methodId.fold(true.pure[ConnectionIO])(mid => PaymentRepo.methodExists(mid, p.tenantId))
        res <-
          if (!billOk || !methodOk) (Left(notFound): Out[PaymentView]).pure[ConnectionIO]
          else {
            val effectiveDue = r.dueDate.orElse(billOpt.flatMap(_.nextDue))
            MutationBoundary
              .auditedResult(p, "payment.schedule", "payment")(
                PaymentRepo.schedule(r.billId, r.methodId, r.amountMinor, r.currency, r.mode, p.tenantId, effectiveDue)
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
          }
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

  /** Mark paid — only for manual payments (never moves money); rolls active recurring bill forward & updates reminders.
    */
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
                  )(
                    for {
                      _ <- PaymentRepo.markPaid(id, p.tenantId)
                      linkedBillId <- PaymentRepo.getBillId(id, p.tenantId)
                      _ <- linkedBillId.traverse_ { bid =>
                        BillRepo
                          .rollForwardOnPaid(bid, p.tenantId)
                          .flatMap(
                            _.traverse_(rolled => ReminderSyncService.syncBill(p.tenantId, rolled, Some(p.userId)))
                          )
                      }
                      after <- PaymentRepo.get(id, p.tenantId)
                    } yield after
                  )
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
    .in(query[Option[Boolean]]("includeCancelled"))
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

  val updateBillEndpoint = sttp.tapir.endpoint.patch
    .securityIn(bearer)
    .in("api" / "bills" / path[UUID]("id"))
    .in(jsonBody[UpdateBillReq])
    .errorOut(err)
    .out(jsonBody[UpdateBillResp])
    .summary("Edit a recurring bill with explicit future_only vs include_pending scope (Manager+)")

  val skipCycleEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "bills" / path[UUID]("id") / "skip-cycle")
    .in(jsonBody[SkipCycleReq])
    .errorOut(err)
    .out(jsonBody[UpdateBillResp])
    .summary("Skip the next occurrence of a recurring bill and advance next_due (Manager+)")

  val seenEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "bills" / path[UUID]("id") / "seen")
    .in(jsonBody[SeenReq])
    .errorOut(err)
    .out(jsonBody[SeenResult])
    .summary("Record an observed amount (flags >=±15% variance)")

  val listRemindersEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "finance" / "reminders")
    .errorOut(err)
    .out(jsonBody[List[ReminderEventRow]])
    .summary("Active synced calendar reminders for recurring bills and vehicle/asset due dates")

  val syncRemindersEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "finance" / "reminders" / "sync")
    .in(jsonBody[SyncRemindersReq])
    .errorOut(err)
    .out(jsonBody[ReminderSyncSummary])
    .summary("Idempotently sync recurring bill & vehicle/asset due-date reminders to Calendar (Manager+)")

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
    billsEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (inc: Option[Boolean]) => listBillsFiltered(xa, p, inc.getOrElse(false))),
    createBillEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CreateBillReq) => createBill(xa, p, r)),
    updateBillEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => updateBill(xa, p, id, r) }),
    skipCycleEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => skipCycle(xa, p, id, r) }),
    seenEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => recordSeen(xa, p, id, r.seenMinor) }),
    listRemindersEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (_: Unit) => listReminders(xa, p)),
    syncRemindersEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: SyncRemindersReq) => syncReminders(xa, p, r)),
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
      updateBillEndpoint,
      skipCycleEndpoint,
      seenEndpoint,
      listRemindersEndpoint,
      syncRemindersEndpoint,
      queueEndpoint,
      scheduleEndpoint,
      markPaidEndpoint,
      methodsEndpoint,
      createMethodEndpoint
    )
}
