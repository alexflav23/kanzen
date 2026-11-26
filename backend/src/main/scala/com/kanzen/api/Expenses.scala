package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.events.Events
import com.kanzen.finance.{BudgetRepo, BudgetRow, Expense, ExpenseRepo, ExpenseService}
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

/** F17 — budgets, expenses & approvals, strictly tenant-scoped and audited via `MutationBoundary`. */
object Expenses {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class ExpenseView(
      id: UUID,
      payee: Option[String],
      amountMinor: Long,
      currency: String,
      status: String,
      deductible: Boolean,
      vatReclaimable: Boolean
  )
  final case class SubmitReq(
      payee: Option[String],
      description: Option[String],
      amountMinor: Long,
      currency: String,
      propertyId: Option[UUID],
      categoryId: Option[UUID],
      deductible: Option[Boolean],
      vatReclaimable: Option[Boolean],
      taxCategory: Option[String]
  )

  private def view(e: Expense): ExpenseView =
    ExpenseView(e.id, e.payee, e.amountMinor, e.currency, e.status, e.deductible, e.vatReclaimable)

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to expenses"))
  private val needsPrincipal: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "approval_threshold", "over-threshold approval requires the Principal"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "No such expense."))
  private def badReq(msg: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", msg))

  private def expPayload(e: Expense): Json =
    Json.obj("payee" -> e.payee.asJson, "amountMinor" -> e.amountMinor.asJson, "currency" -> e.currency.asJson)

  def submit(xa: Transactor[IO], p: Principal, req: SubmitReq): IO[Out[ExpenseView]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("expense:create")))
        MutationBoundary.deny[ApiError, ExpenseView](
          p,
          "expense.submit",
          "expense",
          detail = Json.obj("amountMinor" -> req.amountMinor.asJson, "currency" -> req.currency.asJson),
          err = forbidden
        )
      else
        MutationBoundary
          .auditedResult(p, "expense.submit", "expense")(
            ExpenseRepo.submit(
              p.userId,
              p.tenantId,
              req.payee,
              req.description,
              req.amountMinor,
              req.currency,
              req.propertyId,
              req.categoryId,
              req.deductible.getOrElse(false),
              req.vatReclaimable.getOrElse(false),
              req.taxCategory,
              p.userId
            )
          )(
            targetIdOf = e => Some(e.id),
            detailOf = expPayload,
            emitEventOf = e => Some((Events.Expense.Submitted, e.id, req.propertyId, expPayload(e)))
          )
          .map(e => Right(view(e)): Out[ExpenseView])
    }
    tx.transact(xa)
  }

  def list(xa: Transactor[IO], p: Principal, status: Option[String]): IO[Out[List[ExpenseView]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("expense:view"))) (Left(forbidden): Out[List[ExpenseView]]).pure[ConnectionIO]
      else ExpenseRepo.list(p.tenantId, status).map(es => Right(es.map(view)): Out[List[ExpenseView]])
    }
    tx.transact(xa)
  }

  private def decide(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      actionKey: String,
      action: (UUID, UUID, UUID) => ConnectionIO[Int],
      eventType: String
  ): IO[Out[ExpenseView]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exp <- ExpenseRepo.get(id, p.tenantId)
      res <- exp match {
        case None =>
          if (!authz.can(Actions.byKey("expense:approve")))
            MutationBoundary.deny[ApiError, ExpenseView](p, actionKey, "expense", Some(id), err = forbidden)
          else (Left(notFound): Out[ExpenseView]).pure[ConnectionIO]
        case Some(e) =>
          val detail = expPayload(e)
          if (!authz.can(Actions.byKey("expense:approve")))
            MutationBoundary.deny[ApiError, ExpenseView](p, actionKey, "expense", Some(id), detail, forbidden)
          else if (ExpenseService.needsApproval(e.amountMinor, e.currency) && p.role != "principal")
            MutationBoundary.deny[ApiError, ExpenseView](p, actionKey, "expense", Some(id), detail, needsPrincipal)
          else
            MutationBoundary
              .audited(
                p,
                actionKey,
                "expense",
                Some(id),
                detail,
                emitEvent = Some((eventType, None, detail))
              )(action(id, p.tenantId, p.userId) *> ExpenseRepo.get(id, p.tenantId))
              .map(_.map(view).toRight(notFound))
      }
    } yield res
    tx.transact(xa)
  }

  def approve(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[ExpenseView]] =
    decide(xa, p, id, "expense.approve", ExpenseRepo.approve, Events.Expense.Approved)
  def reject(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[ExpenseView]] =
    decide(xa, p, id, "expense.reject", ExpenseRepo.reject, Events.Expense.Rejected)

  final case class BudgetView(
      id: UUID,
      propertyId: Option[UUID],
      propertyName: Option[String],
      categoryId: Option[UUID],
      categoryName: Option[String],
      period: String,
      amountMinor: Long,
      actualMinor: Long,
      currency: String
  )
  final case class CreateBudgetReq(
      propertyId: Option[UUID],
      categoryId: Option[UUID],
      period: String,
      amountMinor: Long,
      currency: String
  )
  final case class DeletedResp(deleted: UUID)

  private def bView(b: BudgetRow): BudgetView =
    BudgetView(
      b.id,
      b.propertyId,
      b.propertyName,
      b.categoryId,
      b.categoryName,
      b.period,
      b.amountMinor,
      b.actualMinor,
      b.currency
    )

  def listBudgets(xa: Transactor[IO], p: Principal): IO[Out[List[BudgetView]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("expense:view"))) (Left(forbidden): Out[List[BudgetView]]).pure[ConnectionIO]
      else BudgetRepo.list(p.tenantId).map(bs => Right(bs.map(bView)): Out[List[BudgetView]])
    }
    tx.transact(xa)
  }

  def createBudget(xa: Transactor[IO], p: Principal, req: CreateBudgetReq): IO[Out[BudgetView]] = {
    if (!BudgetRepo.validPeriod(req.period)) IO.pure(Left(badReq("period must be monthly, quarterly or annually")))
    else if (req.amountMinor <= 0) IO.pure(Left(badReq("budget amount must be positive")))
    else {
      val detail = Json.obj(
        "period" -> req.period.asJson,
        "amountMinor" -> req.amountMinor.asJson,
        "currency" -> req.currency.asJson
      )
      val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
        if (!authz.can(Actions.byKey("expense:create")))
          MutationBoundary.deny[ApiError, BudgetView](p, "budget.create", "budget", detail = detail, err = forbidden)
        else
          MutationBoundary
            .auditedResult(p, "budget.create", "budget")(
              for {
                id <- BudgetRepo.create(
                  p.userId,
                  req.propertyId,
                  req.categoryId,
                  req.period,
                  req.amountMinor,
                  req.currency,
                  p.tenantId
                )
                row <- BudgetRepo.find(id, p.tenantId)
              } yield (id, row)
            )(
              targetIdOf = { case (id, _) => Some(id) },
              detailOf = _ => detail
            )
            .map { case (_, row) => row.map(bView).toRight(notFound) }
      }
      tx.transact(xa)
    }
  }

  def deleteBudget(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[DeletedResp]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("expense:create")))
        MutationBoundary.deny[ApiError, DeletedResp](p, "budget.delete", "budget", Some(id), err = forbidden)
      else
        BudgetRepo.softDelete(id, p.tenantId).flatMap { n =>
          if (n == 0) (Left(notFound): Out[DeletedResp]).pure[ConnectionIO]
          else
            MutationBoundary
              .audited(p, "budget.delete", "budget", Some(id))(().pure[ConnectionIO])
              .as(Right(DeletedResp(id)): Out[DeletedResp])
        }
    }
    tx.transact(xa)
  }

  private val err = statusCode.and(jsonBody[ApiError])

  val submitEndpoint: Endpoint[String, SubmitReq, (StatusCode, ApiError), ExpenseView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "expenses")
      .in(jsonBody[SubmitReq])
      .errorOut(err)
      .out(jsonBody[ExpenseView])
      .summary("Submit an expense (Manager+; threshold-routed)")

  val listEndpoint: Endpoint[String, Option[String], (StatusCode, ApiError), List[ExpenseView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "expenses")
      .in(query[Option[String]]("status"))
      .errorOut(err)
      .out(jsonBody[List[ExpenseView]])
      .summary("Expenses (finance read; ?status=)")

  val approveEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), ExpenseView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "expenses" / path[UUID]("id") / "approve")
      .errorOut(err)
      .out(jsonBody[ExpenseView])
      .summary("Approve (over-threshold → Principal)")

  val rejectEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), ExpenseView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "expenses" / path[UUID]("id") / "reject")
      .errorOut(err)
      .out(jsonBody[ExpenseView])
      .summary("Reject (over-threshold → Principal)")

  val budgetsEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[BudgetView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "budgets")
      .errorOut(err)
      .out(jsonBody[List[BudgetView]])
      .summary("Budgets with budget-vs-actual (approved expenses in the period)")

  val createBudgetEndpoint: Endpoint[String, CreateBudgetReq, (StatusCode, ApiError), BudgetView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "budgets")
      .in(jsonBody[CreateBudgetReq])
      .errorOut(err)
      .out(jsonBody[BudgetView])
      .summary("Add a budget (Manager+)")

  val deleteBudgetEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), DeletedResp, Any] =
    sttp.tapir.endpoint.delete
      .securityIn(auth.bearer[String]())
      .in("api" / "budgets" / path[UUID]("id"))
      .errorOut(err)
      .out(jsonBody[DeletedResp])
      .summary("Delete a budget (Manager+)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    submitEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: SubmitReq) => submit(xa, p, r)),
    listEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (s: Option[String]) => list(xa, p, s)),
    approveEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => approve(xa, p, id)),
    rejectEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => reject(xa, p, id)),
    budgetsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => listBudgets(xa, p)),
    createBudgetEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CreateBudgetReq) => createBudget(xa, p, r)),
    deleteBudgetEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => deleteBudget(xa, p, id))
  )

  val endpoints: List[AnyEndpoint] =
    List(
      submitEndpoint,
      listEndpoint,
      approveEndpoint,
      rejectEndpoint,
      budgetsEndpoint,
      createBudgetEndpoint,
      deleteBudgetEndpoint
    )
}
