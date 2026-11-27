package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Action, Actions, Authz}
import com.kanzen.ledger.{GeneralLedger, GlRepo, LedgerPostingCookbook}
import com.kanzen.ledger.LedgerPostingCookbook.{DomainEventCommand, PostingOutcome}
import com.kanzen.wealth.PerformanceService.PerformanceReport
import com.kanzen.wealth.StatementTranslationService.{FxRateUsedView, NativeCurrencyTotal, UnconvertibleComponentView}
import com.kanzen.wealth._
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

import java.time.{Instant, LocalDate}
import java.util.UUID

/** Wave G + M4 (#21, #37) — entities & ownership % DAG, consolidated statements with inter-entity eliminations, TWR
  * performance, illiquid asset valuations, liabilities & margin LTV warnings, accounting period close/lock, and
  * multi-currency net worth. Principal-private and strictly scoped to `p.tenantId`.
  */
object Wealth {
  private type Out[A] = Either[(StatusCode, ApiError), A]
  private val ACCOUNT_TYPES = Set("asset", "liability", "equity", "income", "expense")
  private val LIABILITY_KINDS = Set("mortgage", "term_loan", "credit_line", "margin_loan", "inter_entity_loan")

  final case class EntityView(
      id: UUID,
      name: String,
      kind: String,
      jurisdiction: Option[String],
      baseCurrency: String,
      parentEntityId: Option[UUID],
      ownershipPct: Double = 100.0
  )
  final case class CreateEntityReq(
      name: String,
      kind: String,
      jurisdiction: Option[String],
      baseCurrency: Option[String],
      parentEntityId: Option[UUID],
      ownershipPct: Option[Double] = None
  )
  final case class UpdateEntityReq(
      name: String,
      kind: String,
      jurisdiction: Option[String],
      parentEntityId: Option[UUID],
      ownershipPct: Option[Double] = None
  )
  final case class AccountView(
      id: UUID,
      code: String,
      name: String,
      accountType: String,
      currency: String,
      balanceMinor: Long,
      subkind: Option[String]
  )
  final case class CreateAccountReq(
      entityId: UUID,
      code: String,
      name: String,
      accountType: String,
      currency: Option[String],
      subkind: Option[String]
  )
  final case class SplitReq(
      accountId: UUID,
      amountMinor: Long,
      memo: Option[String],
      interEntityCounterpartyId: Option[UUID] = None
  )
  final case class PostReq(
      entityId: Option[UUID],
      kind: String,
      description: Option[String],
      occurredOn: Option[LocalDate],
      splits: List[SplitReq]
  )
  final case class PostResult(transactionId: UUID, balanced: Boolean)

  final case class BalanceSheet(
      entityId: Option[UUID],
      assetsMinor: Long,
      liabilitiesMinor: Long,
      equityMinor: Long,
      balances: Boolean,
      displayCurrency: String = "GBP",
      ctaTranslationReserveMinor: Long = 0L,
      eliminatedAssetsMinor: Long = 0L,
      eliminatedLiabilitiesMinor: Long = 0L
  )
  final case class IncomeStatement(
      entityId: Option[UUID],
      from: LocalDate,
      to: LocalDate,
      incomeMinor: Long,
      expenseMinor: Long,
      netMinor: Long,
      displayCurrency: String = "GBP",
      eliminatedIncomeMinor: Long = 0L,
      eliminatedExpenseMinor: Long = 0L
  )
  final case class NetWorth(
      entityId: Option[UUID],
      cashAndOtherMinor: Long,
      investmentsMinor: Long,
      assetsMinor: Long,
      liabilitiesMinor: Long,
      netMinor: Long,
      illiquidAssetsMinor: Long = 0L,
      illiquidAssetCount: Int = 0,
      illiquidStaleCount: Int = 0,
      staleQuoteCount: Int = 0,
      illiquidItems: List[IlliquidAssetValuation] = Nil,
      displayCurrency: String = "GBP",
      preferenceCurrency: String = "native",
      fallbackApplied: Boolean = false,
      convertedTotalMinor: Long = 0L,
      nativeBreakdown: List[NativeCurrencyTotal] = Nil,
      fxRatesUsed: List[FxRateUsedView] = Nil,
      unconvertibleComponents: List[UnconvertibleComponentView] = Nil
  )

  // Ownership edges & beneficial ownership (#21)
  final case class UpsertOwnershipEdgeReq(
      parentEntityId: UUID,
      childEntityId: UUID,
      ownershipPct: Double,
      effectiveFrom: Option[LocalDate] = None,
      notes: Option[String] = None
  )
  final case class DeletedEdgeResp(deleted: UUID)

  // Liabilities & Margin LTV (#21)
  final case class CreateLiabilityReq(
      entityId: UUID,
      glAccountId: Option[UUID] = None,
      name: String,
      kind: String,
      currency: Option[String] = None,
      principalOutstandingMinor: Long = 0L,
      creditLimitMinor: Option[Long] = None,
      collateralValueMinor: Option[Long] = None,
      ltvLimitPct: Option[Double] = None,
      ltvWarningPct: Option[Double] = None,
      interestRateBps: Option[Int] = None,
      counterpartyEntityId: Option[UUID] = None
  )
  final case class LiabilityView(
      id: UUID,
      entityId: UUID,
      glAccountId: Option[UUID],
      name: String,
      kind: String,
      currency: String,
      principalOutstandingMinor: Long,
      creditLimitMinor: Option[Long],
      creditUtilizationPct: Option[Double],
      effectiveCollateralMinor: Option[Long],
      currentLtvPct: Option[Double],
      ltvLimitPct: Option[Double],
      ltvWarningPct: Option[Double],
      ltvWarning: Boolean,
      ltvBreached: Boolean,
      marginStatus: String, // "ok" | "approaching_limit" | "breached"
      interestRateBps: Int,
      counterpartyEntityId: Option[UUID],
      createdAt: Instant
  )
  final case class RecordLiabilityRepaymentReq(
      eventKind: Option[String] = None, // "repayment" | "drawdown"
      principalMinor: Long,
      interestMinor: Option[Long] = None,
      occurredOn: Option[LocalDate] = None,
      postToLedger: Option[Boolean] = None,
      memo: Option[String] = None
  )
  final case class LiabilityEventResult(
      liability: LiabilityView,
      repayment: LiabilityRepaymentRecord
  )

  // Accounting period close/lock (#21)
  final case class CreatePeriodLockReq(
      entityId: Option[UUID],
      periodEndDate: LocalDate,
      notes: Option[String] = None
  )
  final case class UnlockPeriodReq(reason: String)

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "Private Wealth is Principal-only"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "not found"))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private def unprocessable(code: String, m: String): (StatusCode, ApiError) =
    (StatusCode.UnprocessableEntity, ApiError(422, code, m))
  private val unbalanced: (StatusCode, ApiError) =
    (StatusCode.UnprocessableEntity, ApiError(422, "unbalanced", "splits must sum to zero (double-entry)"))
  private def periodLocked(through: LocalDate): (StatusCode, ApiError) =
    (
      StatusCode.Conflict,
      ApiError(
        409,
        "period_locked",
        s"Accounting period through $through is closed/locked; unlock with an audit reason before posting."
      )
    )

  private def ev(e: Entity): EntityView =
    EntityView(e.id, e.name, e.kind, e.jurisdiction, e.baseCurrency, e.parentEntityId, e.ownershipPct)
  private def av(a: WealthAccount): AccountView =
    AccountView(a.id, a.code, a.name, a.accountType, a.currency, a.balanceMinor, a.subkind)

  private def round2(v: Double): Double =
    if (v.isNaN || v.isInfinite) 0.0
    else BigDecimal(v).setScale(2, BigDecimal.RoundingMode.HALF_UP).toDouble

  private def toLiabilityView(l: WealthLiability, entityHoldingsMinor: Long): LiabilityView = {
    val creditUtil = l.creditLimitMinor.collect {
      case lim if lim > 0L => round2(l.principalOutstandingMinor.toDouble * 100.0 / lim.toDouble)
    }
    val effCollateral: Option[Long] = l.collateralValueMinor.orElse {
      if (l.kind == "margin_loan" && entityHoldingsMinor > 0L) Some(entityHoldingsMinor) else None
    }
    val curLtv: Option[Double] = effCollateral.collect {
      case col if col > 0L => round2(l.principalOutstandingMinor.toDouble * 100.0 / col.toDouble)
    }
    val warnThreshold = l.ltvWarningPct.orElse(l.ltvLimitPct.map(_ * 0.85))
    val breached = (curLtv, l.ltvLimitPct).mapN(_ >= _).getOrElse(false)
    val warning = !breached && (curLtv, warnThreshold).mapN(_ >= _).getOrElse(false)
    val status =
      if (breached) "breached"
      else if (warning) "approaching_limit"
      else "ok"
    LiabilityView(
      id = l.id,
      entityId = l.entityId,
      glAccountId = l.glAccountId,
      name = l.name,
      kind = l.kind,
      currency = l.currency,
      principalOutstandingMinor = l.principalOutstandingMinor,
      creditLimitMinor = l.creditLimitMinor,
      creditUtilizationPct = creditUtil,
      effectiveCollateralMinor = effCollateral,
      currentLtvPct = curLtv,
      ltvLimitPct = l.ltvLimitPct,
      ltvWarningPct = l.ltvWarningPct,
      ltvWarning = warning,
      ltvBreached = breached,
      marginStatus = status,
      interestRateBps = l.interestRateBps,
      counterpartyEntityId = l.counterpartyEntityId,
      createdAt = l.createdAt
    )
  }

  private val viewA = Actions.byKey("wealth:view")
  private val createA = Actions.byKey("wealth:create")
  private val editA = Actions.byKey("wealth:edit")
  private val deleteA = Actions.byKey("wealth:delete")

  private def principalRead[A](p: Principal)(q: ConnectionIO[A]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(a => if (a.can(viewA)) q.map(Right(_): Out[A]) else (Left(forbidden): Out[A]).pure[ConnectionIO])

  private def principalWrite[A](
      p: Principal,
      action: Action,
      auditAction: String,
      targetType: String,
      targetId: Option[UUID] = None,
      deniedDetail: Json = Json.obj()
  )(q: ConnectionIO[Out[A]]): ConnectionIO[Out[A]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap(a =>
        if (a.can(action)) q
        else MutationBoundary.deny(p, auditAction, targetType, targetId, deniedDetail, forbidden)
      )

  def entities(xa: Transactor[IO], p: Principal): IO[Out[List[EntityView]]] =
    principalRead(p)(WealthRepo.entities(p.userId, p.tenantId).map(_.map(ev))).transact(xa)

  def createEntity(xa: Transactor[IO], p: Principal, r: CreateEntityReq): IO[Out[EntityView]] = {
    val pct = r.ownershipPct.getOrElse(100.0)
    if (r.name.trim.isEmpty) IO.pure(Left(badReq("name required")))
    else if (pct <= 0.0 || pct > 100.0)
      IO.pure(Left(unprocessable("invalid_ownership_pct", "ownershipPct must be in (0, 100]")))
    else
      principalWrite(
        p,
        createA,
        "wealth.entity.create",
        "wealth_entity",
        deniedDetail = Json.obj("name" -> r.name.asJson, "kind" -> r.kind.asJson)
      )(
        r.parentEntityId
          .fold(true.pure[ConnectionIO])(pid => WealthRepo.entityOwnedBy(pid, p.userId, p.tenantId))
          .flatMap {
            case false => (Left(notFound): Out[EntityView]).pure[ConnectionIO]
            case true =>
              val ccy = r.baseCurrency.getOrElse("GBP").trim.toUpperCase
              MutationBoundary
                .auditedResult(p, "wealth.entity.create", "wealth_entity")(
                  WealthRepo
                    .createEntity(p.userId, r.name.trim, r.kind, r.jurisdiction, ccy, r.parentEntityId, p.tenantId, pct)
                    .map(id => EntityView(id, r.name.trim, r.kind, r.jurisdiction, ccy, r.parentEntityId, pct))
                )(
                  targetIdOf = v => Some(v.id),
                  detailOf = v =>
                    Json.obj(
                      "name" -> v.name.asJson,
                      "kind" -> v.kind.asJson,
                      "baseCurrency" -> ccy.asJson,
                      "ownershipPct" -> pct.asJson
                    )
                )
                .map(Right(_): Out[EntityView])
          }
      ).transact(xa)
  }

  def updateEntity(xa: Transactor[IO], p: Principal, id: UUID, r: UpdateEntityReq): IO[Out[EntityView]] = {
    val pct = r.ownershipPct.getOrElse(100.0)
    if (r.name.trim.isEmpty) IO.pure(Left(badReq("name required")))
    else if (r.parentEntityId.contains(id)) IO.pure(Left(badReq("an entity cannot own itself")))
    else if (pct <= 0.0 || pct > 100.0)
      IO.pure(Left(unprocessable("invalid_ownership_pct", "ownershipPct must be in (0, 100]")))
    else {
      principalWrite(
        p,
        editA,
        "wealth.entity.update",
        "wealth_entity",
        Some(id),
        Json.obj("name" -> r.name.asJson)
      )(
        for {
          curOpt <- WealthRepo.findEntity(id, p.userId, p.tenantId)
          parentOk <- r.parentEntityId
            .fold(true.pure[ConnectionIO])(pid => WealthRepo.entityOwnedBy(pid, p.userId, p.tenantId))
          rawEdges <- WealthRepo.rawOwnershipEdges(p.tenantId)
          res <- curOpt match {
            case None => (Left(notFound): Out[EntityView]).pure[ConnectionIO]
            case _ if !parentOk => (Left(notFound): Out[EntityView]).pure[ConnectionIO]
            case Some(cur) =>
              val graphValidation: Either[(String, String), Unit] = r.parentEntityId match {
                case None => Right(())
                case Some(pid) =>
                  val filtered = rawEdges.filterNot { case (oldP, c, _) =>
                    c == id && cur.parentEntityId.contains(oldP)
                  }
                  OwnershipGraph.validateEdge(filtered, pid, id, pct)
              }
              graphValidation match {
                case Left((code, msg)) => (Left(unprocessable(code, msg)): Out[EntityView]).pure[ConnectionIO]
                case Right(()) =>
                  MutationBoundary.audited(
                    p,
                    "wealth.entity.update",
                    "wealth_entity",
                    Some(id),
                    Json.obj("name" -> r.name.asJson, "kind" -> r.kind.asJson, "ownershipPct" -> pct.asJson)
                  )(
                    WealthRepo
                      .updateEntity(
                        id,
                        p.userId,
                        r.name.trim,
                        r.kind,
                        r.jurisdiction,
                        r.parentEntityId,
                        p.tenantId,
                        pct
                      ) *>
                      WealthRepo.findEntity(id, p.userId, p.tenantId).map(_.map(ev).toRight(notFound))
                  )
              }
          }
        } yield res
      ).transact(xa)
    }
  }

  // ---- Ownership Graph & Beneficial Ownership (#21) ----

  def listOwnershipEdges(xa: Transactor[IO], p: Principal): IO[Out[List[OwnershipEdge]]] =
    principalRead(p)(WealthRepo.listOwnershipEdges(p.userId, p.tenantId)).transact(xa)

  def upsertOwnershipEdge(
      xa: Transactor[IO],
      p: Principal,
      r: UpsertOwnershipEdgeReq
  ): IO[Out[OwnershipEdge]] = {
    val effDate = r.effectiveFrom.getOrElse(LocalDate.now())
    principalWrite(
      p,
      editA,
      "wealth.ownership.upsert",
      "entity_ownership_edge",
      deniedDetail = Json.obj(
        "parentEntityId" -> r.parentEntityId.asJson,
        "childEntityId" -> r.childEntityId.asJson,
        "ownershipPct" -> r.ownershipPct.asJson
      )
    )(
      for {
        parentOwned <- WealthRepo.entityOwnedBy(r.parentEntityId, p.userId, p.tenantId)
        childOwned <- WealthRepo.entityOwnedBy(r.childEntityId, p.userId, p.tenantId)
        res <-
          if (!parentOwned || !childOwned) (Left(notFound): Out[OwnershipEdge]).pure[ConnectionIO]
          else
            WealthRepo
              .upsertOwnershipEdge(
                p.userId,
                r.parentEntityId,
                r.childEntityId,
                r.ownershipPct,
                effDate,
                r.notes,
                p.tenantId
              )
              .flatMap {
                case Left((code, msg)) => (Left(unprocessable(code, msg)): Out[OwnershipEdge]).pure[ConnectionIO]
                case Right(edge) =>
                  MutationBoundary
                    .audited(
                      p,
                      "wealth.ownership.upsert",
                      "entity_ownership_edge",
                      Some(edge.id),
                      Json.obj(
                        "parentEntityId" -> edge.parentEntityId.asJson,
                        "childEntityId" -> edge.childEntityId.asJson,
                        "ownershipPct" -> edge.ownershipPct.asJson
                      )
                    )(edge.pure[ConnectionIO])
                    .map(Right(_): Out[OwnershipEdge])
              }
      } yield res
    ).transact(xa)
  }

  def deleteOwnershipEdge(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[DeletedEdgeResp]] =
    principalWrite(p, deleteA, "wealth.ownership.delete", "entity_ownership_edge", Some(id))(
      WealthRepo.deleteOwnershipEdge(id, p.userId, p.tenantId).flatMap {
        case false => (Left(notFound): Out[DeletedEdgeResp]).pure[ConnectionIO]
        case true =>
          MutationBoundary
            .audited(p, "wealth.ownership.delete", "entity_ownership_edge", Some(id))(
              DeletedEdgeResp(id).pure[ConnectionIO]
            )
            .map(Right(_): Out[DeletedEdgeResp])
      }
    ).transact(xa)

  def beneficialOwnership(xa: Transactor[IO], p: Principal): IO[Out[List[BeneficialOwnershipEntry]]] =
    principalRead(p)(
      for {
        ents <- WealthRepo.entities(p.userId, p.tenantId)
        edges <- WealthRepo.rawOwnershipEdges(p.tenantId)
      } yield OwnershipGraph.computeBeneficialOwnership(ents, edges)
    ).transact(xa)

  // ---- Chart of Accounts & Period-Guarded Posting ----

  def accounts(xa: Transactor[IO], p: Principal, entity: Option[UUID]): IO[Out[List[AccountView]]] =
    principalRead(p)(WealthRepo.accounts(p.userId, entity, p.tenantId).map(_.map(av))).transact(xa)

  def createAccount(xa: Transactor[IO], p: Principal, r: CreateAccountReq): IO[Out[AccountView]] =
    if (!ACCOUNT_TYPES.contains(r.accountType))
      IO.pure(Left(badReq(s"type must be one of ${ACCOUNT_TYPES.mkString(", ")}")))
    else
      principalWrite(
        p,
        createA,
        "wealth.account.create",
        "gl_account",
        deniedDetail = Json.obj("entityId" -> r.entityId.asJson, "code" -> r.code.asJson)
      )(
        WealthRepo.entityOwnedBy(r.entityId, p.userId, p.tenantId).flatMap {
          case false => (Left(notFound): Out[AccountView]).pure[ConnectionIO]
          case true =>
            val ccy = r.currency.getOrElse("GBP").trim.toUpperCase
            MutationBoundary
              .auditedResult(p, "wealth.account.create", "gl_account")(
                WealthRepo
                  .createAccount(p.userId, r.entityId, r.code, r.name, r.accountType, ccy, r.subkind, p.tenantId)
                  .map(id => AccountView(id, r.code, r.name, r.accountType, ccy, 0L, r.subkind))
              )(
                targetIdOf = v => Some(v.id),
                detailOf = v =>
                  Json.obj(
                    "entityId" -> r.entityId.asJson,
                    "code" -> v.code.asJson,
                    "accountType" -> v.accountType.asJson
                  )
              )
              .map(Right(_): Out[AccountView])
        }
      ).transact(xa)

  /** F39 / #21 — post a balanced double-entry transaction; unbalanced splits are rejected (422) and locked accounting
    * periods are rejected (409).
    */
  def post(xa: Transactor[IO], p: Principal, r: PostReq): IO[Out[PostResult]] =
    principalWrite(
      p,
      editA,
      "wealth.post",
      "gl_transaction",
      deniedDetail = Json.obj("kind" -> r.kind.asJson)
    )(
      if (!GeneralLedger.balanced(r.splits.map(_.amountMinor)))
        (Left(unbalanced): Out[PostResult]).pure[ConnectionIO]
      else {
        val effDate = r.occurredOn.getOrElse(LocalDate.now())
        val distinctIds = r.splits.map(_.accountId).distinct
        for {
          accts <- GlRepo.findAccounts(distinctIds, p.tenantId)
          allExist = accts.size == distinctIds.size
          entityIds = accts.flatMap(_.entityId).toSet ++ r.entityId.toSet
          lockOpt <-
            if (allExist) GlRepo.activePeriodLockOn(p.tenantId, entityIds, effDate)
            else Option.empty[LocalDate].pure[ConnectionIO]
          res <-
            if (!allExist) (Left(notFound): Out[PostResult]).pure[ConnectionIO]
            else
              lockOpt match {
                case Some(lockedThrough) => (Left(periodLocked(lockedThrough)): Out[PostResult]).pure[ConnectionIO]
                case None =>
                  MutationBoundary
                    .auditedResult(p, "wealth.post", "gl_transaction")(
                      for {
                        txn <- GlRepo.insertTransactionFull(
                          ownerId = p.userId,
                          entityId = r.entityId,
                          kind = r.kind,
                          description = r.description,
                          occurredOn = effDate,
                          reverses = None,
                          sourceEventId = None,
                          idempotencyKey = None,
                          transactionCurrency = accts.headOption.map(_.currency).getOrElse("GBP"),
                          tenantId = p.tenantId
                        )
                        _ <- r.splits.traverse_(s =>
                          GlRepo.insertSplitFull(
                            txn,
                            s.accountId,
                            s.amountMinor,
                            s.amountMinor,
                            None,
                            s.memo,
                            s.interEntityCounterpartyId,
                            p.tenantId
                          )
                        )
                      } yield PostResult(txn, balanced = true)
                    )(
                      targetIdOf = pr => Some(pr.transactionId),
                      detailOf = _ =>
                        Json.obj(
                          "entityId" -> r.entityId.asJson,
                          "kind" -> r.kind.asJson,
                          "splitCount" -> r.splits.size.asJson
                        )
                    )
                    .map(Right(_): Out[PostResult])
              }
        } yield res
      }
    ).transact(xa)

  // ---- Statements & Multi-Currency Net Worth (#21, #37) ----

  def balanceSheet(
      xa: Transactor[IO],
      p: Principal,
      entity: Option[UUID],
      consolidated: Option[Boolean] = None,
      displayCurrency: Option[String] = None,
      asOf: Option[LocalDate] = None
  ): IO[Out[BalanceSheet]] = {
    val useTranslated = consolidated.isDefined || displayCurrency.isDefined || asOf.isDefined
    if (!useTranslated)
      principalRead(p)(WealthRepo.balanceByType(p.userId, entity, p.tenantId).map { bt =>
        val assets = bt.getOrElse("asset", 0L)
        val liabilities = -bt.getOrElse("liability", 0L)
        val equity =
          -(bt.getOrElse("equity", 0L) + bt.getOrElse("income", 0L) + bt.getOrElse("expense", 0L))
        BalanceSheet(entity, assets, liabilities, equity, balances = assets == liabilities + equity)
      }).transact(xa)
    else {
      val effAsOf = asOf.getOrElse(LocalDate.now())
      Authz
        .forUser(p.userId, p.role, p.tenantId)
        .flatMap { a =>
          if (!a.can(viewA)) (Left(forbidden): Out[BalanceSheet]).pure[ConnectionIO]
          else
            StatementTranslationService
              .buildStatementPack(
                ownerId = p.userId,
                entityOpt = entity,
                asOf = effAsOf,
                from = effAsOf.withDayOfYear(1),
                to = effAsOf,
                displayCurrencyOverride = displayCurrency,
                consolidated = consolidated.getOrElse(true),
                tenantId = p.tenantId
              )
              .map(
                _.bimap(
                  badReq,
                  pack =>
                    BalanceSheet(
                      entityId = entity,
                      assetsMinor = pack.balanceSheet.assetsMinor,
                      liabilitiesMinor = pack.balanceSheet.liabilitiesMinor,
                      equityMinor = pack.balanceSheet.equityMinor,
                      balances = pack.balanceSheet.balances,
                      displayCurrency = pack.displayCurrency,
                      ctaTranslationReserveMinor = pack.balanceSheet.ctaTranslationReserveMinor,
                      eliminatedAssetsMinor = pack.balanceSheet.eliminatedAssetsMinor,
                      eliminatedLiabilitiesMinor = pack.balanceSheet.eliminatedLiabilitiesMinor
                    )
                )
              )
        }
        .transact(xa)
    }
  }

  def incomeStatement(
      xa: Transactor[IO],
      p: Principal,
      entity: Option[UUID],
      from: LocalDate,
      to: LocalDate,
      consolidated: Option[Boolean] = None,
      displayCurrency: Option[String] = None
  ): IO[Out[IncomeStatement]] = {
    val useTranslated = consolidated.isDefined || displayCurrency.isDefined
    if (!useTranslated)
      principalRead(p)(WealthRepo.flowByType(p.userId, entity, from, to, p.tenantId).map { ft =>
        val income = -ft.getOrElse("income", 0L)
        val expense = ft.getOrElse("expense", 0L)
        IncomeStatement(entity, from, to, income, expense, income - expense)
      }).transact(xa)
    else
      Authz
        .forUser(p.userId, p.role, p.tenantId)
        .flatMap { a =>
          if (!a.can(viewA)) (Left(forbidden): Out[IncomeStatement]).pure[ConnectionIO]
          else
            StatementTranslationService
              .buildStatementPack(
                ownerId = p.userId,
                entityOpt = entity,
                asOf = to,
                from = from,
                to = to,
                displayCurrencyOverride = displayCurrency,
                consolidated = consolidated.getOrElse(true),
                tenantId = p.tenantId
              )
              .map(
                _.bimap(
                  badReq,
                  pack =>
                    IncomeStatement(
                      entityId = entity,
                      from = from,
                      to = to,
                      incomeMinor = pack.incomeStatement.incomeMinor,
                      expenseMinor = pack.incomeStatement.expenseMinor,
                      netMinor = pack.incomeStatement.netMinor,
                      displayCurrency = pack.displayCurrency,
                      eliminatedIncomeMinor = pack.incomeStatement.eliminatedIncomeMinor,
                      eliminatedExpenseMinor = pack.incomeStatement.eliminatedExpenseMinor
                    )
                )
              )
        }
        .transact(xa)
  }

  def netWorth(
      xa: Transactor[IO],
      p: Principal,
      entity: Option[UUID],
      displayCurrency: Option[String] = None,
      asOf: Option[LocalDate] = None,
      consolidated: Option[Boolean] = None,
      includeIlliquid: Option[Boolean] = None
  ): IO[Out[NetWorth]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { a =>
        if (!a.can(viewA)) (Left(forbidden): Out[NetWorth]).pure[ConnectionIO]
        else {
          val effAsOf = asOf.getOrElse(LocalDate.now())
          val effConsolidated = consolidated.getOrElse(true)
          val effIncludeIlliquid = includeIlliquid.getOrElse(true)
          StatementTranslationService
            .translatedNetWorth(
              ownerId = p.userId,
              entityOpt = entity,
              asOf = effAsOf,
              displayCurrencyOverride = displayCurrency,
              consolidated = effConsolidated,
              includeIlliquid = effIncludeIlliquid,
              tenantId = p.tenantId
            )
            .flatMap {
              case Left(err) => (Left(badReq(err)): Out[NetWorth]).pure[ConnectionIO]
              case Right(tr) =>
                WealthRepo
                  .saveSnapshot(
                    p.userId,
                    entity,
                    tr.assetsMinor,
                    tr.liabilitiesMinor,
                    tr.netMinor,
                    tr.displayCurrency,
                    p.tenantId,
                    effAsOf
                  )
                  .as(
                    Right(
                      NetWorth(
                        entityId = entity,
                        cashAndOtherMinor = tr.cashAndOtherMinor,
                        investmentsMinor = tr.investmentsMinor,
                        assetsMinor = tr.assetsMinor,
                        liabilitiesMinor = tr.liabilitiesMinor,
                        netMinor = tr.netMinor,
                        illiquidAssetsMinor = tr.illiquidAssetsMinor,
                        illiquidAssetCount = tr.illiquidAssetCount,
                        illiquidStaleCount = tr.illiquidStaleCount,
                        staleQuoteCount = tr.staleQuoteCount,
                        illiquidItems = tr.illiquidItems,
                        displayCurrency = tr.displayCurrency,
                        preferenceCurrency = tr.preferenceCurrency,
                        fallbackApplied = tr.fallbackApplied,
                        convertedTotalMinor = tr.convertedTotalMinor,
                        nativeBreakdown = tr.nativeBreakdown,
                        fxRatesUsed = tr.fxRatesUsed,
                        unconvertibleComponents = tr.unconvertibleComponents
                      )
                    ): Out[NetWorth]
                  )
            }
        }
      }
      .transact(xa)

  // ---- TWR Performance & Net Worth History (#21) ----

  def performance(
      xa: Transactor[IO],
      p: Principal,
      entity: Option[UUID],
      fromOpt: Option[LocalDate],
      toOpt: Option[LocalDate],
      displayCurrency: Option[String],
      benchmarkSymbol: Option[String]
  ): IO[Out[PerformanceReport]] = {
    val effTo = toOpt.getOrElse(LocalDate.now())
    val effFrom = fromOpt.getOrElse(effTo.minusYears(1))
    if (effFrom.isAfter(effTo)) IO.pure(Left(badReq("from must be on or before to")))
    else
      Authz
        .forUser(p.userId, p.role, p.tenantId)
        .flatMap { a =>
          if (!a.can(viewA)) (Left(forbidden): Out[PerformanceReport]).pure[ConnectionIO]
          else
            StatementTranslationService.resolveDisplayCurrency(p.tenantId, displayCurrency).flatMap {
              case Left(err) => (Left(badReq(err)): Out[PerformanceReport]).pure[ConnectionIO]
              case Right(res) =>
                PerformanceService
                  .portfolioPerformance(
                    ownerId = p.userId,
                    entityId = entity,
                    from = effFrom,
                    to = effTo,
                    displayCurrency = res.displayCurrency,
                    benchmarkSymbol = benchmarkSymbol,
                    tenantId = p.tenantId
                  )
                  .map(Right(_): Out[PerformanceReport])
            }
        }
        .transact(xa)
  }

  def netWorthHistory(
      xa: Transactor[IO],
      p: Principal,
      entity: Option[UUID],
      fromOpt: Option[LocalDate],
      toOpt: Option[LocalDate],
      granularityOpt: Option[String]
  ): IO[Out[List[NetWorthSnapshotPoint]]] =
    principalRead(p)(
      WealthRepo.netWorthSnapshots(
        p.userId,
        entity,
        fromOpt,
        toOpt,
        granularityOpt.getOrElse("auto"),
        p.tenantId
      )
    ).transact(xa)

  // ---- Liabilities, Credit Lines & Margin LTV (#21) ----

  def listLiabilities(xa: Transactor[IO], p: Principal, entity: Option[UUID]): IO[Out[List[LiabilityView]]] =
    principalRead(p)(
      for {
        liabs <- WealthRepo.listLiabilities(p.userId, entity, p.tenantId)
        views <- liabs.traverse { l =>
          InvestmentRepo.holdingsValue(p.userId, Some(l.entityId), p.tenantId).map(hv => toLiabilityView(l, hv))
        }
      } yield views
    ).transact(xa)

  def createLiability(xa: Transactor[IO], p: Principal, r: CreateLiabilityReq): IO[Out[LiabilityView]] = {
    val kind = r.kind.trim.toLowerCase
    if (r.name.trim.isEmpty) IO.pure(Left(badReq("name required")))
    else if (!LIABILITY_KINDS.contains(kind))
      IO.pure(Left(badReq(s"kind must be one of ${LIABILITY_KINDS.toList.sorted.mkString(", ")}")))
    else if (r.principalOutstandingMinor < 0L)
      IO.pure(Left(badReq("principalOutstandingMinor must be >= 0")))
    else if (r.ltvLimitPct.exists(v => v <= 0.0 || v > 100.0))
      IO.pure(Left(badReq("ltvLimitPct must be in (0, 100]")))
    else
      principalWrite(
        p,
        createA,
        "wealth.liability.create",
        "wealth_liability",
        deniedDetail = Json.obj("name" -> r.name.asJson, "entityId" -> r.entityId.asJson)
      )(
        WealthRepo.entityOwnedBy(r.entityId, p.userId, p.tenantId).flatMap {
          case false => (Left(notFound): Out[LiabilityView]).pure[ConnectionIO]
          case true =>
            MutationBoundary
              .auditedResult(p, "wealth.liability.create", "wealth_liability")(
                for {
                  created <- WealthRepo.createLiability(
                    ownerId = p.userId,
                    entityId = r.entityId,
                    glAccountId = r.glAccountId,
                    name = r.name,
                    kind = kind,
                    currency = r.currency.getOrElse("GBP"),
                    principalOutstandingMinor = r.principalOutstandingMinor,
                    creditLimitMinor = r.creditLimitMinor,
                    collateralValueMinor = r.collateralValueMinor,
                    ltvLimitPct = r.ltvLimitPct,
                    ltvWarningPct = r.ltvWarningPct,
                    interestRateBps = r.interestRateBps.getOrElse(0),
                    counterpartyEntityId = r.counterpartyEntityId,
                    tenantId = p.tenantId
                  )
                  hv <- InvestmentRepo.holdingsValue(p.userId, Some(r.entityId), p.tenantId)
                } yield toLiabilityView(created, hv)
              )(
                targetIdOf = v => Some(v.id),
                detailOf = v =>
                  Json.obj(
                    "entityId" -> v.entityId.asJson,
                    "kind" -> v.kind.asJson,
                    "principalOutstandingMinor" -> v.principalOutstandingMinor.asJson,
                    "marginStatus" -> v.marginStatus.asJson
                  )
              )
              .map(Right(_): Out[LiabilityView])
        }
      ).transact(xa)
  }

  def listLiabilityRepayments(
      xa: Transactor[IO],
      p: Principal,
      liabilityId: UUID
  ): IO[Out[List[LiabilityRepaymentRecord]]] =
    principalRead(p)(WealthRepo.listLiabilityRepayments(liabilityId, p.userId, p.tenantId)).transact(xa)

  def recordLiabilityRepayment(
      xa: Transactor[IO],
      p: Principal,
      liabilityId: UUID,
      r: RecordLiabilityRepaymentReq
  ): IO[Out[LiabilityEventResult]] = {
    val evKind = r.eventKind.map(_.trim.toLowerCase).getOrElse("repayment")
    val interest = r.interestMinor.getOrElse(0L)
    val effDate = r.occurredOn.getOrElse(LocalDate.now())
    if (evKind != "repayment" && evKind != "drawdown")
      IO.pure(Left(badReq("eventKind must be 'repayment' or 'drawdown'")))
    else if (r.principalMinor < 0L || interest < 0L || (r.principalMinor + interest) <= 0L)
      IO.pure(Left(badReq("principal/interest must be non-negative with positive total")))
    else
      principalWrite(
        p,
        editA,
        "wealth.liability.repayment",
        "wealth_liability",
        Some(liabilityId),
        Json.obj("eventKind" -> evKind.asJson, "principalMinor" -> r.principalMinor.asJson)
      )(
        WealthRepo.findLiability(liabilityId, p.userId, p.tenantId).flatMap {
          case None => (Left(notFound): Out[LiabilityEventResult]).pure[ConnectionIO]
          case Some(liab) =>
            GlRepo.activePeriodLockOn(p.tenantId, Set(liab.entityId), effDate).flatMap {
              case Some(lockedThrough) =>
                (Left(periodLocked(lockedThrough)): Out[LiabilityEventResult]).pure[ConnectionIO]
              case None =>
                MutationBoundary
                  .auditedResult(p, "wealth.liability.repayment", "wealth_liability")(
                    for {
                      glTxOpt <-
                        if (r.postToLedger.getOrElse(false)) {
                          val cbType = if (evKind == "drawdown") "liability.drawdown" else "liability.repayment"
                          LedgerPostingCookbook
                            .postEvent(
                              DomainEventCommand(
                                tenantId = p.tenantId,
                                ownerId = p.userId,
                                entityId = Some(liab.entityId),
                                eventType = cbType,
                                occurredOn = effDate,
                                sourceEventId = None,
                                idempotencyKey = None,
                                payload = Json.obj(
                                  "name" -> liab.name.asJson,
                                  "principalMinor" -> r.principalMinor.asJson,
                                  "interestMinor" -> interest.asJson,
                                  "currency" -> liab.currency.asJson,
                                  "interEntityCounterpartyId" -> liab.counterpartyEntityId.asJson
                                )
                              )
                            )
                            .map {
                              case PostingOutcome.Posted(tid, _, _, _, _) => Some(tid)
                              case PostingOutcome.AlreadyPosted(tid) => Some(tid)
                              case _ => None
                            }
                        } else Option.empty[UUID].pure[ConnectionIO]
                      pair <- WealthRepo.recordLiabilityEvent(
                        p.userId,
                        liab,
                        evKind,
                        r.principalMinor,
                        interest,
                        effDate,
                        glTxOpt,
                        r.memo,
                        p.tenantId
                      )
                      hv <- InvestmentRepo.holdingsValue(p.userId, Some(liab.entityId), p.tenantId)
                    } yield LiabilityEventResult(toLiabilityView(pair._1, hv), pair._2)
                  )(
                    targetIdOf = res => Some(res.repayment.id),
                    detailOf = res =>
                      Json.obj(
                        "liabilityId" -> liabilityId.asJson,
                        "eventKind" -> evKind.asJson,
                        "principalMinor" -> r.principalMinor.asJson,
                        "interestMinor" -> interest.asJson,
                        "remainingPrincipalMinor" -> res.liability.principalOutstandingMinor.asJson
                      )
                  )
                  .map(Right(_): Out[LiabilityEventResult])
            }
        }
      ).transact(xa)
  }

  // ---- Accounting Period Close / Lock (#21) ----

  def listPeriodLocks(xa: Transactor[IO], p: Principal, entity: Option[UUID]): IO[Out[List[PeriodLockRecord]]] =
    principalRead(p)(WealthRepo.listPeriodLocks(p.tenantId, entity)).transact(xa)

  def lockPeriod(xa: Transactor[IO], p: Principal, r: CreatePeriodLockReq): IO[Out[PeriodLockRecord]] =
    principalWrite(
      p,
      editA,
      "wealth.period.lock",
      "accounting_period_lock",
      deniedDetail = Json.obj("entityId" -> r.entityId.asJson, "periodEndDate" -> r.periodEndDate.toString.asJson)
    )(
      r.entityId
        .fold(true.pure[ConnectionIO])(eid => WealthRepo.entityOwnedBy(eid, p.userId, p.tenantId))
        .flatMap {
          case false => (Left(notFound): Out[PeriodLockRecord]).pure[ConnectionIO]
          case true =>
            MutationBoundary
              .auditedResult(p, "wealth.period.lock", "accounting_period_lock")(
                WealthRepo.lockPeriod(p.tenantId, r.entityId, r.periodEndDate, p.userId, r.notes)
              )(
                targetIdOf = rec => Some(rec.id),
                detailOf = rec =>
                  Json.obj(
                    "entityId" -> rec.entityId.asJson,
                    "periodEndDate" -> rec.periodEndDate.toString.asJson,
                    "status" -> rec.status.asJson
                  )
              )
              .map(Right(_): Out[PeriodLockRecord])
        }
    ).transact(xa)

  def unlockPeriod(xa: Transactor[IO], p: Principal, id: UUID, r: UnlockPeriodReq): IO[Out[PeriodLockRecord]] = {
    if (r.reason.trim.isEmpty) IO.pure(Left(badReq("unlock reason is required")))
    else
      principalWrite(
        p,
        editA,
        "wealth.period.unlock",
        "accounting_period_lock",
        Some(id),
        Json.obj("reason" -> r.reason.asJson)
      )(
        WealthRepo.unlockPeriod(id, p.tenantId, p.userId, r.reason).flatMap {
          case None => (Left(notFound): Out[PeriodLockRecord]).pure[ConnectionIO]
          case Some(unlocked) =>
            MutationBoundary
              .audited(
                p,
                "wealth.period.unlock",
                "accounting_period_lock",
                Some(id),
                Json.obj("reason" -> r.reason.trim.asJson, "periodEndDate" -> unlocked.periodEndDate.toString.asJson)
              )(unlocked.pure[ConnectionIO])
              .map(Right(_): Out[PeriodLockRecord])
        }
      ).transact(xa)
  }

  // ---- Tapir Endpoints ----

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val entitiesEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "wealth" / "entities")
    .errorOut(err)
    .out(jsonBody[List[EntityView]])
    .summary("Legal/family entities (books)")
  val createEntityEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "wealth" / "entities")
    .in(jsonBody[CreateEntityReq])
    .errorOut(err)
    .out(jsonBody[EntityView])
    .summary("Create an entity")
  val updateEntityEndpoint = sttp.tapir.endpoint.patch
    .securityIn(bearer)
    .in("api" / "wealth" / "entities" / path[UUID]("id"))
    .in(jsonBody[UpdateEntityReq])
    .errorOut(err)
    .out(jsonBody[EntityView])
    .summary("Edit an entity (name/kind/jurisdiction/parent/ownershipPct)")

  val listOwnershipEdgesEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "wealth" / "ownership-edges")
    .errorOut(err)
    .out(jsonBody[List[OwnershipEdge]])
    .summary("List entity ownership percentage edges")
  val upsertOwnershipEdgeEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "wealth" / "ownership-edges")
    .in(jsonBody[UpsertOwnershipEdgeReq])
    .errorOut(err)
    .out(jsonBody[OwnershipEdge])
    .summary("Create or update an ownership percentage edge with deep cycle & <=100% validation")
  val deleteOwnershipEdgeEndpoint = sttp.tapir.endpoint.delete
    .securityIn(bearer)
    .in("api" / "wealth" / "ownership-edges" / path[UUID]("id"))
    .errorOut(err)
    .out(jsonBody[DeletedEdgeResp])
    .summary("Delete an ownership percentage edge")
  val beneficialOwnershipEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "wealth" / "entities" / "beneficial-ownership")
    .errorOut(err)
    .out(jsonBody[List[BeneficialOwnershipEntry]])
    .summary("Transitive beneficial ownership summary across the entity graph")

  val accountsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "wealth" / "accounts")
    .in(query[Option[UUID]]("entity"))
    .errorOut(err)
    .out(jsonBody[List[AccountView]])
    .summary("Chart of accounts (entity-scoped)")
  val createAccountEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "wealth" / "accounts")
    .in(jsonBody[CreateAccountReq])
    .errorOut(err)
    .out(jsonBody[AccountView])
    .summary("Create a chart-of-accounts entry")
  val postEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "wealth" / "transactions")
    .in(jsonBody[PostReq])
    .errorOut(err)
    .out(jsonBody[PostResult])
    .summary("Post a balanced double-entry transaction")

  val balanceSheetEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "wealth" / "balance-sheet")
    .in(query[Option[UUID]]("entity"))
    .in(query[Option[Boolean]]("consolidated"))
    .in(query[Option[String]]("displayCurrency"))
    .in(query[Option[LocalDate]]("asOf"))
    .errorOut(err)
    .out(jsonBody[BalanceSheet])
    .summary("Balance sheet (supports ?consolidated=true & ?displayCurrency=...)")
  val incomeStmtEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "wealth" / "income-statement")
    .in(query[Option[UUID]]("entity"))
    .in(query[LocalDate]("from"))
    .in(query[LocalDate]("to"))
    .in(query[Option[Boolean]]("consolidated"))
    .in(query[Option[String]]("displayCurrency"))
    .errorOut(err)
    .out(jsonBody[IncomeStatement])
    .summary("Income statement (supports ?consolidated=true & ?displayCurrency=...)")
  val netWorthEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "wealth" / "net-worth")
    .in(query[Option[UUID]]("entity"))
    .in(query[Option[String]]("displayCurrency"))
    .in(query[Option[LocalDate]]("asOf"))
    .in(query[Option[Boolean]]("consolidated"))
    .in(query[Option[Boolean]]("includeIlliquid"))
    .errorOut(err)
    .out(jsonBody[NetWorth])
    .summary("Consolidated multi-currency net worth with illiquid valuations & FX breakdown")

  val performanceEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "wealth" / "performance")
    .in(query[Option[UUID]]("entity"))
    .in(query[Option[LocalDate]]("from"))
    .in(query[Option[LocalDate]]("to"))
    .in(query[Option[String]]("displayCurrency"))
    .in(query[Option[String]]("benchmarkSymbol"))
    .errorOut(err)
    .out(jsonBody[PerformanceReport])
    .summary("Portfolio Time-Weighted Return (TWR) & optional benchmark comparison")
  val netWorthHistoryEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "wealth" / "net-worth" / "history")
    .in(query[Option[UUID]]("entity"))
    .in(query[Option[LocalDate]]("from"))
    .in(query[Option[LocalDate]]("to"))
    .in(query[Option[String]]("granularity"))
    .errorOut(err)
    .out(jsonBody[List[NetWorthSnapshotPoint]])
    .summary("Downsampled net-worth snapshot history")

  val listLiabilitiesEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "wealth" / "liabilities")
    .in(query[Option[UUID]]("entity"))
    .errorOut(err)
    .out(jsonBody[List[LiabilityView]])
    .summary("Liabilities, credit-line utilization & margin LTV proximity warnings")
  val createLiabilityEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "wealth" / "liabilities")
    .in(jsonBody[CreateLiabilityReq])
    .errorOut(err)
    .out(jsonBody[LiabilityView])
    .summary("Register a liability, credit line, or margin facility")
  val listRepaymentsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "wealth" / "liabilities" / path[UUID]("id") / "repayments")
    .errorOut(err)
    .out(jsonBody[List[LiabilityRepaymentRecord]])
    .summary("Liability drawdown & repayment history")
  val recordRepaymentEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "wealth" / "liabilities" / path[UUID]("id") / "repayments")
    .in(jsonBody[RecordLiabilityRepaymentReq])
    .errorOut(err)
    .out(jsonBody[LiabilityEventResult])
    .summary("Record a liability repayment or drawdown")

  val listPeriodLocksEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "wealth" / "period-locks")
    .in(query[Option[UUID]]("entity"))
    .errorOut(err)
    .out(jsonBody[List[PeriodLockRecord]])
    .summary("List accounting period close/lock records")
  val createPeriodLockEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "wealth" / "period-locks")
    .in(jsonBody[CreatePeriodLockReq])
    .errorOut(err)
    .out(jsonBody[PeriodLockRecord])
    .summary("Close/lock an accounting period through periodEndDate (Principal-only; audited)")
  val unlockPeriodEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "wealth" / "period-locks" / path[UUID]("id") / "unlock")
    .in(jsonBody[UnlockPeriodReq])
    .errorOut(err)
    .out(jsonBody[PeriodLockRecord])
    .summary("Unlock a closed accounting period with a mandatory audit reason (Principal-only)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    entitiesEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => entities(xa, p)),
    createEntityEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CreateEntityReq) => createEntity(xa, p, r)),
    updateEntityEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => updateEntity(xa, p, id, r) }),
    listOwnershipEdgesEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (_: Unit) => listOwnershipEdges(xa, p)),
    upsertOwnershipEdgeEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: UpsertOwnershipEdgeReq) => upsertOwnershipEdge(xa, p, r)),
    deleteOwnershipEdgeEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => deleteOwnershipEdge(xa, p, id)),
    beneficialOwnershipEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (_: Unit) => beneficialOwnership(xa, p)),
    accountsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (e: Option[UUID]) => accounts(xa, p, e)),
    createAccountEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CreateAccountReq) => createAccount(xa, p, r)),
    postEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: PostReq) => post(xa, p, r)),
    balanceSheetEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (e, cons, disp, ao) => balanceSheet(xa, p, e, cons, disp, ao) }),
    incomeStmtEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (e, from, to, cons, disp) => incomeStatement(xa, p, e, from, to, cons, disp) }),
    netWorthEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (e, disp, ao, cons, ill) => netWorth(xa, p, e, disp, ao, cons, ill) }),
    performanceEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (e, f, t, disp, bench) => performance(xa, p, e, f, t, disp, bench) }),
    netWorthHistoryEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (e, f, t, gran) => netWorthHistory(xa, p, e, f, t, gran) }),
    listLiabilitiesEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (e: Option[UUID]) => listLiabilities(xa, p, e)),
    createLiabilityEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CreateLiabilityReq) => createLiability(xa, p, r)),
    listRepaymentsEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => listLiabilityRepayments(xa, p, id)),
    recordRepaymentEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => recordLiabilityRepayment(xa, p, id, r) }),
    listPeriodLocksEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (e: Option[UUID]) => listPeriodLocks(xa, p, e)),
    createPeriodLockEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CreatePeriodLockReq) => lockPeriod(xa, p, r)),
    unlockPeriodEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => unlockPeriod(xa, p, id, r) })
  )

  val endpoints: List[AnyEndpoint] = List(
    entitiesEndpoint,
    createEntityEndpoint,
    updateEntityEndpoint,
    listOwnershipEdgesEndpoint,
    upsertOwnershipEdgeEndpoint,
    deleteOwnershipEdgeEndpoint,
    beneficialOwnershipEndpoint,
    accountsEndpoint,
    createAccountEndpoint,
    postEndpoint,
    balanceSheetEndpoint,
    incomeStmtEndpoint,
    netWorthEndpoint,
    performanceEndpoint,
    netWorthHistoryEndpoint,
    listLiabilitiesEndpoint,
    createLiabilityEndpoint,
    listRepaymentsEndpoint,
    recordRepaymentEndpoint,
    listPeriodLocksEndpoint,
    createPeriodLockEndpoint,
    unlockPeriodEndpoint
  )
}
