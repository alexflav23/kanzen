package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Action, Actions, Authz}
import com.kanzen.events.Events
import com.kanzen.lists.{ListItem, ListRepo, ShoppingList}
import com.kanzen.people.{AssigneeScope, PeopleRepo}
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

/** F08 — shopping lists + items. Staff propose (non-recurring proposals need approval); Manager/Principal manage +
  * approve. Items carry a buy URL (never a payment). Strictly scoped to `p.tenantId`.
  */
object Lists {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class ListView(
      id: UUID,
      name: String,
      vendor: Option[String],
      propertyId: Option[UUID],
      `type`: String,
      cycle: Option[String],
      nextOrder: Option[LocalDate],
      status: String,
      priority: String,
      assigneeId: Option[UUID]
  )
  final case class ItemView(
      id: UUID,
      name: String,
      qty: Int,
      status: String,
      recurring: Boolean,
      url: Option[String],
      category: Option[String],
      note: Option[String],
      estPriceMinor: Option[Long],
      currency: Option[String],
      addedBy: Option[String],
      substituteFor: Option[UUID]
  )
  final case class CreateListReq(name: String, vendor: Option[String], propertyId: Option[UUID])
  final case class EditListReq(
      name: String,
      vendor: Option[String],
      propertyId: Option[UUID],
      cycle: Option[String],
      nextOrder: Option[LocalDate],
      `type`: String,
      priority: Option[String] = None,
      assigneeId: Option[UUID] = None
  )

  // accepted priority levels (urgent → low); anything else normalises to normal
  private val priorities = Set("urgent", "high", "normal", "low")
  private def normPriority(p: Option[String]): String = p.map(_.toLowerCase).filter(priorities).getOrElse("normal")
  final case class AddItemReq(
      name: String,
      qty: Option[Int],
      recurring: Option[Boolean],
      url: Option[String],
      category: Option[String] = None,
      note: Option[String] = None,
      estPriceMinor: Option[Long] = None,
      substituteFor: Option[UUID] = None
  )

  private def lv(l: ShoppingList): ListView =
    ListView(l.id, l.name, l.vendor, l.propertyId, l.`type`, l.cycle, l.nextOrder, l.status, l.priority, l.assigneeId)
  private def iv(i: ListItem): ItemView =
    ItemView(
      i.id,
      i.name,
      i.qty,
      i.status,
      i.recurring,
      i.url,
      i.category,
      i.note,
      i.estPriceMinor,
      i.currency,
      i.addedBy,
      i.substituteFor
    )

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to lists"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "No such list item."))

  private val viewA = Actions.byKey("list:view")
  private val editA = Actions.byKey("list:edit")
  private val createA = Actions.byKey("list:create")
  private val approveA = Actions.byKey("list:approve")
  private val orderA = Actions.byKey("list:order")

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

  // Staff are scoped to runs assigned to them (or unassigned in their property); Manager/Principal see all.
  private def staffScope(p: Principal): ConnectionIO[Option[AssigneeScope]] =
    if (p.role == "staff") PeopleRepo.assigneeScope(p.userId, p.tenantId)
    else Option.empty[AssigneeScope].pure[ConnectionIO]

  def lists(xa: Transactor[IO], p: Principal): IO[Out[List[ListView]]] =
    read(p, staffScope(p).flatMap(sc => ListRepo.lists(p.tenantId, sc)).map(_.map(lv))).transact(xa)

  def createList(xa: Transactor[IO], p: Principal, r: CreateListReq): IO[Out[ListView]] =
    write(
      p,
      "list.create",
      "list",
      deniedDetail = Json.obj("name" -> r.name.asJson),
      action = createA
    )(
      r.propertyId
        .fold(true.pure[ConnectionIO])(pid => PropertyRepo.findProperty(pid, p.tenantId).map(_.isDefined))
        .flatMap {
          case false => (Left(notFound): Out[ListView]).pure[ConnectionIO]
          case true =>
            MutationBoundary
              .auditedResult(p, "list.create", "list")(
                ListRepo
                  .createList(p.tenantId, r.propertyId, r.name, r.vendor)
                  .map(id =>
                    ListView(id, r.name, r.vendor, r.propertyId, "grocery", None, None, "active", "normal", None)
                  )
              )(
                targetIdOf = v => Some(v.id),
                detailOf = v => Json.obj("name" -> v.name.asJson, "vendor" -> v.vendor.asJson),
                emitEventOf =
                  v => Some((Events.ListItem.ListCreated, v.id, r.propertyId, Json.obj("name" -> r.name.asJson)))
              )
              .map(Right(_): Out[ListView])
        }
    ).transact(xa)

  /** Reconfigure a list (Manager+). */
  def update(xa: Transactor[IO], p: Principal, listId: UUID, r: EditListReq): IO[Out[ListView]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exists <- ListRepo.listExists(listId, p.tenantId)
      res <-
        if (!authz.can(editA))
          MutationBoundary.deny[ApiError, ListView](
            p,
            "list.update",
            "list",
            Some(listId),
            Json.obj("name" -> r.name.asJson),
            forbidden
          )
        else if (!exists) (Left(notFound): Out[ListView]).pure[ConnectionIO]
        else {
          val pr = normPriority(r.priority)
          MutationBoundary
            .audited(
              p,
              "list.update",
              "list",
              Some(listId),
              Json.obj("name" -> r.name.asJson, "type" -> r.`type`.asJson, "priority" -> pr.asJson)
            )(
              ListRepo
                .update(
                  listId,
                  r.name,
                  r.propertyId,
                  r.vendor,
                  r.cycle,
                  r.nextOrder,
                  r.`type`,
                  pr,
                  r.assigneeId,
                  p.tenantId
                )
                .as(
                  ListView(
                    listId,
                    r.name,
                    r.vendor,
                    r.propertyId,
                    r.`type`,
                    r.cycle,
                    r.nextOrder,
                    "active",
                    pr,
                    r.assigneeId
                  )
                )
            )
            .map(Right(_): Out[ListView])
        }
    } yield res
    tx.transact(xa)
  }

  def items(xa: Transactor[IO], p: Principal, listId: UUID): IO[Out[List[ItemView]]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        if (!a.can(viewA)) (Left(forbidden): Out[List[ItemView]]).pure[ConnectionIO]
        else
          ListRepo.listExists(listId, p.tenantId).flatMap {
            case false => (Left(notFound): Out[List[ItemView]]).pure[ConnectionIO]
            case true => ListRepo.items(listId, p.tenantId).map(is => Right(is.map(iv)): Out[List[ItemView]])
          }
      }
      .transact(xa)

  /** Add an item; a Staff-proposed non-recurring item lands as needs_approval. */
  def addItem(xa: Transactor[IO], p: Principal, listId: UUID, r: AddItemReq): IO[Out[ItemView]] =
    write(
      p,
      "list_item.add",
      "list",
      Some(listId),
      Json.obj("name" -> r.name.asJson)
    )(
      ListRepo.listExists(listId, p.tenantId).flatMap {
        case false => (Left(notFound): Out[ItemView]).pure[ConnectionIO]
        case true =>
          MutationBoundary
            .auditedResult(p, "list_item.add", "list_item")(
              ListRepo
                .addItem(
                  listId,
                  r.name,
                  r.qty.getOrElse(1),
                  r.recurring.getOrElse(false),
                  r.url,
                  r.category,
                  r.note,
                  r.estPriceMinor,
                  Some(p.userId),
                  p.role == "staff",
                  r.substituteFor,
                  p.tenantId
                )
                .map(iv)
            )(
              targetIdOf = i => Some(i.id),
              detailOf = i => Json.obj("listId" -> listId.asJson, "name" -> i.name.asJson, "status" -> i.status.asJson)
            )
            .map(Right(_): Out[ItemView])
      }
    ).transact(xa)

  /** Approve/decline — Manager/Principal only (Staff can't approve their own proposals). */
  private def decide(
      xa: Transactor[IO],
      p: Principal,
      itemId: UUID,
      auditAction: String,
      op: (UUID, UUID) => ConnectionIO[Int]
  ): IO[Out[Unit]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exists <- ListRepo.itemExists(itemId, p.tenantId)
      res <-
        if (!authz.can(approveA) || p.role == "staff")
          MutationBoundary.deny[ApiError, Unit](p, auditAction, "list_item", Some(itemId), err = forbidden)
        else if (!exists) (Left(notFound): Out[Unit]).pure[ConnectionIO]
        else
          MutationBoundary
            .audited(p, auditAction, "list_item", Some(itemId))(op(itemId, p.tenantId).void)
            .map(Right(_): Out[Unit])
    } yield res
    tx.transact(xa)
  }

  def approve(xa: Transactor[IO], p: Principal, itemId: UUID): IO[Out[Unit]] =
    decide(xa, p, itemId, "list_item.approve", ListRepo.approve)
  def decline(xa: Transactor[IO], p: Principal, itemId: UUID): IO[Out[Unit]] =
    decide(xa, p, itemId, "list_item.decline", ListRepo.decline)

  /** Place the order — rolls next-order forward by the list's cycle (Manager+). */
  def placeOrder(xa: Transactor[IO], p: Principal, listId: UUID): IO[Out[Unit]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exists <- ListRepo.listExists(listId, p.tenantId)
      res <-
        if (!authz.can(orderA))
          MutationBoundary.deny[ApiError, Unit](p, "list.order", "list", Some(listId), err = forbidden)
        else if (!exists) (Left(notFound): Out[Unit]).pure[ConnectionIO]
        else
          MutationBoundary
            .audited(
              p,
              "list.order",
              "list",
              Some(listId),
              emitEvent = Some((Events.ListItem.Ordered, None, Json.obj()))
            )(ListRepo.placeOrder(listId, p.tenantId).void)
            .map(Right(_): Out[Unit])
    } yield res
    tx.transact(xa)
  }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val listsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "lists")
    .errorOut(err)
    .out(jsonBody[List[ListView]])
    .summary("Shopping lists")
  val createListEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "lists")
    .in(jsonBody[CreateListReq])
    .errorOut(err)
    .out(jsonBody[ListView])
    .summary("Create a list")
  val editListEndpoint = sttp.tapir.endpoint.patch
    .securityIn(bearer)
    .in("api" / "lists" / path[UUID]("id"))
    .in(jsonBody[EditListReq])
    .errorOut(err)
    .out(jsonBody[ListView])
    .summary("Reconfigure a list — property/vendor/cycle/next-order (Manager+)")
  val itemsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "lists" / path[UUID]("id") / "items")
    .errorOut(err)
    .out(jsonBody[List[ItemView]])
    .summary("List items")
  val addItemEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "lists" / path[UUID]("id") / "items")
    .in(jsonBody[AddItemReq])
    .errorOut(err)
    .out(jsonBody[ItemView])
    .summary("Propose/add an item")
  val approveEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "list-items" / path[UUID]("id") / "approve")
    .errorOut(err)
    .out(jsonBody[Unit])
    .summary("Approve an item (Manager+)")
  val declineEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "list-items" / path[UUID]("id") / "decline")
    .errorOut(err)
    .out(jsonBody[Unit])
    .summary("Decline an item (Manager+)")
  val placeOrderEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "lists" / path[UUID]("id") / "order")
    .errorOut(err)
    .out(jsonBody[Unit])
    .summary("Place the order — roll the cycle forward (Manager+)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    listsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => lists(xa, p)),
    createListEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CreateListReq) => createList(xa, p, r)),
    editListEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => update(xa, p, id, r) }),
    itemsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => items(xa, p, id)),
    addItemEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => addItem(xa, p, id, r) }),
    approveEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => approve(xa, p, id)),
    declineEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => decline(xa, p, id)),
    placeOrderEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => placeOrder(xa, p, id))
  )

  val endpoints: List[AnyEndpoint] =
    List(
      listsEndpoint,
      createListEndpoint,
      editListEndpoint,
      itemsEndpoint,
      addItemEndpoint,
      approveEndpoint,
      declineEndpoint,
      placeOrderEndpoint
    )
}
