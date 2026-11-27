package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authorizer, Authz}
import com.kanzen.docs.{Document, DocumentRepo}
import com.kanzen.events.Events
import com.kanzen.people.{LeaveRow, OffboardingItemRow, OffboardingWorkflowRow, PeopleRepo, PeopleService, Person}
import com.kanzen.property.PropertyRepo
import com.kanzen.s3.ObjectStore
import doobie.ConnectionIO
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.{Decoder, Json}
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.time.{Instant, LocalDate}
import java.util.UUID

/** F10 / Issues #20 & #35 — people/HR: roster, profile photo lifecycle, leave request/approval/calendar propagation,
  * offboarding checklists & account deactivation, and `hr_private`-isolated person documents.
  */
object People {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class EmergencyContact(name: String, relation: Option[String], phone: Option[String])
  final case class PersonView(
      id: UUID,
      userId: Option[UUID],
      name: String,
      role: Option[String],
      jurisdiction: Option[String],
      propertyId: Option[UUID],
      permitExpiry: Option[LocalDate],
      reviewDue: Option[LocalDate],
      contractType: Option[String],
      startDate: Option[LocalDate],
      endDate: Option[LocalDate],
      workPermitNo: Option[String],
      emergencyContacts: List[EmergencyContact],
      payrollRef: Option[String],
      notes: Option[String],
      colour: Option[String],
      photoUrl: Option[String] = None,
      status: String = "active"
  )
  final case class PhotoReq(documentId: Option[UUID])
  final case class CreateReq(
      name: String,
      role: Option[String],
      jurisdiction: Option[String],
      userId: Option[UUID],
      propertyId: Option[UUID],
      permitExpiry: Option[LocalDate],
      reviewDue: Option[LocalDate]
  )

  // ---- Leave DTOs ----
  final case class LeaveView(
      id: UUID,
      employmentRecordId: UUID,
      startDate: LocalDate,
      endDate: LocalDate,
      leaveType: String,
      daysCount: BigDecimal,
      notes: Option[String],
      status: String,
      requestedBy: Option[UUID],
      requestedByName: Option[String],
      reviewedBy: Option[UUID],
      reviewedByName: Option[String],
      reviewedAt: Option[Instant],
      reviewNote: Option[String],
      calendarEventId: Option[UUID],
      createdAt: Instant
  )
  final case class SubmitLeaveReq(
      startDate: LocalDate,
      endDate: LocalDate,
      leaveType: String,
      daysCount: Option[BigDecimal] = None,
      notes: Option[String] = None
  )
  final case class ReviewLeaveReq(action: String, note: Option[String] = None)

  // ---- Offboarding DTOs ----
  final case class OffboardingItemView(
      id: UUID,
      workflowId: UUID,
      kind: String,
      title: String,
      targetAssetId: Option[UUID],
      targetAssetTitle: Option[String],
      targetTaskId: Option[UUID],
      targetTaskTitle: Option[String],
      sortOrder: Int,
      completed: Boolean,
      completedBy: Option[UUID],
      completedByName: Option[String],
      completedAt: Option[Instant]
  )
  final case class OffboardingWorkflowView(
      id: UUID,
      employmentRecordId: UUID,
      effectiveDate: LocalDate,
      status: String,
      deactivateAccount: Boolean,
      notes: Option[String],
      initiatedBy: Option[UUID],
      initiatedByName: Option[String],
      completedBy: Option[UUID],
      completedByName: Option[String],
      completedAt: Option[Instant],
      createdAt: Instant,
      items: List[OffboardingItemView]
  )
  final case class InitiateOffboardingReq(
      effectiveDate: LocalDate,
      deactivateAccount: Option[Boolean] = None,
      notes: Option[String] = None,
      customItems: Option[List[String]] = None
  )
  final case class AddOffboardingItemReq(kind: Option[String] = None, title: String)
  final case class ToggleOffboardingItemReq(completed: Boolean)

  // ---- HR Documents DTO ----
  final case class PersonDocumentView(
      id: UUID,
      name: String,
      category: String,
      contentType: Option[String],
      sizeBytes: Option[Long],
      visibility: String,
      role: Option[String],
      url: Option[String],
      expiresInSeconds: Int,
      createdAt: Instant
  )

  private def contacts(j: Json): List[EmergencyContact] =
    Decoder[List[EmergencyContact]].decodeJson(j).getOrElse(Nil)

  private val PHOTO_TTL = 3600
  private val DOC_PRESIGN_TTL = 300

  private def view(p: Person, colours: Map[UUID, String], photos: Map[UUID, String] = Map.empty): PersonView =
    PersonView(
      p.id,
      p.userId,
      p.name,
      p.role,
      p.jurisdiction,
      p.propertyId,
      p.permitExpiry,
      p.reviewDue,
      p.contractType,
      p.startDate,
      p.endDate,
      p.workPermitNo,
      contacts(p.emergencyContacts),
      p.payrollRef,
      p.notes,
      p.userId.flatMap(colours.get),
      p.photoDocumentId.flatMap(photos.get),
      p.status
    )

  private def leaveView(r: LeaveRow): LeaveView =
    LeaveView(
      r.id,
      r.employmentRecordId,
      r.startDate,
      r.endDate,
      r.leaveType,
      r.daysCount,
      r.notes,
      r.status,
      r.requestedBy,
      r.requestedByName,
      r.reviewedBy,
      r.reviewedByName,
      r.reviewedAt,
      r.reviewNote,
      r.calendarEventId,
      r.createdAt
    )

  private def itemView(i: OffboardingItemRow): OffboardingItemView =
    OffboardingItemView(
      i.id,
      i.workflowId,
      i.kind,
      i.title,
      i.targetAssetId,
      i.targetAssetTitle,
      i.targetTaskId,
      i.targetTaskTitle,
      i.sortOrder,
      i.completed,
      i.completedBy,
      i.completedByName,
      i.completedAt
    )

  private def workflowView(w: OffboardingWorkflowRow): OffboardingWorkflowView =
    OffboardingWorkflowView(
      w.id,
      w.employmentRecordId,
      w.effectiveDate,
      w.status,
      w.deactivateAccount,
      w.notes,
      w.initiatedBy,
      w.initiatedByName,
      w.completedBy,
      w.completedByName,
      w.completedAt,
      w.createdAt,
      w.items.map(itemView)
    )

  /** Batch-fetch the F47 identity colour for each unique user_id within `tenantId`. */
  private def colourMap(ids: Set[UUID], tenantId: UUID): ConnectionIO[Map[UUID, String]] =
    if (ids.isEmpty) Map.empty[UUID, String].pure[ConnectionIO]
    else {
      import doobie.util.fragments.in
      val nel = cats.data.NonEmptyList.fromListUnsafe(ids.toList)
      (fr"select id, colour from users where tenant_id = $tenantId and" ++ in(fr"id", nel))
        .query[(UUID, String)]
        .to[List]
        .map(_.collect { case (u, c) if c.nonEmpty => u -> c }.toMap)
    }

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to people"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "No such person."))
  private val leaveNotFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such leave request."))
  private val workflowNotFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such offboarding workflow."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private def conflict(m: String): (StatusCode, ApiError) = (StatusCode.Conflict, ApiError(409, "conflict", m))

  private def scopedSet(p: Principal): ConnectionIO[Set[UUID]] =
    PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)

  private def checkReadablePerson(
      p: Principal,
      authz: Authorizer,
      scoped: Set[UUID],
      personOpt: Option[Person]
  ): Out[Person] =
    if (!authz.can(Actions.byKey("person:view"))) Left(forbidden)
    else
      personOpt match {
        case None => Left(notFound)
        case Some(per) =>
          if (p.role == "staff") {
            if (per.userId.contains(p.userId)) Right(per)
            else Left(forbidden)
          } else if (per.propertyId.forall(scoped.contains)) Right(per)
          else Left(notFound)
      }

  def list(xa: Transactor[IO], p: Principal, store: Option[ObjectStore] = None): IO[Out[List[PersonView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedSet(p)
      rows <-
        if (!authz.can(Actions.byKey("person:view"))) List.empty[Person].pure[ConnectionIO]
        else if (p.role == "staff") PeopleRepo.listForUser(p.userId, p.tenantId)
        else PeopleRepo.list(p.tenantId).map(_.filter(_.propertyId.forall(scoped.contains)))
      colours <- colourMap(rows.flatMap(_.userId).toSet, p.tenantId)
    } yield if (!authz.can(Actions.byKey("person:view"))) Left(forbidden) else Right((rows, colours, authz, scoped))
    tx.transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right((rows, colours, authz, scoped)) =>
        DocumentRepo
          .resolvePhotoUrls(store, xa, p, authz, scoped, rows.flatMap(_.photoDocumentId).toSet, PHOTO_TTL)
          .map(photos => Right(rows.map(view(_, colours, photos))))
    }
  }

  def detail(xa: Transactor[IO], p: Principal, id: UUID, store: Option[ObjectStore] = None): IO[Out[PersonView]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedSet(p)
      person <- PeopleRepo.find(id, p.tenantId)
      colours <- colourMap(person.flatMap(_.userId).toSet, p.tenantId)
    } yield checkReadablePerson(p, authz, scoped, person).map(per => (per, colours, authz, scoped))
    tx.transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right((per, colours, authz, scoped)) =>
        DocumentRepo
          .resolvePhotoUrls(store, xa, p, authz, scoped, per.photoDocumentId.toSet, PHOTO_TTL)
          .map(photos => Right(view(per, colours, photos)))
    }
  }

  def create(xa: Transactor[IO], p: Principal, req: CreateReq): IO[Out[PersonView]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("person:create")))
        MutationBoundary.deny[ApiError, PersonView](
          p,
          "person.create",
          "person",
          detail = Json.obj("name" -> req.name.asJson),
          err = forbidden
        )
      else
        req.propertyId
          .fold(true.pure[ConnectionIO])(pid => PropertyRepo.findProperty(pid, p.tenantId).map(_.isDefined))
          .flatMap {
            case false => (Left(notFound): Out[PersonView]).pure[ConnectionIO]
            case true =>
              MutationBoundary
                .auditedResult(p, "person.create", "person")(
                  PeopleRepo.insert(
                    p.userId,
                    p.tenantId,
                    req.userId,
                    req.name,
                    req.role,
                    req.jurisdiction,
                    req.propertyId,
                    req.permitExpiry,
                    req.reviewDue
                  )
                )(
                  targetIdOf = per => Some(per.id),
                  detailOf = _ => Json.obj("name" -> req.name.asJson, "role" -> req.role.asJson),
                  emitEventOf = per =>
                    Some(
                      (
                        Events.Person.Created,
                        per.id,
                        req.propertyId,
                        Json.obj("name" -> req.name.asJson, "role" -> req.role.asJson)
                      )
                    )
                )
                .flatMap(per => colourMap(per.userId.toSet, p.tenantId).map(c => Right(view(per, c)): Out[PersonView]))
          }
    }
    tx.transact(xa)
  }

  def expiring(
      xa: Transactor[IO],
      p: Principal,
      days: Int,
      store: Option[ObjectStore] = None
  ): IO[Out[List[PersonView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedSet(p)
      rows <-
        if (authz.can(Actions.byKey("person:view"))) PeopleRepo.expiringPermits(p.tenantId, days)
        else List.empty[Person].pure[ConnectionIO]
      colours <- colourMap(rows.flatMap(_.userId).toSet, p.tenantId)
    } yield
      if (!authz.can(Actions.byKey("person:view"))) Left(forbidden)
      else {
        val visible = rows.filter(per =>
          if (p.role == "staff") per.userId.contains(p.userId) else per.propertyId.forall(scoped.contains)
        )
        Right((visible, colours, authz, scoped))
      }
    tx.transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right((visible, colours, authz, scoped)) =>
        DocumentRepo
          .resolvePhotoUrls(store, xa, p, authz, scoped, visible.flatMap(_.photoDocumentId).toSet, PHOTO_TTL)
          .map(photos => Right(visible.map(view(_, colours, photos))))
    }
  }

  def setPhoto(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      req: PhotoReq,
      store: Option[ObjectStore] = None
  ): IO[Out[PersonView]] = {
    val tx: ConnectionIO[Out[Unit]] = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedSet(p)
      person <- PeopleRepo.find(id, p.tenantId)
      docOk <- req.documentId.fold(true.pure[ConnectionIO]) { did =>
        DocumentRepo.find(did, p.tenantId).map(_.exists(d => DocumentRepo.canAccessDocument(p, authz, scoped, d)))
      }
      res <- person match {
        case None => (Left(notFound): Out[Unit]).pure[ConnectionIO]
        case Some(per) =>
          val isSelf = per.userId.contains(p.userId)
          val canEdit = isSelf || (authz.can(Actions.byKey("person:create")) && per.propertyId.forall(scoped.contains))
          if (!canEdit)
            MutationBoundary.deny[ApiError, Unit](
              p,
              "person.photo",
              "person",
              Some(id),
              Json.obj("documentId" -> req.documentId.asJson),
              forbidden
            )
          else if (!docOk)
            (Left(badReq("Document not found.")): Out[Unit]).pure[ConnectionIO]
          else
            MutationBoundary
              .audited(
                p,
                "person.photo",
                "person",
                Some(id),
                Json.obj("documentId" -> req.documentId.asJson)
              )(PeopleRepo.setPhoto(id, p.tenantId, req.documentId).void)
              .map(Right(_): Out[Unit])
      }
    } yield res
    tx.transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right(()) => detail(xa, p, id, store)
    }
  }

  def deletePhoto(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      store: Option[ObjectStore] = None
  ): IO[Out[PersonView]] = {
    val tx: ConnectionIO[Out[Unit]] = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedSet(p)
      person <- PeopleRepo.find(id, p.tenantId)
      res <- person match {
        case None => (Left(notFound): Out[Unit]).pure[ConnectionIO]
        case Some(per) =>
          val isSelf = per.userId.contains(p.userId)
          val canEdit = isSelf || (authz.can(Actions.byKey("person:edit")) && per.propertyId.forall(scoped.contains))
          if (!canEdit)
            MutationBoundary.deny[ApiError, Unit](
              p,
              "person.photo.delete",
              "person",
              Some(id),
              err = forbidden
            )
          else
            MutationBoundary
              .audited(p, "person.photo.delete", "person", Some(id))(
                PeopleRepo.setPhoto(id, p.tenantId, None).void
              )
              .map(Right(_): Out[Unit])
      }
    } yield res
    tx.transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right(()) => detail(xa, p, id, store)
    }
  }

  // ---- Leave endpoints logic (#20) --------------------------------------------------------------

  def listLeave(xa: Transactor[IO], p: Principal, personId: UUID): IO[Out[List[LeaveView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedSet(p)
      person <- PeopleRepo.find(personId, p.tenantId)
      res <- checkReadablePerson(p, authz, scoped, person) match {
        case Left(e) => (Left(e): Out[List[LeaveView]]).pure[ConnectionIO]
        case Right(per) =>
          PeopleRepo.listLeave(per.id, p.tenantId).map(rs => Right(rs.map(leaveView)): Out[List[LeaveView]])
      }
    } yield res
    tx.transact(xa)
  }

  def submitLeave(xa: Transactor[IO], p: Principal, personId: UUID, req: SubmitLeaveReq): IO[Out[LeaveView]] = {
    val ltype = req.leaveType.trim.toLowerCase
    if (!PeopleService.ValidLeaveTypes.contains(ltype))
      IO.pure(Left(badReq(s"leaveType must be one of ${PeopleService.ValidLeaveTypes.toList.sorted.mkString(", ")}")))
    else
      PeopleService.computeLeaveDays(req.startDate, req.endDate, req.daysCount) match {
        case Left(msg) => IO.pure(Left(badReq(msg)))
        case Right(days) =>
          val tx: ConnectionIO[Out[LeaveView]] = for {
            authz <- Authz.forUser(p.userId, p.role, p.tenantId)
            scoped <- scopedSet(p)
            person <- PeopleRepo.find(personId, p.tenantId)
            res <- person match {
              case None => (Left(notFound): Out[LeaveView]).pure[ConnectionIO]
              case Some(per) =>
                val isSelf = per.userId.contains(p.userId)
                val canManage = authz.can(Actions.byKey("person:edit")) && per.propertyId.forall(scoped.contains)
                if (!authz.can(Actions.byKey("person:view")) || (!isSelf && !canManage))
                  if (p.role != "staff" && !per.propertyId.forall(scoped.contains))
                    (Left(notFound): Out[LeaveView]).pure[ConnectionIO]
                  else
                    MutationBoundary.deny[ApiError, LeaveView](
                      p,
                      "person.leave.request",
                      "person",
                      Some(personId),
                      Json.obj("leaveType" -> ltype.asJson, "startDate" -> req.startDate.toString.asJson),
                      forbidden
                    )
                else {
                  val cleanNotes = req.notes.map(_.trim).filter(_.nonEmpty)
                  MutationBoundary
                    .auditedResult(p, "person.leave.request", "person")(
                      PeopleRepo.insertLeave(
                        p.tenantId,
                        per.id,
                        req.startDate,
                        req.endDate,
                        ltype,
                        days,
                        cleanNotes,
                        p.userId
                      )
                    )(
                      targetIdOf = _ => Some(per.id),
                      detailOf = lr =>
                        Json.obj(
                          "leaveId" -> lr.id.asJson,
                          "leaveType" -> lr.leaveType.asJson,
                          "startDate" -> lr.startDate.toString.asJson,
                          "endDate" -> lr.endDate.toString.asJson,
                          "daysCount" -> lr.daysCount.asJson
                        )
                    )
                    .map(lr => Right(leaveView(lr)): Out[LeaveView])
                }
            }
          } yield res
          tx.transact(xa)
      }
  }

  def reviewLeave(
      xa: Transactor[IO],
      p: Principal,
      personId: UUID,
      leaveId: UUID,
      req: ReviewLeaveReq
  ): IO[Out[LeaveView]] = {
    val tx: ConnectionIO[Out[LeaveView]] = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedSet(p)
      person <- PeopleRepo.find(personId, p.tenantId)
      leaveOpt <- PeopleRepo.findLeave(personId, leaveId, p.tenantId)
      res <- person match {
        case None => (Left(notFound): Out[LeaveView]).pure[ConnectionIO]
        case Some(per) if p.role != "staff" && !per.propertyId.forall(scoped.contains) =>
          (Left(notFound): Out[LeaveView]).pure[ConnectionIO]
        case Some(per) =>
          val isSelf = per.userId.contains(p.userId)
          val canApprove = authz.can(Actions.byKey("person:edit")) && per.propertyId.forall(scoped.contains)
          leaveOpt match {
            case None =>
              if (!canApprove && !isSelf)
                MutationBoundary.deny[ApiError, LeaveView](
                  p,
                  "person.leave.review",
                  "person",
                  Some(personId),
                  Json.obj("leaveId" -> leaveId.asJson, "action" -> req.action.asJson),
                  forbidden
                )
              else (Left(leaveNotFound): Out[LeaveView]).pure[ConnectionIO]
            case Some(lr) =>
              PeopleService.validateLeaveTransition(lr.status, req.action, canApprove, isSelf) match {
                case Left((403, msg)) =>
                  MutationBoundary.deny[ApiError, LeaveView](
                    p,
                    s"person.leave.${req.action.trim.toLowerCase}",
                    "person",
                    Some(personId),
                    Json.obj("leaveId" -> leaveId.asJson, "action" -> req.action.asJson),
                    (StatusCode.Forbidden, ApiError(403, "forbidden", msg))
                  )
                case Left((409, msg)) => (Left(conflict(msg)): Out[LeaveView]).pure[ConnectionIO]
                case Left((_, msg)) => (Left(badReq(msg)): Out[LeaveView]).pure[ConnectionIO]
                case Right(nextStatus) =>
                  MutationBoundary
                    .auditedResult(p, s"person.leave.$nextStatus", "person")(
                      PeopleRepo.applyLeaveDecision(p.tenantId, per, lr, nextStatus, p.userId, req.note)
                    )(
                      targetIdOf = _ => Some(per.id),
                      detailOf = updated =>
                        Json.obj(
                          "leaveId" -> updated.id.asJson,
                          "status" -> updated.status.asJson,
                          "calendarEventId" -> updated.calendarEventId.asJson,
                          "startDate" -> updated.startDate.toString.asJson,
                          "endDate" -> updated.endDate.toString.asJson
                        ),
                      emitEventOf = updated =>
                        Some(
                          (
                            Events.Person.Updated,
                            per.id,
                            per.propertyId,
                            Json.obj("leaveId" -> updated.id.asJson, "leaveStatus" -> updated.status.asJson)
                          )
                        )
                    )
                    .map(updated => Right(leaveView(updated)): Out[LeaveView])
              }
          }
      }
    } yield res
    tx.transact(xa)
  }

  // ---- Offboarding endpoints logic (#20) --------------------------------------------------------

  def listOffboarding(xa: Transactor[IO], p: Principal, personId: UUID): IO[Out[List[OffboardingWorkflowView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedSet(p)
      person <- PeopleRepo.find(personId, p.tenantId)
      res <- person match {
        case None => (Left(notFound): Out[List[OffboardingWorkflowView]]).pure[ConnectionIO]
        case Some(per) =>
          if (!authz.can(Actions.byKey("person:edit")))
            (Left(forbidden): Out[List[OffboardingWorkflowView]]).pure[ConnectionIO]
          else if (!per.propertyId.forall(scoped.contains))
            (Left(notFound): Out[List[OffboardingWorkflowView]]).pure[ConnectionIO]
          else
            PeopleRepo
              .listOffboarding(per.id, p.tenantId)
              .map(ws => Right(ws.map(workflowView)): Out[List[OffboardingWorkflowView]])
      }
    } yield res
    tx.transact(xa)
  }

  def initiateOffboarding(
      xa: Transactor[IO],
      p: Principal,
      personId: UUID,
      req: InitiateOffboardingReq
  ): IO[Out[OffboardingWorkflowView]] = {
    val tx: ConnectionIO[Out[OffboardingWorkflowView]] = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedSet(p)
      person <- PeopleRepo.find(personId, p.tenantId)
      existing <- PeopleRepo.listOffboarding(personId, p.tenantId)
      res <- person match {
        case None =>
          if (!authz.can(Actions.byKey("person:edit")))
            MutationBoundary.deny[ApiError, OffboardingWorkflowView](
              p,
              "person.offboarding.initiate",
              "person",
              Some(personId),
              err = forbidden
            )
          else (Left(notFound): Out[OffboardingWorkflowView]).pure[ConnectionIO]
        case Some(per) =>
          if (!authz.can(Actions.byKey("person:edit")))
            MutationBoundary.deny[ApiError, OffboardingWorkflowView](
              p,
              "person.offboarding.initiate",
              "person",
              Some(personId),
              err = forbidden
            )
          else if (!per.propertyId.forall(scoped.contains))
            (Left(notFound): Out[OffboardingWorkflowView]).pure[ConnectionIO]
          else if (existing.exists(_.status == "in_progress"))
            (Left(conflict("An offboarding workflow is already in progress for this person.")): Out[
              OffboardingWorkflowView
            ]).pure[ConnectionIO]
          else {
            val deact = req.deactivateAccount.getOrElse(true)
            MutationBoundary
              .auditedResult(p, "person.offboarding.initiate", "person")(
                PeopleRepo.initiateOffboarding(
                  p.tenantId,
                  per,
                  req.effectiveDate,
                  deact,
                  req.notes,
                  req.customItems.getOrElse(Nil),
                  p.userId
                )
              )(
                targetIdOf = _ => Some(per.id),
                detailOf = wf =>
                  Json.obj(
                    "workflowId" -> wf.id.asJson,
                    "effectiveDate" -> wf.effectiveDate.toString.asJson,
                    "deactivateAccount" -> wf.deactivateAccount.asJson,
                    "itemCount" -> wf.items.size.asJson
                  ),
                emitEventOf = wf =>
                  Some(
                    (
                      Events.Person.Updated,
                      per.id,
                      per.propertyId,
                      Json.obj("offboardingId" -> wf.id.asJson, "status" -> wf.status.asJson)
                    )
                  )
              )
              .map(wf => Right(workflowView(wf)): Out[OffboardingWorkflowView])
          }
      }
    } yield res
    tx.transact(xa)
  }

  def addOffboardingItem(
      xa: Transactor[IO],
      p: Principal,
      personId: UUID,
      wfId: UUID,
      req: AddOffboardingItemReq
  ): IO[Out[OffboardingWorkflowView]] = {
    val kind = req.kind.map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("custom")
    if (!PeopleService.ValidOffboardingItemKinds.contains(kind))
      IO.pure(Left(badReq(s"Invalid item kind '$kind'.")))
    else if (req.title.trim.isEmpty)
      IO.pure(Left(badReq("Item title is required.")))
    else {
      val tx: ConnectionIO[Out[OffboardingWorkflowView]] = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        scoped <- scopedSet(p)
        person <- PeopleRepo.find(personId, p.tenantId)
        res <- person match {
          case None => (Left(notFound): Out[OffboardingWorkflowView]).pure[ConnectionIO]
          case Some(per) if !authz.can(Actions.byKey("person:edit")) =>
            MutationBoundary.deny[ApiError, OffboardingWorkflowView](
              p,
              "person.offboarding.add_item",
              "person",
              Some(personId),
              err = forbidden
            )
          case Some(per) if !per.propertyId.forall(scoped.contains) =>
            (Left(notFound): Out[OffboardingWorkflowView]).pure[ConnectionIO]
          case Some(per) =>
            PeopleRepo.addOffboardingItem(p.tenantId, per.id, wfId, kind, req.title).flatMap {
              case None => (Left(workflowNotFound): Out[OffboardingWorkflowView]).pure[ConnectionIO]
              case Some(wf) =>
                MutationBoundary
                  .audited(
                    p,
                    "person.offboarding.add_item",
                    "person",
                    Some(per.id),
                    Json.obj("workflowId" -> wfId.asJson, "kind" -> kind.asJson, "title" -> req.title.trim.asJson)
                  )(wf.pure[ConnectionIO])
                  .map(w => Right(workflowView(w)): Out[OffboardingWorkflowView])
            }
        }
      } yield res
      tx.transact(xa)
    }
  }

  def toggleOffboardingItem(
      xa: Transactor[IO],
      p: Principal,
      personId: UUID,
      wfId: UUID,
      itemId: UUID,
      req: ToggleOffboardingItemReq
  ): IO[Out[OffboardingWorkflowView]] = {
    val tx: ConnectionIO[Out[OffboardingWorkflowView]] = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedSet(p)
      person <- PeopleRepo.find(personId, p.tenantId)
      res <- person match {
        case None => (Left(notFound): Out[OffboardingWorkflowView]).pure[ConnectionIO]
        case Some(_) if !authz.can(Actions.byKey("person:edit")) =>
          MutationBoundary.deny[ApiError, OffboardingWorkflowView](
            p,
            "person.offboarding.item",
            "person",
            Some(personId),
            Json.obj("workflowId" -> wfId.asJson, "itemId" -> itemId.asJson),
            forbidden
          )
        case Some(per) if !per.propertyId.forall(scoped.contains) =>
          (Left(notFound): Out[OffboardingWorkflowView]).pure[ConnectionIO]
        case Some(per) =>
          PeopleRepo.findOffboarding(per.id, wfId, p.tenantId).flatMap {
            case None => (Left(workflowNotFound): Out[OffboardingWorkflowView]).pure[ConnectionIO]
            case Some(wf) if wf.status != "in_progress" =>
              (Left(conflict(s"Offboarding workflow is already ${wf.status}.")): Out[OffboardingWorkflowView])
                .pure[ConnectionIO]
            case Some(_) =>
              PeopleRepo
                .setOffboardingItemCompleted(p.tenantId, per, wfId, itemId, req.completed, p.userId)
                .flatMap {
                  case None => (Left(workflowNotFound): Out[OffboardingWorkflowView]).pure[ConnectionIO]
                  case Some(updated) =>
                    MutationBoundary
                      .audited(
                        p,
                        "person.offboarding.item",
                        "person",
                        Some(per.id),
                        Json.obj(
                          "workflowId" -> wfId.asJson,
                          "itemId" -> itemId.asJson,
                          "completed" -> req.completed.asJson
                        )
                      )(updated.pure[ConnectionIO])
                      .map(w => Right(workflowView(w)): Out[OffboardingWorkflowView])
                }
          }
      }
    } yield res
    tx.transact(xa)
  }

  def completeOffboarding(
      xa: Transactor[IO],
      p: Principal,
      personId: UUID,
      wfId: UUID
  ): IO[Out[OffboardingWorkflowView]] = {
    val tx: ConnectionIO[Out[OffboardingWorkflowView]] = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedSet(p)
      person <- PeopleRepo.find(personId, p.tenantId)
      res <- person match {
        case None => (Left(notFound): Out[OffboardingWorkflowView]).pure[ConnectionIO]
        case Some(_) if !authz.can(Actions.byKey("person:edit")) =>
          MutationBoundary.deny[ApiError, OffboardingWorkflowView](
            p,
            "person.offboarding.complete",
            "person",
            Some(personId),
            Json.obj("workflowId" -> wfId.asJson),
            forbidden
          )
        case Some(per) if !per.propertyId.forall(scoped.contains) =>
          (Left(notFound): Out[OffboardingWorkflowView]).pure[ConnectionIO]
        case Some(per) =>
          PeopleRepo.findOffboarding(per.id, wfId, p.tenantId).flatMap {
            case None => (Left(workflowNotFound): Out[OffboardingWorkflowView]).pure[ConnectionIO]
            case Some(wf) =>
              PeopleService.validateOffboardingCompletion(wf.status, wf.items.map(_.completed)) match {
                case Left((409, msg)) => (Left(conflict(msg)): Out[OffboardingWorkflowView]).pure[ConnectionIO]
                case Left((_, msg)) => (Left(badReq(msg)): Out[OffboardingWorkflowView]).pure[ConnectionIO]
                case Right(()) =>
                  MutationBoundary
                    .auditedResult(p, "person.offboarding.complete", "person")(
                      PeopleRepo.completeOffboarding(p.tenantId, per, wf, p.userId)
                    )(
                      targetIdOf = _ => Some(per.id),
                      detailOf = completed =>
                        Json.obj(
                          "workflowId" -> completed.id.asJson,
                          "effectiveDate" -> completed.effectiveDate.toString.asJson,
                          "deactivateAccount" -> completed.deactivateAccount.asJson,
                          "deactivatedUserId" -> (if (completed.deactivateAccount) per.userId else None).asJson
                        ),
                      emitEventOf = completed =>
                        Some(
                          (
                            Events.Person.Updated,
                            per.id,
                            per.propertyId,
                            Json.obj("offboardingId" -> completed.id.asJson, "status" -> "completed".asJson)
                          )
                        )
                    )
                    .map(completed => Right(workflowView(completed)): Out[OffboardingWorkflowView])
              }
          }
      }
    } yield res
    tx.transact(xa)
  }

  // ---- HR Documents endpoint (`hr_private` isolated) (#20) --------------------------------------

  def personDocuments(
      xa: Transactor[IO],
      p: Principal,
      personId: UUID,
      store: Option[ObjectStore] = None
  ): IO[Out[List[PersonDocumentView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedSet(p)
      person <- PeopleRepo.find(personId, p.tenantId)
      docs <-
        if (person.isDefined) DocumentRepo.documentsForWithRole("person", personId, p.tenantId)
        else List.empty[(Document, Option[String])].pure[ConnectionIO]
    } yield checkReadablePerson(p, authz, scoped, person).flatMap { per =>
      val isSelf = per.userId.contains(p.userId)
      if (!authz.can(Actions.byKey("document:view")) && !isSelf) Left(forbidden)
      else {
        val visibleDocs = docs.filter { case (d, _) => DocumentRepo.canAccessDocument(p, authz, scoped, d) }
        Right(visibleDocs)
      }
    }

    tx.transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right(docs) =>
        docs
          .traverse { case (d, linkRole) =>
            val urlIo: IO[Option[String]] = (store, d.s3Key) match {
              case (Some(st), Some(key)) if key.nonEmpty =>
                st.exists(key).flatMap {
                  case true => st.presignGet(key, DOC_PRESIGN_TTL).map(Some(_))
                  case false => IO.pure(None)
                }
              case _ => IO.pure(None)
            }
            urlIo.map { urlOpt =>
              PersonDocumentView(
                d.id,
                d.name,
                d.category,
                d.contentType,
                d.sizeBytes,
                d.visibility,
                linkRole,
                urlOpt,
                DOC_PRESIGN_TTL,
                d.createdAt
              )
            }
          }
          .map(Right(_): Out[List[PersonDocumentView]])
    }
  }

  // ---- Tapir endpoints --------------------------------------------------------------------------
  private val err = statusCode.and(jsonBody[ApiError])

  val listEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[PersonView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "people")
      .errorOut(err)
      .out(jsonBody[List[PersonView]])
      .summary("The team roster (Staff see only themselves)")

  val expiringEndpoint: Endpoint[String, Int, (StatusCode, ApiError), List[PersonView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "people" / "expiring")
      .in(query[Int]("days").default(60))
      .errorOut(err)
      .out(jsonBody[List[PersonView]])
      .summary("People with a permit expiring within N days")

  val detailEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), PersonView, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "people" / path[UUID]("id"))
      .errorOut(err)
      .out(jsonBody[PersonView])
      .summary("A person's record")

  val createEndpoint: Endpoint[String, CreateReq, (StatusCode, ApiError), PersonView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "people")
      .in(jsonBody[CreateReq])
      .errorOut(err)
      .out(jsonBody[PersonView])
      .summary("Add a person (Manager+)")

  val photoEndpoint: Endpoint[String, (UUID, PhotoReq), (StatusCode, ApiError), PersonView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "people" / path[UUID]("id") / "photo")
      .in(jsonBody[PhotoReq])
      .errorOut(err)
      .out(jsonBody[PersonView])
      .summary("Set or clear a person's profile avatar photo (Manager+ or self)")

  val deletePhotoEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), PersonView, Any] =
    sttp.tapir.endpoint.delete
      .securityIn(auth.bearer[String]())
      .in("api" / "people" / path[UUID]("id") / "photo")
      .errorOut(err)
      .out(jsonBody[PersonView])
      .summary("Remove a person's profile avatar photo (Manager+ or self)")

  val listLeaveEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), List[LeaveView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "people" / path[UUID]("id") / "leave")
      .errorOut(err)
      .out(jsonBody[List[LeaveView]])
      .summary("Leave requests for a person (Manager+ in scope or self)")

  val submitLeaveEndpoint: Endpoint[String, (UUID, SubmitLeaveReq), (StatusCode, ApiError), LeaveView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "people" / path[UUID]("id") / "leave")
      .in(jsonBody[SubmitLeaveReq])
      .errorOut(err)
      .out(jsonBody[LeaveView])
      .summary("Submit a leave request (Manager+ in scope or self)")

  val reviewLeaveEndpoint: Endpoint[String, (UUID, UUID, ReviewLeaveReq), (StatusCode, ApiError), LeaveView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "people" / path[UUID]("id") / "leave" / path[UUID]("leaveId") / "review")
      .in(jsonBody[ReviewLeaveReq])
      .errorOut(err)
      .out(jsonBody[LeaveView])
      .summary("Approve, reject, or cancel a leave request (propagates/removes calendar event)")

  val listOffboardingEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), List[OffboardingWorkflowView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "people" / path[UUID]("id") / "offboarding")
      .errorOut(err)
      .out(jsonBody[List[OffboardingWorkflowView]])
      .summary("Offboarding workflows & checklists for a person (Manager+)")

  val initiateOffboardingEndpoint
      : Endpoint[String, (UUID, InitiateOffboardingReq), (StatusCode, ApiError), OffboardingWorkflowView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "people" / path[UUID]("id") / "offboarding")
      .in(jsonBody[InitiateOffboardingReq])
      .errorOut(err)
      .out(jsonBody[OffboardingWorkflowView])
      .summary("Initiate offboarding with auto-populated asset, task & access checklist (Manager+)")

  val addOffboardingItemEndpoint
      : Endpoint[String, (UUID, UUID, AddOffboardingItemReq), (StatusCode, ApiError), OffboardingWorkflowView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "people" / path[UUID]("id") / "offboarding" / path[UUID]("wfId") / "items")
      .in(jsonBody[AddOffboardingItemReq])
      .errorOut(err)
      .out(jsonBody[OffboardingWorkflowView])
      .summary("Add a checklist item to an in-progress offboarding workflow (Manager+)")

  val toggleOffboardingItemEndpoint: Endpoint[
    String,
    (UUID, UUID, UUID, ToggleOffboardingItemReq),
    (StatusCode, ApiError),
    OffboardingWorkflowView,
    Any
  ] =
    sttp.tapir.endpoint.patch
      .securityIn(auth.bearer[String]())
      .in("api" / "people" / path[UUID]("id") / "offboarding" / path[UUID]("wfId") / "items" / path[UUID]("itemId"))
      .in(jsonBody[ToggleOffboardingItemReq])
      .errorOut(err)
      .out(jsonBody[OffboardingWorkflowView])
      .summary("Complete or reopen an offboarding checklist item (Manager+)")

  val completeOffboardingEndpoint
      : Endpoint[String, (UUID, UUID), (StatusCode, ApiError), OffboardingWorkflowView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "people" / path[UUID]("id") / "offboarding" / path[UUID]("wfId") / "complete")
      .errorOut(err)
      .out(jsonBody[OffboardingWorkflowView])
      .summary("Complete offboarding: mark former, revoke devices & optionally deactivate user (Manager+)")

  val personDocumentsEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), List[PersonDocumentView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "people" / path[UUID]("id") / "documents")
      .errorOut(err)
      .out(jsonBody[List[PersonDocumentView]])
      .summary("Documents attached to a person (hr_private strictly isolated to person:admin / Principal)")

  def serverEndpoints(
      a: Auth,
      xa: Transactor[IO],
      store: Option[ObjectStore] = None
  ): List[ServerEndpoint[Any, IO]] = List(
    listEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => list(xa, p, store)),
    expiringEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (days: Int) => expiring(xa, p, days, store)),
    detailEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => detail(xa, p, id, store)),
    createEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateReq) => create(xa, p, r)),
    photoEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => setPhoto(xa, p, id, r, store) }),
    deletePhotoEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => deletePhoto(xa, p, id, store)),
    listLeaveEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => listLeave(xa, p, id)),
    submitLeaveEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => submitLeave(xa, p, id, r) }),
    reviewLeaveEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, lid, r) => reviewLeave(xa, p, id, lid, r) }),
    listOffboardingEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => listOffboarding(xa, p, id)),
    initiateOffboardingEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => initiateOffboarding(xa, p, id, r) }),
    addOffboardingItemEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, wfId, r) => addOffboardingItem(xa, p, id, wfId, r) }),
    toggleOffboardingItemEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, wfId, itemId, r) => toggleOffboardingItem(xa, p, id, wfId, itemId, r) }),
    completeOffboardingEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, wfId) => completeOffboarding(xa, p, id, wfId) }),
    personDocumentsEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => personDocuments(xa, p, id, store))
  )

  val endpoints: List[AnyEndpoint] = List(
    listEndpoint,
    expiringEndpoint,
    detailEndpoint,
    createEndpoint,
    photoEndpoint,
    deletePhotoEndpoint,
    listLeaveEndpoint,
    submitLeaveEndpoint,
    reviewLeaveEndpoint,
    listOffboardingEndpoint,
    initiateOffboardingEndpoint,
    addOffboardingItemEndpoint,
    toggleOffboardingItemEndpoint,
    completeOffboardingEndpoint,
    personDocumentsEndpoint
  )
}
