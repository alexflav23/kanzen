package com.kanzen.finance

import cats.syntax.all._
import com.kanzen.tenant.{Tenant, TenantPreferencesRepo}
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.LocalDate
import java.util.UUID

final case class Bill(
    id: UUID,
    payee: String,
    amountMinor: Long,
    currency: String,
    varianceFlag: Boolean,
    propertyId: Option[UUID],
    category: Option[String],
    frequency: Option[String] = None,
    nextDue: Option[LocalDate] = None,
    leadDays: Int = 5,
    autoPay: Boolean = false,
    status: String = "active"
)

final case class BillEditPatch(
    payee: Option[String] = None,
    amountMinor: Option[Long] = None,
    currency: Option[String] = None,
    frequency: Option[String] = None,
    nextDue: Option[LocalDate] = None,
    clearNextDue: Boolean = false,
    leadDays: Option[Int] = None,
    propertyId: Option[UUID] = None,
    clearPropertyId: Boolean = false,
    category: Option[String] = None,
    autoPay: Option[Boolean] = None,
    status: Option[String] = None
)

final case class BillUpdateOutcome(
    bill: Bill,
    applyScope: String,
    affectedPendingPayments: Int,
    baselineRecalibrated: Boolean
)

/** F15 / Issue #31 — recurring bills, tenant-scoped variance baseline recalibration, pending-vs-future edit scoping,
  * and cycle skipping / roll-forward.
  */
object BillRepo {
  private val cols =
    fr"id, payee, amount_minor, currency, variance_flag, property_id, category, frequency, next_due, lead_days, auto, status"

  def create(
      tenantId: UUID,
      payee: String,
      propertyId: Option[UUID],
      category: Option[String],
      amountMinor: Long,
      currency: String,
      frequency: Option[String],
      nextDue: Option[LocalDate] = None,
      leadDays: Option[Int] = None,
      autoPay: Boolean = false
  ): ConnectionIO[Bill] =
    for {
      prefs <- TenantPreferencesRepo.get(tenantId)
      effectiveLead = leadDays.getOrElse(prefs.billReminderDays)
      bill <- (fr"""insert into bills (
                      tenant_id, payee, property_id, category, amount_minor, currency,
                      frequency, next_due, lead_days, auto, status, active
                    )
                    values (
                      $tenantId, $payee, $propertyId, $category, $amountMinor, $currency,
                      $frequency, $nextDue, $effectiveLead, $autoPay, 'active', true
                    )
                    returning""" ++ cols).query[Bill].unique
    } yield bill

  /** Safe tenant-scoped `recordSeen` returning `None` when the bill does not exist in `tenantId` (so cross-tenant calls
    * yield `404` without revealing existence). Respects tenant `variance_flag_pct`.
    */
  def recordSeenOpt(id: UUID, seenMinor: Long, tenantId: UUID): ConnectionIO[Option[Boolean]] =
    for {
      prefs <- TenantPreferencesRepo.get(tenantId)
      threshold =
        if (prefs.varianceFlagPct > 0) prefs.varianceFlagPct.toDouble / 100.0 else BillService.defaultThreshold
      rowOpt <-
        sql"""select last_seen_minor, amount_minor from bills
              where id = $id and tenant_id = $tenantId and deleted_at is null"""
          .query[(Option[Long], Long)]
          .option
      res <- rowOpt match {
        case None => Option.empty[Boolean].pure[ConnectionIO]
        case Some((lastSeen, amount)) =>
          val prev = lastSeen.getOrElse(amount)
          val flag = BillService.isVariance(prev, seenMinor, threshold)
          sql"""update bills set prev_seen_minor = $prev, last_seen_minor = $seenMinor,
                amount_minor = $seenMinor, variance_flag = $flag, updated_at = now()
                where id = $id and tenant_id = $tenantId and deleted_at is null""".update.run.as(Some(flag))
      }
    } yield res

  def recordSeen(id: UUID, seenMinor: Long, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    recordSeenOpt(id, seenMinor, tenantId).flatMap {
      case Some(flag) => flag.pure[ConnectionIO]
      case None => FC.raiseError(new NoSuchElementException(s"Bill $id not found in tenant $tenantId"))
    }

  def get(id: UUID, tenantId: UUID): ConnectionIO[Option[Bill]] =
    (fr"select" ++ cols ++ fr"from bills where id = $id and tenant_id = $tenantId and deleted_at is null")
      .query[Bill]
      .option

  def list(tenantId: UUID, includeCancelled: Boolean = false): ConnectionIO[List[Bill]] = {
    val statusCond = if (includeCancelled) Fragment.empty else fr"and status <> 'cancelled'"
    (fr"select" ++ cols ++ fr"from bills where deleted_at is null and tenant_id = $tenantId" ++ statusCond ++
      fr"order by case status when 'active' then 0 when 'paused' then 1 else 2 end, next_due asc nulls last, payee asc")
      .query[Bill]
      .to[List]
  }

  def listAllForSync(tenantId: UUID): ConnectionIO[List[Bill]] =
    (fr"select" ++ cols ++ fr"from bills where deleted_at is null and tenant_id = $tenantId")
      .query[Bill]
      .to[List]

  /** Update a recurring bill with explicit `applyScope` (`future_only` vs `include_pending`) and predictable variance
    * baseline recalibration when `amountMinor` changes.
    */
  def update(
      id: UUID,
      tenantId: UUID,
      patch: BillEditPatch,
      applyScope: String
  ): ConnectionIO[Option[BillUpdateOutcome]] =
    for {
      existingOpt <-
        sql"""select id, payee, amount_minor, currency, variance_flag, property_id, category,
                     frequency, next_due, lead_days, auto, status, last_seen_minor, prev_seen_minor
              from bills
              where id = $id and tenant_id = $tenantId and deleted_at is null"""
          .query[
            (
                UUID,
                String,
                Long,
                String,
                Boolean,
                Option[UUID],
                Option[String],
                Option[String],
                Option[LocalDate],
                Int,
                Boolean,
                String,
                Option[Long],
                Option[Long]
            )
          ]
          .option
      res <- existingOpt match {
        case None => Option.empty[BillUpdateOutcome].pure[ConnectionIO]
        case Some(
              (
                _,
                oldPayee,
                oldAmt,
                oldCcy,
                oldVarFlag,
                oldProp,
                oldCat,
                oldFreq,
                oldDue,
                oldLead,
                oldAuto,
                oldStatus,
                oldLastSeen,
                oldPrevSeen
              )
            ) =>
          val newPayee = patch.payee.map(_.trim).filter(_.nonEmpty).getOrElse(oldPayee)
          val newAmt = patch.amountMinor.getOrElse(oldAmt)
          val newCcy = patch.currency.map(_.trim.toUpperCase).filter(_.nonEmpty).getOrElse(oldCcy)
          val newFreq = patch.frequency.map(_.trim.toLowerCase).filter(_.nonEmpty).orElse(oldFreq)
          val newDue = if (patch.clearNextDue) None else patch.nextDue.orElse(oldDue)
          val newLead = patch.leadDays.getOrElse(oldLead)
          val newProp = if (patch.clearPropertyId) None else patch.propertyId.orElse(oldProp)
          val newCat = patch.category.map(_.trim).filter(_.nonEmpty).orElse(oldCat)
          val newAuto = patch.autoPay.getOrElse(oldAuto)
          val newStatus = patch.status.map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse(oldStatus)
          val newActive = newStatus == "active"

          val (newPrevSeen, newLastSeen, newVarFlag) =
            BillService.recalibrateBaseline(oldAmt, newAmt, oldLastSeen, oldPrevSeen, oldVarFlag)
          val recalibrated = oldAmt != newAmt

          for {
            updatedBill <- (fr"""update bills
                                 set payee = $newPayee,
                                     property_id = $newProp,
                                     category = $newCat,
                                     amount_minor = $newAmt,
                                     currency = $newCcy,
                                     frequency = $newFreq,
                                     next_due = $newDue,
                                     lead_days = $newLead,
                                     auto = $newAuto,
                                     status = $newStatus,
                                     active = $newActive,
                                     prev_seen_minor = $newPrevSeen,
                                     last_seen_minor = $newLastSeen,
                                     variance_flag = $newVarFlag,
                                     updated_at = now()
                                 where id = $id and tenant_id = $tenantId and deleted_at is null
                                 returning""" ++ cols).query[Bill].unique
            affectedPending <-
              if (applyScope == "include_pending") {
                if (newStatus == "cancelled" || newStatus == "paused")
                  sql"""update bill_payments
                        set state = 'cancelled'
                        where bill_id = $id
                          and tenant_id = $tenantId
                          and state in ('scheduled', 'pending', 'review')""".update.run
                else
                  sql"""update bill_payments
                        set amount_minor = $newAmt,
                            currency = $newCcy,
                            due_date = coalesce($newDue, due_date),
                            mode = case when $newAuto then 'auto' else mode end
                        where bill_id = $id
                          and tenant_id = $tenantId
                          and state in ('scheduled', 'pending', 'review')""".update.run
              } else 0.pure[ConnectionIO]
          } yield Some(
            BillUpdateOutcome(
              bill = updatedBill,
              applyScope = applyScope,
              affectedPendingPayments = affectedPending,
              baselineRecalibrated = recalibrated
            )
          )
      }
    } yield res

  /** Skip the current/next occurrence of an active recurring bill and advance `next_due` by one cadence cycle. */
  def skipNextCycle(
      id: UUID,
      tenantId: UUID,
      applyScope: String,
      fallbackToday: LocalDate = LocalDate.now()
  ): ConnectionIO[Option[BillUpdateOutcome]] =
    get(id, tenantId).flatMap {
      case None => Option.empty[BillUpdateOutcome].pure[ConnectionIO]
      case Some(b) =>
        val base = b.nextDue.getOrElse(fallbackToday)
        val advanced = BillService.advanceDueDate(base, b.frequency, 1)
        for {
          updated <- (fr"""update bills
                           set next_due = $advanced,
                               updated_at = now()
                           where id = $id and tenant_id = $tenantId and deleted_at is null
                           returning""" ++ cols).query[Bill].unique
          affected <-
            if (applyScope == "include_pending")
              sql"""update bill_payments
                    set due_date = $advanced
                    where bill_id = $id
                      and tenant_id = $tenantId
                      and state in ('scheduled', 'pending', 'review')""".update.run
            else 0.pure[ConnectionIO]
        } yield Some(BillUpdateOutcome(updated, applyScope, affected, baselineRecalibrated = false))
    }

  /** Advance `next_due` by one cycle when a manual bill payment is marked paid on an active recurring bill. */
  def rollForwardOnPaid(id: UUID, tenantId: UUID): ConnectionIO[Option[Bill]] =
    get(id, tenantId).flatMap {
      case Some(b) if b.status == "active" && b.nextDue.isDefined =>
        val advanced = BillService.advanceDueDate(b.nextDue.get, b.frequency, 1)
        (fr"""update bills
              set next_due = $advanced, updated_at = now()
              where id = $id and tenant_id = $tenantId and deleted_at is null
              returning""" ++ cols).query[Bill].option
      case other => other.pure[ConnectionIO]
    }
}
