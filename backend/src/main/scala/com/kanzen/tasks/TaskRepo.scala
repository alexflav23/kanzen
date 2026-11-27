package com.kanzen.tasks

import cats.data.NonEmptyList
import cats.syntax.all._
import com.kanzen.calendar.{CalendarTimezone, RRuleEngine}
import com.kanzen.people.AssigneeScope
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json
import io.circe.syntax._

import java.time.LocalDate
import java.util.UUID

/** F06 / Issue #34 — task recurrence: supports both legacy frequencies (`daily`, `weekly`, `fortnightly`, `monthly`,
  * `quarterly`) and full RFC 5545 `RRULE` + `EXDATE` + `this | future | series` editing.
  */
object TaskService {
  def nextDue(current: LocalDate, freqOrRRule: String, exdates: List[String] = Nil): LocalDate =
    freqOrRRule.trim.toLowerCase match {
      case "daily" if exdates.isEmpty => current.plusDays(1)
      case "weekly" if exdates.isEmpty => current.plusWeeks(1)
      case "fortnightly" if exdates.isEmpty => current.plusWeeks(2)
      case "monthly" if exdates.isEmpty => current.plusMonths(1)
      case "quarterly" if exdates.isEmpty => current.plusMonths(3)
      case _ =>
        RRuleEngine.nextDateAfter(current, freqOrRRule, exdates).getOrElse(current.plusWeeks(1))
    }

  def nextDueOpt(current: LocalDate, freqOrRRule: String, exdates: List[String] = Nil): Option[LocalDate] =
    RRuleEngine.nextDateAfter(current, freqOrRRule, exdates)
}

final case class Task(id: UUID, title: String, status: String, recurrence: Option[String])
final case class TaskProject(id: UUID, name: String, propertyId: Option[UUID])
final case class TaskLink(targetType: String, targetId: UUID, label: String)
final case class TaskRow(
    id: UUID,
    projectId: Option[UUID],
    title: String,
    status: String,
    dueOn: Option[LocalDate],
    recurrence: Option[String],
    priority: String,
    assigneeId: Option[UUID],
    rrule: Option[String] = None,
    exdates: List[String] = Nil,
    timeZone: String = "Europe/London",
    recurrenceMasterId: Option[UUID] = None,
    originalOccurrenceOn: Option[LocalDate] = None
)

object TaskRepo {

  private type RawTaskRow = (
      UUID,
      Option[UUID],
      String,
      String,
      Option[LocalDate],
      Option[String],
      String,
      Option[UUID],
      Option[String],
      Json,
      String,
      Option[UUID],
      Option[LocalDate]
  )

  private def parseExdates(j: Json): List[String] =
    j.asArray.map(_.flatMap(_.asString).map(_.trim).filter(_.nonEmpty).toList).getOrElse(Nil)

  private def toTaskRow(r: RawTaskRow): TaskRow = {
    val (id, pid, title, st, due, rec, prio, assId, rr, exJ, tz, masterId, origOn) = r
    TaskRow(id, pid, title, st, due, rec, prio, assId, rr, parseExdates(exJ), tz, masterId, origOn)
  }

  private val taskRowColsT =
    fr"""t.id, t.project_id, t.title, t.status, t.due_on, t.recurrence, t.priority, t.assignee_id,
         t.rrule, t.exdates, coalesce(nullif(t.time_zone, ''), 'Europe/London'),
         t.recurrence_master_id, t.original_occurrence_on"""

  private val taskRowCols =
    fr"""id, project_id, title, status, due_on, recurrence, priority, assignee_id,
         rrule, exdates, coalesce(nullif(time_zone, ''), 'Europe/London'),
         recurrence_master_id, original_occurrence_on"""

  def createProject(
      name: String,
      propertyId: Option[UUID],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"insert into task_projects (tenant_id, name, property_id) values ($tenantId, $name, $propertyId) returning id"
      .query[UUID]
      .unique

  def listProjects(tenantId: UUID): ConnectionIO[List[TaskProject]] =
    sql"select id, name, property_id from task_projects where tenant_id = $tenantId order by name"
      .query[TaskProject]
      .to[List]

  def listProjects: ConnectionIO[List[TaskProject]] = listProjects(Tenant.DefaultId)

  def projectExists(projectId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from task_projects where id = $projectId and tenant_id = $tenantId)"
      .query[Boolean]
      .unique

  private def scopePred(scope: Option[AssigneeScope]): Fragment = scope match {
    case None => Fragment.empty
    case Some(AssigneeScope(person, Some(prop))) =>
      fr"and (t.assignee_id = $person or (t.assignee_id is null and pr.property_id = $prop))"
    case Some(AssigneeScope(person, None)) => fr"and t.assignee_id = $person"
  }

  def listTasks(
      tenantId: UUID,
      projectId: Option[UUID],
      scope: Option[AssigneeScope] = None
  ): ConnectionIO[List[TaskRow]] = {
    val base =
      fr"select" ++ taskRowColsT ++
        fr"""from tasks t left join task_projects pr on pr.id = t.project_id and pr.tenant_id = $tenantId
             where t.status <> 'cancelled' and t.tenant_id = $tenantId"""
    val proj = projectId.fold(Fragment.empty)(pid => fr"and t.project_id = $pid")
    (base ++ proj ++ scopePred(scope) ++
      fr"""order by case t.priority when 'urgent' then 0 when 'high' then 1 when 'normal' then 2 else 3 end,
           t.due_on nulls last, t.created_at desc""")
      .query[RawTaskRow]
      .to[List]
      .map(_.map(toTaskRow))
  }

  def findRow(taskId: UUID, tenantId: UUID): ConnectionIO[Option[TaskRow]] =
    (fr"select" ++ taskRowCols ++ fr"from tasks where id = $taskId and tenant_id = $tenantId and status <> 'cancelled'")
      .query[RawTaskRow]
      .option
      .map(_.map(toTaskRow))

  def inScope(
      taskId: UUID,
      scope: AssigneeScope,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Boolean] =
    (fr"""select exists(select 1 from tasks t
          left join task_projects pr on pr.id = t.project_id and pr.tenant_id = $tenantId
          where t.id = $taskId and t.tenant_id = $tenantId""" ++ scopePred(Some(scope)) ++ fr")")
      .query[Boolean]
      .unique

  def createTask(
      tenantId: UUID,
      projectId: UUID,
      title: String,
      dueOn: Option[LocalDate],
      recurrence: Option[String],
      priority: String = "normal",
      assigneeId: Option[UUID] = None,
      rrule: Option[String] = None,
      exdates: List[String] = Nil,
      timeZone: String = "Europe/London",
      recurrenceMasterId: Option[UUID] = None,
      originalOccurrenceOn: Option[LocalDate] = None
  ): ConnectionIO[Task] = {
    val effectiveRRule = rrule.orElse(
      recurrence.filter(_.trim.nonEmpty).flatMap(r => RRuleEngine.fromLegacyOrRRule(r).toOption.map(RRuleEngine.format))
    )
    val exJson = exdates.distinct.asJson
    val tz = CalendarTimezone.validZone(timeZone).getId
    sql"""insert into tasks
            (tenant_id, project_id, title, due_on, recurrence, rrule, exdates, time_zone,
             recurrence_master_id, original_occurrence_on, priority, assignee_id)
          values
            ($tenantId, $projectId, $title, $dueOn, $recurrence, $effectiveRRule, $exJson, $tz,
             $recurrenceMasterId, $originalOccurrenceOn, $priority, $assigneeId)
          returning id, title, status, recurrence""".query[Task].unique
  }

  def createUnfiled(
      tenantId: UUID,
      title: String,
      dueOn: Option[LocalDate],
      priority: String,
      assigneeId: Option[UUID]
  ): ConnectionIO[Task] =
    sql"""insert into tasks (tenant_id, project_id, title, due_on, priority, assignee_id)
          values ($tenantId, null, $title, $dueOn, $priority, $assigneeId)
          returning id, title, status, recurrence""".query[Task].unique

  /** Safe tenant-scoped completion returning `None` if missing/other-tenant, `Some(nextOccurrenceOpt)` if completed. */
  def completeOpt(taskId: UUID, tenantId: UUID): ConnectionIO[Option[Option[UUID]]] =
    sql"""select recurrence, rrule, exdates, time_zone, due_on, project_id, title, assignee_id, priority
          from tasks
          where id = $taskId and tenant_id = $tenantId and status <> 'cancelled'"""
      .query[
        (Option[String], Option[String], Json, String, Option[LocalDate], Option[UUID], String, Option[UUID], String)
      ]
      .option
      .flatMap {
        case None => Option.empty[Option[UUID]].pure[ConnectionIO]
        case Some((rec, rrOpt, exJson, tz, dueOn, projId, title, assignee, prio)) =>
          val exdates = parseExdates(exJson)
          val activeRule = rrOpt.filter(_.nonEmpty).orElse(rec.filter(_.nonEmpty))
          for {
            _ <-
              sql"update tasks set status = 'done', completed_at = now() where id = $taskId and tenant_id = $tenantId".update.run
            next <- activeRule match {
              case Some(ruleStr) =>
                val baseDate = dueOn.getOrElse(LocalDate.now())
                val nextDateOpt = TaskService.nextDueOpt(baseDate, ruleStr, exdates)
                // Decrement COUNT if present so bounded task series terminate cleanly!
                val decrementedRRuleOpt = RRuleEngine.fromLegacyOrRRule(ruleStr).toOption.flatMap { parsed =>
                  parsed.count match {
                    case Some(c) if c <= 1 => None
                    case Some(c) => Some(RRuleEngine.format(parsed.copy(count = Some(c - 1))))
                    case None => Some(RRuleEngine.format(parsed))
                  }
                }
                (nextDateOpt, decrementedRRuleOpt) match {
                  case (Some(nd), Some(nextRr)) =>
                    val nextLegacy = rec.orElse(Some(nextRr))
                    sql"""insert into tasks
                            (tenant_id, project_id, title, due_on, recurrence, rrule, exdates, time_zone, assignee_id, priority)
                          values
                            ($tenantId, $projId, $title, $nd, $nextLegacy, $nextRr, $exJson, $tz, $assignee, $prio)
                          returning id"""
                      .query[UUID]
                      .unique
                      .map(id => Some(Some(id)))
                  case _ =>
                    Some(Option.empty[UUID]).pure[ConnectionIO]
                }
              case None => Some(Option.empty[UUID]).pure[ConnectionIO]
            }
          } yield next
      }

  def complete(taskId: UUID, tenantId: UUID): ConnectionIO[Option[UUID]] =
    completeOpt(taskId, tenantId).flatMap {
      case Some(next) => next.pure[ConnectionIO]
      case None => FC.raiseError(new NoSuchElementException(s"Task $taskId not found in tenant $tenantId"))
    }

  def update(
      taskId: UUID,
      tenantId: UUID,
      projectId: UUID,
      title: String,
      dueOn: Option[LocalDate],
      recurrence: Option[String],
      priority: String,
      assigneeId: Option[UUID],
      rrule: Option[String] = None,
      exdatesOpt: Option[List[String]] = None,
      timeZoneOpt: Option[String] = None
  ): ConnectionIO[Option[TaskRow]] = {
    val effectiveRRule = rrule.orElse(
      recurrence.filter(_.trim.nonEmpty).flatMap(r => RRuleEngine.fromLegacyOrRRule(r).toOption.map(RRuleEngine.format))
    )
    for {
      _ <- exdatesOpt.traverse_ { exs =>
        val j = exs.distinct.asJson
        sql"update tasks set exdates = $j where id = $taskId and tenant_id = $tenantId".update.run.void
      }
      rowOpt <- (fr"""update tasks
                      set project_id = $projectId,
                          title = $title,
                          due_on = $dueOn,
                          recurrence = $recurrence,
                          rrule = $effectiveRRule,
                          time_zone = coalesce($timeZoneOpt, time_zone),
                          priority = $priority,
                          assignee_id = $assigneeId
                      where id = $taskId and tenant_id = $tenantId and status <> 'cancelled'
                      returning""" ++ taskRowCols)
        .query[RawTaskRow]
        .option
        .map(_.map(toTaskRow))
    } yield rowOpt
  }

  def appendExdateAndAdvanceIfAtCurrent(
      taskId: UUID,
      tenantId: UUID,
      excludedDate: LocalDate
  ): ConnectionIO[Option[TaskRow]] =
    findRow(taskId, tenantId).flatMap {
      case None => Option.empty[TaskRow].pure[ConnectionIO]
      case Some(row) =>
        val nextExs = (row.exdates :+ excludedDate.toString).distinct
        val exJson = nextExs.asJson
        val activeRule = row.rrule.orElse(row.recurrence)
        if (row.dueOn.contains(excludedDate)) {
          val nextDueOpt = activeRule.flatMap(r => TaskService.nextDueOpt(excludedDate, r, nextExs))
          val nextRRuleOpt: Option[String] = activeRule.flatMap { ruleStr =>
            RRuleEngine.fromLegacyOrRRule(ruleStr).toOption.flatMap { parsed =>
              parsed.count match {
                case Some(c) if c <= 1 => None
                case Some(c) => Some(RRuleEngine.format(parsed.copy(count = Some(c - 1))))
                case None => Some(RRuleEngine.format(parsed))
              }
            }
          }
          (nextDueOpt, nextRRuleOpt) match {
            case (Some(nd), Some(nextRr)) =>
              val nextLegacy = row.recurrence.map(_ => nextRr)
              (fr"""update tasks
                    set exdates = $exJson, due_on = $nd, rrule = $nextRr, recurrence = coalesce($nextLegacy, recurrence)
                    where id = $taskId and tenant_id = $tenantId and status <> 'cancelled'
                    returning""" ++ taskRowCols)
                .query[RawTaskRow]
                .option
                .map(_.map(toTaskRow))
            case _ =>
              cancel(taskId, tenantId).as(Option.empty[TaskRow])
          }
        } else {
          (fr"""update tasks
                set exdates = $exJson
                where id = $taskId and tenant_id = $tenantId and status <> 'cancelled'
                returning""" ++ taskRowCols)
            .query[RawTaskRow]
            .option
            .map(_.map(toTaskRow))
        }
    }

  def cancel(taskId: UUID, tenantId: UUID): ConnectionIO[Int] =
    sql"update tasks set status = 'cancelled' where id = $taskId and tenant_id = $tenantId and status <> 'cancelled'".update.run

  def cancelSeries(masterId: UUID, tenantId: UUID): ConnectionIO[Int] =
    for {
      n1 <- cancel(masterId, tenantId)
      n2 <- sql"""update tasks
                  set status = 'cancelled'
                  where recurrence_master_id = $masterId and tenant_id = $tenantId and status <> 'cancelled'""".update.run
    } yield n1 + n2

  def get(taskId: UUID, tenantId: UUID): ConnectionIO[Option[Task]] =
    sql"select id, title, status, recurrence from tasks where id = $taskId and tenant_id = $tenantId and status <> 'cancelled'"
      .query[Task]
      .option

  def ownerAndTitle(taskId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[(Option[UUID], String)]] =
    sql"select owner_id, title from tasks where id = $taskId and tenant_id = $tenantId"
      .query[(Option[UUID], String)]
      .option

  private val linkTypes = Set("asset", "property")

  def addLink(
      taskId: UUID,
      targetType: String,
      targetId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    if (!linkTypes(targetType)) 0.pure[ConnectionIO]
    else
      sql"""insert into task_links (tenant_id, task_id, target_type, target_id)
            values ($tenantId, $taskId, $targetType, $targetId)
            on conflict do nothing""".update.run

  def removeLink(
      taskId: UUID,
      targetType: String,
      targetId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""delete from task_links
          where task_id = $taskId and target_type = $targetType and target_id = $targetId and tenant_id = $tenantId""".update.run

  def linksFor(
      taskIds: List[UUID],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Map[UUID, List[TaskLink]]] =
    NonEmptyList.fromList(taskIds) match {
      case None => Map.empty[UUID, List[TaskLink]].pure[ConnectionIO]
      case Some(ids) =>
        (fr"""select tl.task_id, tl.target_type, tl.target_id, coalesce(a.title, p.name)
              from task_links tl
              left join assets a on tl.target_type = 'asset' and a.id = tl.target_id and a.tenant_id = $tenantId and a.deleted_at is null
              left join properties p on tl.target_type = 'property' and p.id = tl.target_id and p.tenant_id = $tenantId and p.deleted_at is null
              where tl.tenant_id = $tenantId and """ ++ Fragments.in(fr"tl.task_id", ids))
          .query[(UUID, String, UUID, Option[String])]
          .to[List]
          .map(_.collect { case (tid, typ, target, Some(label)) => tid -> TaskLink(typ, target, label) }
            .groupMap(_._1)(_._2))
    }
}
