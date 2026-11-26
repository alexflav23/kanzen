package com.kanzen.tasks

import cats.data.NonEmptyList
import cats.syntax.all._
import com.kanzen.people.AssigneeScope
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.LocalDate
import java.util.UUID

/** F06 — recurrence: completing a recurring task spawns the next occurrence. */
object TaskService {
  def nextDue(current: LocalDate, freq: String): LocalDate = freq match {
    case "daily" => current.plusDays(1)
    case "weekly" => current.plusWeeks(1)
    case "fortnightly" => current.plusWeeks(2)
    case "monthly" => current.plusMonths(1)
    case "quarterly" => current.plusMonths(3)
    case _ => current.plusWeeks(1)
  }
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
    assigneeId: Option[UUID]
)

object TaskRepo {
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
      fr"""select t.id, t.project_id, t.title, t.status, t.due_on, t.recurrence, t.priority, t.assignee_id
           from tasks t left join task_projects pr on pr.id = t.project_id and pr.tenant_id = $tenantId
           where t.status <> 'cancelled' and t.tenant_id = $tenantId"""
    val proj = projectId.fold(Fragment.empty)(pid => fr"and t.project_id = $pid")
    (base ++ proj ++ scopePred(scope) ++
      fr"""order by case t.priority when 'urgent' then 0 when 'high' then 1 when 'normal' then 2 else 3 end,
           t.due_on nulls last, t.created_at desc""").query[TaskRow].to[List]
  }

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
      assigneeId: Option[UUID] = None
  ): ConnectionIO[Task] =
    sql"""insert into tasks (tenant_id, project_id, title, due_on, recurrence, priority, assignee_id)
          values ($tenantId, $projectId, $title, $dueOn, $recurrence, $priority, $assigneeId)
          returning id, title, status, recurrence""".query[Task].unique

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
    sql"""select recurrence, due_on, project_id, title, assignee_id, priority from tasks
          where id = $taskId and tenant_id = $tenantId and status <> 'cancelled'"""
      .query[(Option[String], Option[LocalDate], Option[UUID], String, Option[UUID], String)]
      .option
      .flatMap {
        case None => Option.empty[Option[UUID]].pure[ConnectionIO]
        case Some((rec, dueOn, projId, title, assignee, prio)) =>
          for {
            _ <-
              sql"update tasks set status = 'done', completed_at = now() where id = $taskId and tenant_id = $tenantId".update.run
            next <- rec match {
              case Some(freq) =>
                val nd = dueOn.map(d => TaskService.nextDue(d, freq))
                sql"""insert into tasks (tenant_id, project_id, title, due_on, recurrence, assignee_id, priority)
                      values ($tenantId, $projId, $title, $nd, $freq, $assignee, $prio) returning id"""
                  .query[UUID]
                  .unique
                  .map(id => Some(Some(id)))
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
      assigneeId: Option[UUID]
  ): ConnectionIO[Option[TaskRow]] =
    sql"""update tasks set project_id = $projectId, title = $title, due_on = $dueOn, recurrence = $recurrence,
            priority = $priority, assignee_id = $assigneeId
          where id = $taskId and tenant_id = $tenantId and status <> 'cancelled'
          returning id, project_id, title, status, due_on, recurrence, priority, assignee_id"""
      .query[TaskRow]
      .option

  def cancel(taskId: UUID, tenantId: UUID): ConnectionIO[Int] =
    sql"update tasks set status = 'cancelled' where id = $taskId and tenant_id = $tenantId and status <> 'cancelled'".update.run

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
