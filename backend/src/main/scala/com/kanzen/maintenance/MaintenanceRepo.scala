package com.kanzen.maintenance

import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.LocalDate
import java.util.UUID

/** F11 — schedule maths: roll a plan forward by its frequency; is it due within the lead window? */
object MaintenanceService {
  def rollNextDue(current: LocalDate, frequency: String): LocalDate = frequency match {
    case "monthly" => current.plusMonths(1)
    case "quarterly" => current.plusMonths(3)
    case "semi_annually" => current.plusMonths(6)
    case "annually" => current.plusYears(1)
    case _ => current.plusMonths(1)
  }

  def dueSoon(nextDue: LocalDate, asOf: LocalDate, leadDays: Int): Boolean =
    !nextDue.isAfter(asOf.plusDays(leadDays.toLong))
}

final case class Plan(id: UUID, frequency: String, nextDue: Option[LocalDate])

final case class PlanRow(
    id: UUID,
    title: Option[String],
    frequency: String,
    nextDue: Option[LocalDate],
    leadDays: Int,
    vendor: Option[String],
    propertyId: Option[UUID]
)

object MaintenanceRepo {
  def createPlan(
      frequency: String,
      firstDue: LocalDate,
      leadDays: Int,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Plan] =
    sql"""insert into maintenance_plans (tenant_id, frequency, next_due, lead_days)
          values ($tenantId, $frequency, $firstDue, $leadDays)
          returning id, frequency, next_due""".query[Plan].unique

  def insert(
      ownerId: UUID,
      tenantId: UUID,
      title: String,
      propertyId: Option[UUID],
      vendor: Option[String],
      frequency: String,
      firstDue: LocalDate,
      leadDays: Int
  ): ConnectionIO[PlanRow] =
    sql"""insert into maintenance_plans (owner_id, tenant_id, title, property_id, vendor, frequency, next_due, lead_days)
          values ($ownerId, $tenantId, $title, $propertyId, $vendor, $frequency, $firstDue, $leadDays)
          returning id, title, frequency, next_due, lead_days, vendor, property_id""".query[PlanRow].unique

  def list(tenantId: UUID): ConnectionIO[List[PlanRow]] =
    sql"""select id, title, frequency, next_due, lead_days, vendor, property_id from maintenance_plans
          where active and tenant_id = $tenantId order by next_due nulls last"""
      .query[PlanRow]
      .to[List]

  def list: ConnectionIO[List[PlanRow]] = list(Tenant.DefaultId)

  def exists(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from maintenance_plans where id = $id and tenant_id = $tenantId)".query[Boolean].unique

  /** Complete a service safely within `tenantId`; returns `None` when the plan is missing or in another tenant. */
  def completeOpt(
      planId: UUID,
      performedOn: LocalDate,
      costMinor: Option[Long],
      tenantId: UUID
  ): ConnectionIO[Option[LocalDate]] =
    sql"select frequency, next_due from maintenance_plans where id = $planId and tenant_id = $tenantId"
      .query[(String, LocalDate)]
      .option
      .flatMap {
        case None => Option.empty[LocalDate].pure[ConnectionIO]
        case Some((freq, curDue)) =>
          val next = MaintenanceService.rollNextDue(curDue, freq)
          for {
            _ <-
              sql"""insert into maintenance_logs (tenant_id, plan_id, performed_on, cost_minor)
                    values ($tenantId, $planId, $performedOn, $costMinor)""".update.run
            _ <-
              sql"update maintenance_plans set next_due = $next where id = $planId and tenant_id = $tenantId".update.run
          } yield Some(next)
      }

  def complete(
      planId: UUID,
      performedOn: LocalDate,
      costMinor: Option[Long],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[LocalDate] =
    completeOpt(planId, performedOn, costMinor, tenantId).flatMap {
      case Some(next) => next.pure[ConnectionIO]
      case None => FC.raiseError(new NoSuchElementException(s"Maintenance plan $planId not found in tenant $tenantId"))
    }

  def get(planId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[Plan]] =
    sql"select id, frequency, next_due from maintenance_plans where id = $planId and tenant_id = $tenantId"
      .query[Plan]
      .option

  /** Full plan row (title + property + next-due) within `tenantId` — for spawning a task from a plan (F11). */
  def findRow(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[PlanRow]] =
    sql"""select id, title, frequency, next_due, lead_days, vendor, property_id from maintenance_plans
          where id = $id and tenant_id = $tenantId"""
      .query[PlanRow]
      .option
}
