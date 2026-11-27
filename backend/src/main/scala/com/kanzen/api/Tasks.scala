package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.asset.AssetRepo
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Action, Actions, Authz}
import com.kanzen.calendar.{CalendarTimezone, RRuleEngine}
import com.kanzen.events.{DomainWriter, Events, Subject}
import com.kanzen.people.{AssigneeScope, PeopleRepo}
import com.kanzen.property.PropertyRepo
import com.kanzen.tasks.{TaskLink, TaskProject, TaskRepo, TaskRow}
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

import java.time.{LocalDate, ZoneOffset}
import java.util.UUID

/** F06 / Issue #34 — native tasks + projects with RFC 5545 `RRULE` + `this | future | series` editing/cancellations. */
object Tasks {
  private type Out[A] = Either[(StatusCode, ApiError), A]
  private val SCOPES = Set("this", "future", "series")

  final case class ProjectView(id: UUID, name: String, propertyId: Option[UUID])
  final case class LinkView(targetType: String, targetId: UUID, label: String)
  final case class TaskView(
      id: UUID,
      projectId: Option[UUID],
      title: String,
      status: String,
      dueOn: Option[LocalDate],
      recurrence: Option[String],
      priority: String,
      assigneeId: Option[UUID],
      links: List[LinkView],
      rrule: Option[String] = None,
      exdates: List[String] = Nil,
      timeZone: String = "Europe/London",
      recurrenceMasterId: Option[UUID] = None
  )
  final case class CreateProjectReq(name: String, propertyId: Option[UUID])
  final case class CreateTaskReq(
      projectId: UUID,
      title: String,
      dueOn: Option[LocalDate],
      recurrence: Option[String],
      priority: Option[String] = None,
      assigneeId: Option[UUID] = None,
      propertyId: Option[UUID] = None,
      assetIds: Option[List[UUID]] = None,
      rrule: Option[String] = None,
      exdates: Option[List[String]] = None,
      timeZone: Option[String] = None
  )
  final case class UpdateTaskReq(
      projectId: UUID,
      title: String,
      dueOn: Option[LocalDate],
      recurrence: Option[String],
      priority: Option[String] = None,
      assigneeId: Option[UUID] = None,
      rrule: Option[String] = None,
      exdates: Option[List[String]] = None,
      timeZone: Option[String] = None,
      scope: Option[String] = None,
      occurrenceOn: Option[LocalDate] = None
  )
  final case class LinkReq(targetType: String, targetId: UUID)
  final case class CompleteResult(completed: UUID, nextTaskId: Option[UUID])

  private def lkv(l: TaskLink): LinkView = LinkView(l.targetType, l.targetId, l.label)

  private val priorities = Set("urgent", "high", "normal", "low")
  private def normPriority(p: Option[String]): String = p.map(_.toLowerCase).filter(priorities).getOrElse("normal")

  private def pv(p: TaskProject): ProjectView = ProjectView(p.id, p.name, p.propertyId)
  private def tv(t: TaskRow, links: List[LinkView] = Nil): TaskView =
    TaskView(
      id = t.id,
      projectId = t.projectId,
      title = t.title,
      status = t.status,
      dueOn = t.dueOn,
      recurrence = t.recurrence,
      priority = t.priority,
      assigneeId = t.assigneeId,
      links = links,
      rrule = t.rrule,
      exdates = t.exdates,
      timeZone = t.timeZone,
      recurrenceMasterId = t.recurrenceMasterId
    )

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to tasks"))
  private val notFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such task or project."))
  private def badReq(m: String): (StatusCode, ApiError) =
    (StatusCode.BadRequest, ApiError(400, "bad_request", m))

  private val viewA = Actions.byKey("task:view")
  private val editA = Actions.byKey("task:edit")
  private val createA = Actions.byKey("task:create")

  private def validateRecurrenceAndRRule(
      recOpt: Option[String],
      rruleOpt: Option[String]
  ): Either[(StatusCode, ApiError), Option[String]] = {
    val rawToCheck = rruleOpt.map(_.trim).filter(_.nonEmpty).orElse(recOpt.map(_.trim).filter(_.nonEmpty))
    rawToCheck match {
      case None => Right(None)
      case Some(raw) =>
        RRuleEngine.fromLegacyOrRRule(raw).left.map(badReq).map(parsed => Some(RRuleEngine.format(parsed)))
    }
  }

  private def read[A](p: Principal, q: ConnectionIO[A]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(a => if (a.can(viewA)) q.map(Right(_): Out[A]) else (Left(forbidden): Out[A]).pure[ConnectionIO])

  private def write[A](
      p: Principal,
      auditAction: String,
      targetType: String,
      deniedDetail: Json = Json.obj(),
      action: Action = editA
  )(q: ConnectionIO[Out[A]]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(a =>
        if (a.can(action)) q
        else MutationBoundary.deny(p, auditAction, targetType, None, deniedDetail, forbidden)
      )

  def projects(xa: Transactor[IO], p: Principal): IO[Out[List[ProjectView]]] =
    read(p, TaskRepo.listProjects(p.tenantId).map(_.map(pv))).transact(xa)

  def createProject(xa: Transactor[IO], p: Principal, r: CreateProjectReq): IO[Out[ProjectView]] =
    write(
      p,
      "task_project.create",
      "task_project",
      Json.obj("name" -> r.name.asJson),
      action = createA
    )(
      r.propertyId
        .fold(true.pure[ConnectionIO])(pid => PropertyRepo.findProperty(pid, p.tenantId).map(_.isDefined))
        .flatMap {
          case false => (Left(notFound): Out[ProjectView]).pure[ConnectionIO]
          case true =>
            MutationBoundary
              .auditedResult(p, "task_project.create", "task_project")(
                TaskRepo
                  .createProject(r.name, r.propertyId, p.tenantId)
                  .flatMap(id =>
                    TaskRepo
                      .listProjects(p.tenantId)
                      .map(_.find(_.id == id).map(pv).getOrElse(ProjectView(id, r.name, r.propertyId)))
                  )
              )(
                targetIdOf = v => Some(v.id),
                detailOf = v => Json.obj("name" -> v.name.asJson, "propertyId" -> v.propertyId.asJson)
              )
              .map(Right(_): Out[ProjectView])
        }
    ).transact(xa)

  private def staffScope(p: Principal): ConnectionIO[Option[AssigneeScope]] =
    if (p.role == "staff") PeopleRepo.assigneeScope(p.userId, p.tenantId)
    else Option.empty[AssigneeScope].pure[ConnectionIO]

  def list(xa: Transactor[IO], p: Principal, project: Option[UUID]): IO[Out[List[TaskView]]] =
    read(
      p,
      for {
        sc <- staffScope(p)
        rows <- TaskRepo.listTasks(p.tenantId, project, sc)
        links <- TaskRepo.linksFor(rows.map(_.id), p.tenantId)
      } yield rows.map(t => tv(t, links.getOrElse(t.id, Nil).map(lkv)))
    ).transact(xa)

  def create(xa: Transactor[IO], p: Principal, r: CreateTaskReq): IO[Out[TaskView]] =
    if (r.timeZone.exists(tz => !CalendarTimezone.isValidZoneId(tz)))
      IO.pure(Left(badReq("invalid IANA timezone")))
    else
      validateRecurrenceAndRRule(r.recurrence, r.rrule) match {
        case Left(err) => IO.pure(Left(err))
        case Right(validRRule) =>
          val tz = r.timeZone.map(t => CalendarTimezone.validZone(t).getId).getOrElse("Europe/London")
          val exs = r.exdates.getOrElse(Nil).map(_.trim).filter(_.nonEmpty).distinct
          val effectiveRec = r.recurrence.filter(_.trim.nonEmpty).orElse(validRRule)
          write(
            p,
            "task.create",
            "task",
            Json.obj("title" -> r.title.asJson),
            action = createA
          )(
            TaskRepo.projectExists(r.projectId, p.tenantId).flatMap {
              case false => (Left(notFound): Out[TaskView]).pure[ConnectionIO]
              case true =>
                DomainWriter
                  .writeForPrincipal(
                    p = p,
                    action = "task.create",
                    eventType = Events.Task.Created,
                    propertyId = r.propertyId
                  )(
                    for {
                      t <- TaskRepo.createTask(
                        tenantId = p.tenantId,
                        projectId = r.projectId,
                        title = r.title,
                        dueOn = r.dueOn,
                        recurrence = effectiveRec,
                        priority = normPriority(r.priority),
                        assigneeId = r.assigneeId,
                        rrule = validRRule,
                        exdates = exs,
                        timeZone = tz
                      )
                      _ <- r.propertyId.traverse_(pid =>
                        PropertyRepo.findProperty(pid, p.tenantId).flatMap {
                          case Some(_) => TaskRepo.addLink(t.id, "property", pid, p.tenantId).void
                          case None => ().pure[ConnectionIO]
                        }
                      )
                      _ <- r.assetIds
                        .getOrElse(Nil)
                        .traverse_(aid =>
                          AssetRepo.exists(aid, p.tenantId).flatMap {
                            case true => TaskRepo.addLink(t.id, "asset", aid, p.tenantId).void
                            case false => ().pure[ConnectionIO]
                          }
                        )
                      links <- TaskRepo.linksFor(List(t.id), p.tenantId)
                    } yield TaskView(
                      id = t.id,
                      projectId = Some(r.projectId),
                      title = t.title,
                      status = t.status,
                      dueOn = r.dueOn,
                      recurrence = effectiveRec,
                      priority = normPriority(r.priority),
                      assigneeId = r.assigneeId,
                      links = links.getOrElse(t.id, Nil).map(lkv),
                      rrule = validRRule,
                      exdates = exs,
                      timeZone = tz
                    )
                  )(
                    subjectOf = tv => Subject("task", tv.id),
                    payloadOf = tv =>
                      Json.obj(
                        "title" -> tv.title.asJson,
                        "assigneeId" -> tv.assigneeId.asJson,
                        "priority" -> tv.priority.asJson,
                        "rrule" -> tv.rrule.asJson
                      )
                  )
                  .map(Right(_): Out[TaskView])
            }
          ).transact(xa)
      }

  def addLink(xa: Transactor[IO], p: Principal, id: UUID, r: LinkReq): IO[Out[Unit]] =
    scopedWrite[Out[Unit]](p, id, "task.add_link")(
      {
        val targetOk: ConnectionIO[Boolean] = r.targetType match {
          case "asset" => AssetRepo.exists(r.targetId, p.tenantId)
          case "property" => PropertyRepo.findProperty(r.targetId, p.tenantId).map(_.isDefined)
          case _ => false.pure[ConnectionIO]
        }
        targetOk.flatMap {
          case false => (Left(notFound): Out[Unit]).pure[ConnectionIO]
          case true =>
            MutationBoundary
              .audited(
                p,
                "task.add_link",
                "task",
                Some(id),
                Json.obj("targetType" -> r.targetType.asJson, "targetId" -> r.targetId.asJson)
              )(TaskRepo.addLink(id, r.targetType, r.targetId, p.tenantId).void)
              .map(Right(_): Out[Unit])
        }
      }
    ).transact(xa).map(_.flatten)

  def removeLink(xa: Transactor[IO], p: Principal, id: UUID, targetType: String, targetId: UUID): IO[Out[Unit]] =
    scopedWrite[Unit](p, id, "task.remove_link")(
      MutationBoundary
        .audited(
          p,
          "task.remove_link",
          "task",
          Some(id),
          Json.obj("targetType" -> targetType.asJson, "targetId" -> targetId.asJson)
        )(TaskRepo.removeLink(id, targetType, targetId, p.tenantId).void)
    ).transact(xa)

  private def scopedWrite[A](p: Principal, id: UUID, auditAction: String)(
      body: ConnectionIO[A]
  ): ConnectionIO[Out[A]] =
    for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      existsOpt <- TaskRepo.get(id, p.tenantId)
      scope <- staffScope(p)
      inScope <- scope match {
        case Some(sc) => TaskRepo.inScope(id, sc, p.tenantId)
        case None => true.pure[ConnectionIO]
      }
      res <-
        if (!authz.can(editA))
          MutationBoundary.deny[ApiError, A](p, auditAction, "task", Some(id), err = forbidden)
        else if (existsOpt.isEmpty) (Left(notFound): Out[A]).pure[ConnectionIO]
        else if (!inScope)
          MutationBoundary.deny[ApiError, A](p, auditAction, "task", Some(id), err = forbidden)
        else body.map(a => Right(a): Out[A])
    } yield res

  def complete(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[CompleteResult]] =
    scopedWrite(p, id, "task.complete")(doComplete(p, id)).transact(xa)

  def update(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      r: UpdateTaskReq,
      queryScope: Option[String] = None,
      queryOccurrenceOn: Option[LocalDate] = None
  ): IO[Out[TaskView]] = {
    val effScope = queryScope.orElse(r.scope).map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("series")
    val effOccOn = queryOccurrenceOn.orElse(r.occurrenceOn)
    if (!SCOPES.contains(effScope)) IO.pure(Left(badReq(s"scope must be one of ${SCOPES.mkString(", ")}")))
    else if (r.timeZone.exists(tz => !CalendarTimezone.isValidZoneId(tz)))
      IO.pure(Left(badReq("invalid IANA timezone")))
    else
      validateRecurrenceAndRRule(r.recurrence, r.rrule) match {
        case Left(err) => IO.pure(Left(err))
        case Right(validRRule) =>
          scopedWrite[Out[TaskView]](p, id, "task.update")(
            TaskRepo.projectExists(r.projectId, p.tenantId).flatMap {
              case false => (Left(notFound): Out[TaskView]).pure[ConnectionIO]
              case true =>
                TaskRepo.findRow(id, p.tenantId).flatMap {
                  case None => (Left(notFound): Out[TaskView]).pure[ConnectionIO]
                  case Some(existing) =>
                    val effectiveRec = r.recurrence.filter(_.trim.nonEmpty).orElse(validRRule)
                    val performOp: ConnectionIO[Option[TaskView]] = effScope match {
                      case "this" if existing.rrule.isDefined || existing.recurrence.isDefined =>
                        val occDate = effOccOn.orElse(existing.dueOn).getOrElse(LocalDate.now())
                        for {
                          _ <- TaskRepo.appendExdateAndAdvanceIfAtCurrent(id, p.tenantId, occDate)
                          spawned <- TaskRepo.createTask(
                            tenantId = p.tenantId,
                            projectId = r.projectId,
                            title = r.title,
                            dueOn = r.dueOn.orElse(Some(occDate)),
                            recurrence = None,
                            priority = normPriority(r.priority),
                            assigneeId = r.assigneeId,
                            rrule = None,
                            exdates = Nil,
                            timeZone = r.timeZone.getOrElse(existing.timeZone),
                            recurrenceMasterId = Some(existing.recurrenceMasterId.getOrElse(existing.id)),
                            originalOccurrenceOn = Some(occDate)
                          )
                          spawnedRow <- TaskRepo.findRow(spawned.id, p.tenantId)
                          links <- TaskRepo.linksFor(List(spawned.id), p.tenantId)
                        } yield spawnedRow.map(tr => tv(tr, links.getOrElse(spawned.id, Nil).map(lkv)))

                      case "future" if existing.rrule.isDefined || existing.recurrence.isDefined =>
                        val occDate = effOccOn.orElse(r.dueOn).orElse(existing.dueOn).getOrElse(LocalDate.now())
                        if (existing.dueOn.forall(!occDate.isAfter(_))) {
                          for {
                            row <- TaskRepo.update(
                              id,
                              p.tenantId,
                              r.projectId,
                              r.title,
                              r.dueOn,
                              effectiveRec,
                              normPriority(r.priority),
                              r.assigneeId,
                              validRRule,
                              r.exdates,
                              r.timeZone
                            )
                            links <- TaskRepo.linksFor(List(id), p.tenantId)
                          } yield row.map(tr => tv(tr, links.getOrElse(id, Nil).map(lkv)))
                        } else {
                          val masterRule = existing.rrule.orElse(existing.recurrence).getOrElse("FREQ=WEEKLY")
                          val cutoffInst = occDate.atStartOfDay(ZoneOffset.UTC).toInstant
                          val truncated = RRuleEngine
                            .truncateBefore(masterRule, cutoffInst, allDay = true, ZoneOffset.UTC)
                            .getOrElse(masterRule)
                          for {
                            _ <- TaskRepo.update(
                              existing.id,
                              p.tenantId,
                              existing.projectId.getOrElse(r.projectId),
                              existing.title,
                              existing.dueOn,
                              Some(truncated),
                              existing.priority,
                              existing.assigneeId,
                              Some(truncated),
                              None,
                              Some(existing.timeZone)
                            )
                            spawned <- TaskRepo.createTask(
                              tenantId = p.tenantId,
                              projectId = r.projectId,
                              title = r.title,
                              dueOn = r.dueOn.orElse(Some(occDate)),
                              recurrence = effectiveRec.orElse(existing.recurrence),
                              priority = normPriority(r.priority),
                              assigneeId = r.assigneeId,
                              rrule = validRRule.orElse(existing.rrule),
                              exdates = r.exdates.getOrElse(Nil),
                              timeZone = r.timeZone.getOrElse(existing.timeZone)
                            )
                            spawnedRow <- TaskRepo.findRow(spawned.id, p.tenantId)
                            links <- TaskRepo.linksFor(List(spawned.id), p.tenantId)
                          } yield spawnedRow.map(tr => tv(tr, links.getOrElse(spawned.id, Nil).map(lkv)))
                        }

                      case _ =>
                        for {
                          row <- TaskRepo.update(
                            id,
                            p.tenantId,
                            r.projectId,
                            r.title,
                            r.dueOn,
                            effectiveRec,
                            normPriority(r.priority),
                            r.assigneeId,
                            validRRule,
                            r.exdates,
                            r.timeZone
                          )
                          links <- TaskRepo.linksFor(List(id), p.tenantId)
                        } yield row.map(t => tv(t, links.getOrElse(id, Nil).map(lkv)))
                    }

                    DomainWriter
                      .writeForPrincipal(
                        p = p,
                        action = "task.update",
                        eventType = Events.Task.Updated
                      )(performOp)(
                        subjectOf = _ => Subject("task", id),
                        payloadOf = _ =>
                          Json.obj(
                            "title" -> r.title.asJson,
                            "assigneeId" -> r.assigneeId.asJson,
                            "priority" -> r.priority.asJson,
                            "scope" -> effScope.asJson
                          )
                      )
                      .map {
                        case Some(view) => Right(view): Out[TaskView]
                        case None => Left(notFound): Out[TaskView]
                      }
                }
            }
          ).transact(xa).map(_.flatten)
      }
  }

  def delete(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      scopeOpt: Option[String] = None,
      occurrenceOnOpt: Option[LocalDate] = None
  ): IO[Out[Unit]] = {
    val effScope = scopeOpt.map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("series")
    if (!SCOPES.contains(effScope)) IO.pure(Left(badReq(s"scope must be one of ${SCOPES.mkString(", ")}")))
    else
      scopedWrite[Unit](p, id, "task.cancel")(
        DomainWriter.writeForPrincipal(
          p = p,
          action = "task.cancel",
          eventType = Events.Task.Cancelled
        )(
          TaskRepo.findRow(id, p.tenantId).flatMap {
            case None => ().pure[ConnectionIO]
            case Some(row) =>
              effScope match {
                case "this" if row.rrule.isDefined || row.recurrence.isDefined =>
                  val occDate = occurrenceOnOpt.orElse(row.dueOn).getOrElse(LocalDate.now())
                  TaskRepo.appendExdateAndAdvanceIfAtCurrent(id, p.tenantId, occDate).void
                case "future" if (row.rrule.isDefined || row.recurrence.isDefined) && occurrenceOnOpt.isDefined =>
                  val occDate = occurrenceOnOpt.get
                  if (row.dueOn.forall(!occDate.isAfter(_))) TaskRepo.cancelSeries(id, p.tenantId).void
                  else {
                    val masterRule = row.rrule.orElse(row.recurrence).getOrElse("FREQ=WEEKLY")
                    val truncated = RRuleEngine
                      .truncateBefore(
                        masterRule,
                        occDate.atStartOfDay(ZoneOffset.UTC).toInstant,
                        allDay = true,
                        ZoneOffset.UTC
                      )
                      .getOrElse(masterRule)
                    TaskRepo
                      .update(
                        row.id,
                        p.tenantId,
                        row.projectId.getOrElse(UUID.randomUUID()),
                        row.title,
                        row.dueOn,
                        Some(truncated),
                        row.priority,
                        row.assigneeId,
                        Some(truncated),
                        None,
                        Some(row.timeZone)
                      )
                      .void
                  }
                case _ =>
                  TaskRepo.cancelSeries(row.recurrenceMasterId.getOrElse(id), p.tenantId).void
              }
          }
        )(
          subjectOf = _ => Subject("task", id)
        )
      ).transact(xa)
  }

  private def doComplete(p: Principal, id: UUID): ConnectionIO[CompleteResult] =
    for {
      meta <- TaskRepo.ownerAndTitle(id, p.tenantId)
      title = meta.map(_._2).getOrElse("")
      res <- MutationBoundary.auditedResult(p, "task.complete", "task")(
        TaskRepo.complete(id, p.tenantId).map(next => CompleteResult(id, next))
      )(
        targetIdOf = _ => Some(id),
        detailOf = cr => Json.obj("title" -> title.asJson, "nextTaskId" -> cr.nextTaskId.asJson),
        emitEventOf = _ =>
          Some(
            (
              Events.Task.Completed,
              id,
              None,
              Json.obj("title" -> title.asJson, "completed_by" -> p.email.asJson)
            )
          )
      )
    } yield res

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val projectsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "task-projects")
    .errorOut(err)
    .out(jsonBody[List[ProjectView]])
    .summary("Task projects")
  val createProjectEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "task-projects")
    .in(jsonBody[CreateProjectReq])
    .errorOut(err)
    .out(jsonBody[ProjectView])
    .summary("Create a task project")
  val listEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "tasks")
    .in(query[Option[UUID]]("project"))
    .errorOut(err)
    .out(jsonBody[List[TaskView]])
    .summary("Tasks (optionally by project)")
  val createEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "tasks")
    .in(jsonBody[CreateTaskReq])
    .errorOut(err)
    .out(jsonBody[TaskView])
    .summary("Create a task (supports RFC 5545 RRULE)")
  val completeEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "tasks" / path[UUID]("id") / "complete")
    .errorOut(err)
    .out(jsonBody[CompleteResult])
    .summary("Complete a task (recurring → next occurrence)")
  val updateEndpoint = sttp.tapir.endpoint.patch
    .securityIn(bearer)
    .in("api" / "tasks" / path[UUID]("id"))
    .in(query[Option[String]]("scope"))
    .in(query[Option[LocalDate]]("occurrenceOn"))
    .in(jsonBody[UpdateTaskReq])
    .errorOut(err)
    .out(jsonBody[TaskView])
    .summary("Edit a task or recurring task series (this | future | series)")
  val deleteEndpoint = sttp.tapir.endpoint.delete
    .securityIn(bearer)
    .in("api" / "tasks" / path[UUID]("id"))
    .in(query[Option[String]]("scope"))
    .in(query[Option[LocalDate]]("occurrenceOn"))
    .errorOut(err)
    .out(jsonBody[Unit])
    .summary("Delete a task or recurring occurrence/future/series")
  val addLinkEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "tasks" / path[UUID]("id") / "links")
    .in(jsonBody[LinkReq])
    .errorOut(err)
    .out(jsonBody[Unit])
    .summary("Link a task to an asset/property")
  val removeLinkEndpoint = sttp.tapir.endpoint.delete
    .securityIn(bearer)
    .in("api" / "tasks" / path[UUID]("id") / "links" / path[String]("targetType") / path[UUID]("targetId"))
    .errorOut(err)
    .out(jsonBody[Unit])
    .summary("Unlink a task from an asset/property")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    projectsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => projects(xa, p)),
    createProjectEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CreateProjectReq) => createProject(xa, p, r)),
    listEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (proj: Option[UUID]) => list(xa, p, proj)),
    createEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateTaskReq) => create(xa, p, r)),
    completeEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => complete(xa, p, id)),
    updateEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, qSc, qOcc, r) => update(xa, p, id, r, qSc, qOcc) }),
    deleteEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, qSc, qOcc) => delete(xa, p, id, qSc, qOcc) }),
    addLinkEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => addLink(xa, p, id, r) }),
    removeLinkEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, tt, tid) => removeLink(xa, p, id, tt, tid) })
  )

  val endpoints: List[AnyEndpoint] =
    List(
      projectsEndpoint,
      createProjectEndpoint,
      listEndpoint,
      createEndpoint,
      completeEndpoint,
      updateEndpoint,
      deleteEndpoint,
      addLinkEndpoint,
      removeLinkEndpoint
    )
}
