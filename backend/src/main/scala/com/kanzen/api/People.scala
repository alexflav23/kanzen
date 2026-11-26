package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.docs.DocumentRepo
import com.kanzen.events.Events
import com.kanzen.people.{PeopleRepo, Person}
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

import java.time.LocalDate
import java.util.UUID

/** F10 — people/HR. Principal admin; Manager writes (HR ops); Staff read their **own** record only (own-only enforced
  * server-side). Manager/Principal see the roster, scoped by property and `p.tenantId`.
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
      photoUrl: Option[String] = None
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

  private def contacts(j: Json): List[EmergencyContact] =
    Decoder[List[EmergencyContact]].decodeJson(j).getOrElse(Nil)

  private val PHOTO_TTL = 3600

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
      p.photoDocumentId.flatMap(photos.get)
    )

  /** Batch-resolve presigned avatar URLs for any person rows carrying a `photoDocumentId`. */
  private def photoUrlMap(
      store: Option[ObjectStore],
      xa: Transactor[IO],
      tenantId: UUID,
      docIds: Set[UUID]
  ): IO[Map[UUID, String]] =
    (store, cats.data.NonEmptyList.fromList(docIds.toList)) match {
      case (Some(st), Some(nel)) =>
        import doobie.util.fragments.in
        (fr"select id, s3_key from documents where tenant_id = $tenantId and deleted_at is null and s3_key is not null and" ++ in(
          fr"id",
          nel
        ))
          .query[(UUID, String)]
          .to[List]
          .transact(xa)
          .flatMap(_.traverse { case (did, key) => st.presignGet(key, PHOTO_TTL).map(did -> _) }.map(_.toMap))
      case _ => IO.pure(Map.empty)
    }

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

  private def scopedSet(p: Principal): ConnectionIO[Set[UUID]] =
    PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)

  def list(xa: Transactor[IO], p: Principal, store: Option[ObjectStore] = None): IO[Out[List[PersonView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedSet(p)
      rows <-
        if (!authz.can(Actions.byKey("person:view"))) List.empty[Person].pure[ConnectionIO]
        else if (p.role == "staff") PeopleRepo.listForUser(p.userId, p.tenantId)
        else PeopleRepo.list(p.tenantId).map(_.filter(_.propertyId.forall(scoped.contains)))
      colours <- colourMap(rows.flatMap(_.userId).toSet, p.tenantId)
    } yield if (!authz.can(Actions.byKey("person:view"))) Left(forbidden) else Right((rows, colours))
    tx.transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right((rows, colours)) =>
        photoUrlMap(store, xa, p.tenantId, rows.flatMap(_.photoDocumentId).toSet)
          .map(photos => Right(rows.map(view(_, colours, photos))))
    }
  }

  def detail(xa: Transactor[IO], p: Principal, id: UUID, store: Option[ObjectStore] = None): IO[Out[PersonView]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedSet(p)
      person <- PeopleRepo.find(id, p.tenantId)
      colours <- colourMap(person.flatMap(_.userId).toSet, p.tenantId)
    } yield
      if (!authz.can(Actions.byKey("person:view"))) Left(forbidden)
      else
        person match {
          case None => Left(notFound)
          case Some(per) =>
            if (p.role == "staff") {
              if (per.userId.contains(p.userId)) Right((per, colours))
              else Left(forbidden) // other staff records denied (AC3)
            } else if (per.propertyId.forall(scoped.contains)) Right((per, colours))
            else Left(notFound) // out of scope — no leak
        }
    tx.transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right((per, colours)) =>
        photoUrlMap(store, xa, p.tenantId, per.photoDocumentId.toSet)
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
        Right((visible, colours))
      }
    tx.transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right((visible, colours)) =>
        photoUrlMap(store, xa, p.tenantId, visible.flatMap(_.photoDocumentId).toSet)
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
      docOk <- req.documentId.fold(true.pure[ConnectionIO])(did => DocumentRepo.find(did, p.tenantId).map(_.isDefined))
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
            (Left((StatusCode.BadRequest, ApiError(400, "bad_request", "Document not found."))): Out[Unit])
              .pure[ConnectionIO]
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

  // ---- endpoints ----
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
      .serverLogic(p => { case (id, r) => setPhoto(xa, p, id, r, store) })
  )

  val endpoints: List[AnyEndpoint] = List(listEndpoint, expiringEndpoint, detailEndpoint, createEndpoint, photoEndpoint)
}
