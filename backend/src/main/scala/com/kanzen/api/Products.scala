package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Action, Actions, Authorizer, Authz, Level}
import com.kanzen.events.{Actor, Envelope, EventRepo, Subject}
import com.kanzen.ext.{Attributes, CustomFieldRepo}
import com.kanzen.product._
import com.kanzen.replenishment._
import com.kanzen.search.SearchRepo
import doobie.ConnectionIO
import doobie.implicits._
import doobie.postgres.implicits._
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
import scala.util.Try

/** F35/F36 + M4 (#18, #22) — Complete product detail, taxonomy/location/supplier links, immutable stock movements,
  * Staff-scoped low/out stock workflow, and persisted predictive replenishment. Strictly scoped to `p.tenantId` and
  * `property_ids` scope; Kanzen NEVER auto-purchases.
  */
object Products {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  private val LEGACY_STOCK = Set("in_stock", "low", "out", "out_of_stock")
  private val REASONS = Set("restock", "consumption", "adjustment", "audit_count", "mark_low", "mark_out")
  private val PURCHASE_SOURCES = Set("receipt", "expense", "list_item", "stock_restock", "manual")
  private val REVIEW_ACTIONS = Set("accept", "defer", "dismiss", "correct")

  /** Scoped Staff action: permits roles with `product` read (or an explicit `product:mark_stock` grant) to mark a
    * scoped product `low` or `out_of_stock` with full `MutationBoundary` audit.
    */
  private val markStockAction: Action =
    Actions.get("product:mark_stock").getOrElse(Action("product", "mark_stock", Level.Read))

  final case class ProductView(
      id: UUID,
      name: String,
      stockStatus: String,
      preferredSpec: Option[String],
      unit: Option[String],
      vendor: Option[String],
      buyUrl: Option[String],
      needsReorder: Boolean,
      propertyId: Option[UUID] = None,
      propertyName: Option[String] = None,
      locationId: Option[UUID] = None,
      locationName: Option[String] = None,
      taxonomyNodeId: Option[UUID] = None,
      taxonomyNodeName: Option[String] = None,
      preferredVendorId: Option[UUID] = None,
      brandId: Option[UUID] = None,
      brandName: Option[String] = None,
      currentQty: BigDecimal = BigDecimal(0),
      minStockQty: Option[BigDecimal] = None,
      reorderQty: Option[BigDecimal] = None,
      manualCadenceDays: Option[BigDecimal] = None
  )

  final case class ProductVendorView(
      id: UUID,
      productId: UUID,
      vendorId: Option[UUID],
      vendorName: Option[String],
      buyUrl: Option[String],
      sku: Option[String],
      unitPriceMinor: Option[Long],
      currency: Option[String],
      leadTimeDays: Option[Int],
      isPreferred: Boolean,
      createdAt: Instant
  )

  final case class StockMovementView(
      id: UUID,
      productId: UUID,
      deltaQty: BigDecimal,
      resultingQty: BigDecimal,
      previousStatus: Option[String],
      resultingStatus: String,
      reason: String,
      notes: Option[String],
      actorId: Option[UUID],
      actorName: Option[String],
      createdAt: Instant
  )

  final case class PurchaseEventView(
      id: UUID,
      productId: UUID,
      purchasedOn: LocalDate,
      quantity: BigDecimal,
      amountMinor: Option[Long],
      currency: Option[String],
      vendorId: Option[UUID],
      sourceType: String,
      sourceId: Option[UUID],
      excluded: Boolean,
      notes: Option[String],
      createdAt: Instant
  )

  final case class PersistedForecastView(
      productId: UUID,
      cadenceDays: Option[Double],
      predictedDueOn: Option[LocalDate],
      dueSoon: Boolean,
      confidence: Double,
      evidence: ForecastEvidence
  )

  final case class ReplenishmentSuggestionView(
      id: UUID,
      productId: UUID,
      productName: String,
      propertyId: Option[UUID],
      propertyName: Option[String],
      locationName: Option[String],
      preferredVendorName: Option[String],
      preferredBuyUrl: Option[String],
      triggerKind: String,
      predictedDueOn: Option[LocalDate],
      cadenceDays: Option[BigDecimal],
      confidence: BigDecimal,
      evidence: Json,
      status: String,
      deferredUntil: Option[LocalDate],
      overrideCadenceDays: Option[BigDecimal],
      targetListId: Option[UUID],
      targetListName: Option[String],
      createdListItemId: Option[UUID],
      reviewedBy: Option[UUID],
      reviewedAt: Option[Instant],
      createdAt: Instant
  )

  final case class ProductDetailView(
      product: ProductView,
      attributes: Json,
      vendors: List[ProductVendorView],
      movements: List[StockMovementView],
      documents: List[ProductDocumentRef],
      tasks: List[ProductTaskRef],
      listItems: List[ProductListItemRef],
      suggestions: List[ReplenishmentSuggestionView],
      forecast: PersistedForecastView
  )

  final case class CreateReq(
      name: String,
      preferredSpec: Option[String],
      unit: Option[String],
      propertyId: Option[UUID] = None,
      locationId: Option[UUID] = None,
      taxonomyNodeId: Option[UUID] = None,
      preferredVendorId: Option[UUID] = None,
      brandId: Option[UUID] = None,
      currentQty: Option[BigDecimal] = None,
      minStockQty: Option[BigDecimal] = None,
      reorderQty: Option[BigDecimal] = None,
      manualCadenceDays: Option[BigDecimal] = None
  )

  final case class UpdateReq(
      name: String,
      preferredSpec: Option[String],
      unit: Option[String],
      propertyId: Option[UUID] = None,
      locationId: Option[UUID] = None,
      taxonomyNodeId: Option[UUID] = None,
      preferredVendorId: Option[UUID] = None,
      brandId: Option[UUID] = None,
      minStockQty: Option[BigDecimal] = None,
      reorderQty: Option[BigDecimal] = None,
      manualCadenceDays: Option[BigDecimal] = None
  )

  final case class StockReq(status: String)
  final case class MarkStockStatusReq(status: String, notes: Option[String] = None)

  final case class RecordMovementReq(
      deltaQty: BigDecimal,
      reason: String,
      notes: Option[String] = None,
      countedQty: Option[BigDecimal] = None,
      unitPriceMinor: Option[Long] = None,
      currency: Option[String] = None,
      vendorId: Option[UUID] = None,
      purchasedOn: Option[LocalDate] = None
  )

  final case class ProductVendorReq(
      vendorId: Option[UUID] = None,
      vendorName: Option[String] = None,
      buyUrl: Option[String] = None,
      sku: Option[String] = None,
      unitPriceMinor: Option[Long] = None,
      currency: Option[String] = None,
      leadTimeDays: Option[Int] = None,
      isPreferred: Boolean = false
  )

  final case class LinkDocReq(documentId: UUID, role: Option[String] = None)
  final case class LinkTaskReq(taskId: UUID)
  final case class ProposeListItemReq(
      listId: Option[UUID] = None,
      qty: Option[Int] = None,
      note: Option[String] = None
  )
  final case class OkView(ok: Boolean)

  final case class RecordPurchaseEventReq(
      purchasedOn: LocalDate,
      quantity: Option[BigDecimal] = None,
      amountMinor: Option[Long] = None,
      currency: Option[String] = None,
      vendorId: Option[UUID] = None,
      sourceType: Option[String] = None,
      notes: Option[String] = None
  )

  final case class ScanReq(asOf: Option[LocalDate] = None, leadDays: Option[Int] = None)
  final case class ScanResultView(
      scannedProducts: Int,
      createdSuggestions: Int,
      skippedActive: Int,
      suggestions: List[ReplenishmentSuggestionView]
  )

  final case class ReviewSuggestionReq(
      action: String,
      targetListId: Option[UUID] = None,
      deferredUntil: Option[LocalDate] = None,
      overrideCadenceDays: Option[BigDecimal] = None,
      excludePurchaseEventId: Option[UUID] = None
  )

  final case class ForecastReq(purchaseDates: List[String], leadDays: Option[Int])
  final case class ForecastResult(avgIntervalDays: Option[Double], predictedNext: Option[String], dueSoon: Boolean)

  private def pvRow(r: ProductListRow): ProductView =
    ProductView(
      r.id,
      r.name,
      r.stockStatus,
      r.preferredSpec,
      r.unit,
      r.vendor,
      r.buyUrl,
      ProductService.needsReorder(r.stockStatus),
      r.propertyId,
      r.propertyName,
      r.locationId,
      r.locationName,
      r.taxonomyNodeId,
      r.taxonomyNodeName,
      r.preferredVendorId,
      r.brandId,
      r.brandName,
      r.currentQty,
      r.minStockQty,
      r.reorderQty,
      r.manualCadenceDays
    )

  private def vendorView(v: ProductVendorRow): ProductVendorView =
    ProductVendorView(
      v.id,
      v.productId,
      v.vendorId,
      v.vendorName,
      v.buyUrl,
      v.sku,
      v.unitPriceMinor,
      v.currency,
      v.leadTimeDays,
      v.isPreferred,
      v.createdAt
    )

  private def movementView(m: StockMovementRow): StockMovementView =
    StockMovementView(
      m.id,
      m.productId,
      m.deltaQty,
      m.resultingQty,
      m.previousStatus,
      m.resultingStatus,
      m.reason,
      m.notes,
      m.actorId,
      m.actorName,
      m.createdAt
    )

  private def purchaseView(e: PurchaseEventRow): PurchaseEventView =
    PurchaseEventView(
      e.id,
      e.productId,
      e.purchasedOn,
      e.quantity,
      e.amountMinor,
      e.currency,
      e.vendorId,
      e.sourceType,
      e.sourceId,
      e.excluded,
      e.notes,
      e.createdAt
    )

  private def suggestionView(s: ReplenishmentSuggestionRow): ReplenishmentSuggestionView =
    ReplenishmentSuggestionView(
      s.id,
      s.productId,
      s.productName,
      s.propertyId,
      s.propertyName,
      s.locationName,
      s.preferredVendorName,
      s.preferredBuyUrl,
      s.triggerKind,
      s.predictedDueOn,
      s.cadenceDays,
      s.confidence,
      s.evidence,
      s.status,
      s.deferredUntil,
      s.overrideCadenceDays,
      s.targetListId,
      s.targetListName,
      s.createdListItemId,
      s.reviewedBy,
      s.reviewedAt,
      s.createdAt
    )

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to products"))
  private val notFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such product."))
  private val suggestionNotFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such replenishment suggestion."))
  private def badReq(m: String): (StatusCode, ApiError) =
    (StatusCode.BadRequest, ApiError(400, "bad_request", m))

  private def indexProduct(row: ProductListRow, tenantId: UUID): ConnectionIO[Unit] = {
    val sub =
      List(row.preferredSpec, row.unit, row.vendor, row.propertyName, row.locationName, row.taxonomyNodeName).flatten
        .filter(_.nonEmpty)
        .mkString(" · ")
    SearchRepo.index("product", row.id, row.name, Option(sub).filter(_.nonEmpty), tenantId).void
  }

  private def propertyAllowed(scope: Option[Set[UUID]], propertyId: Option[UUID]): Boolean =
    scope.forall(allowed => propertyId.exists(allowed.contains))

  // ── Listing, Reorder & Detail ──────────────────────────────────────────────

  def list(xa: Transactor[IO], p: Principal): IO[Out[List[ProductView]]] =
    listFiltered(xa, p, None, None, None, None)

  def listFiltered(
      xa: Transactor[IO],
      p: Principal,
      propertyId: Option[UUID],
      locationId: Option[UUID],
      stockStatus: Option[String],
      q: Option[String]
  ): IO[Out[List[ProductView]]] = {
    val tx = for {
      a <- Authz.forUser(p.userId, p.role, p.tenantId)
      res <-
        if (!a.can(Actions.byKey("product:view"))) (Left(forbidden): Out[List[ProductView]]).pure[ConnectionIO]
        else
          for {
            scope <- ProductRepo.effectivePropertyScope(p.userId, a, p.tenantId)
            rows <- ProductRepo.listViewFiltered(p.tenantId, scope, propertyId, locationId, stockStatus, q)
          } yield Right(rows.map(pvRow)): Out[List[ProductView]]
    } yield res
    tx.transact(xa)
  }

  def reorder(xa: Transactor[IO], p: Principal): IO[Out[List[ProductView]]] = {
    val tx = for {
      a <- Authz.forUser(p.userId, p.role, p.tenantId)
      res <-
        if (!a.can(Actions.byKey("product:view"))) (Left(forbidden): Out[List[ProductView]]).pure[ConnectionIO]
        else
          for {
            scope <- ProductRepo.effectivePropertyScope(p.userId, a, p.tenantId)
            rows <- ProductRepo.listViewFiltered(p.tenantId, scope)
          } yield Right(rows.filter(r => ProductService.needsReorder(r.stockStatus)).map(pvRow)): Out[List[ProductView]]
    } yield res
    tx.transact(xa)
  }

  def detail(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[ProductDetailView]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("product:view"))) (Left(forbidden): Out[ProductDetailView]).pure[ConnectionIO]
        else
          for {
            scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
            rowOpt <- ProductRepo.findInScope(id, scope, p.tenantId)
            out <- rowOpt match {
              case None => (Left(notFound): Out[ProductDetailView]).pure[ConnectionIO]
              case Some(row) =>
                for {
                  rawAttrs <- ProductRepo.attributesOf(id, p.tenantId)
                  sensitive <-
                    if (p.role == "principal") List.empty[String].pure[ConnectionIO]
                    else CustomFieldRepo.sensitiveKeys("product", p.tenantId)
                  vendors <- ProductRepo.listVendorsForProduct(id, p.tenantId)
                  movements <- ProductRepo.listMovements(id, p.tenantId)
                  docs <- ProductRepo.linkedDocuments(id, p.tenantId, p.role == "principal", scope)
                  tasks <- ProductRepo.linkedTasks(id, p.tenantId)
                  listItems <- ProductRepo.linkedListItems(id, p.tenantId)
                  suggestions <- ReplenishmentRepo.listSuggestions(p.tenantId, None, scope, Some(id))
                  fcOpt <- ReplenishmentRepo.computeForecast(id, p.tenantId, LocalDate.now(), leadDays = 7)
                } yield {
                  val fc = fcOpt.getOrElse(ReplenishmentService.analyze(Nil, LocalDate.now()))
                  Right(
                    ProductDetailView(
                      product = pvRow(row),
                      attributes = Attributes.strip(rawAttrs, sensitive),
                      vendors = vendors.map(vendorView),
                      movements = movements.map(movementView),
                      documents = docs,
                      tasks = tasks,
                      listItems = listItems,
                      suggestions = suggestions.map(suggestionView),
                      forecast = PersistedForecastView(
                        id,
                        fc.cadenceDays,
                        fc.predictedDueOn,
                        fc.dueSoon,
                        fc.confidence,
                        fc.evidence
                      )
                    )
                  ): Out[ProductDetailView]
                }
            }
          } yield out
    } yield res
    tx.transact(xa)
  }

  // ── Create & Update ────────────────────────────────────────────────────────

  def create(xa: Transactor[IO], p: Principal, r: CreateReq): IO[Out[ProductView]] =
    if (r.name.trim.isEmpty) IO.pure(Left(badReq("name is required")))
    else {
      val tx = for {
        a <- Authz.forUser(p.userId, p.role, p.tenantId)
        scope <- ProductRepo.effectivePropertyScope(p.userId, a, p.tenantId)
        res <-
          if (!a.can(Actions.byKey("product:create")))
            MutationBoundary.deny[ApiError, ProductView](
              p,
              "product.create",
              "product",
              detail = Json.obj("name" -> r.name.asJson),
              err = forbidden
            )
          else
            ProductRepo
              .validateReferences(
                p.tenantId,
                r.propertyId,
                r.locationId,
                r.taxonomyNodeId,
                r.preferredVendorId,
                r.brandId
              )
              .flatMap {
                case Left(msg) => (Left(badReq(msg)): Out[ProductView]).pure[ConnectionIO]
                case Right(resolvedPropId) if scope.isDefined && !propertyAllowed(scope, resolvedPropId) =>
                  MutationBoundary.deny[ApiError, ProductView](
                    p,
                    "product.create",
                    "product",
                    detail = Json.obj("name" -> r.name.asJson, "propertyId" -> resolvedPropId.asJson),
                    err = forbidden
                  )
                case Right(resolvedPropId) =>
                  val initQty = r.currentQty.getOrElse(BigDecimal(1)).max(BigDecimal(0))
                  val initStatus = ProductService.deriveStockStatus(initQty, r.minStockQty, "adjustment")
                  MutationBoundary
                    .auditedResult(p, "product.create", "product")(
                      for {
                        id <- ProductRepo.insertEnriched(
                          p.userId,
                          p.tenantId,
                          r.name.trim,
                          r.preferredSpec,
                          r.unit,
                          resolvedPropId,
                          r.locationId,
                          r.taxonomyNodeId,
                          r.preferredVendorId,
                          r.brandId,
                          BigDecimal(0),
                          r.minStockQty,
                          r.reorderQty,
                          r.manualCadenceDays,
                          initStatus
                        )
                        _ <- ProductRepo.recordMovement(
                          p.tenantId,
                          id,
                          initQty,
                          "audit_count",
                          Some("Initial stock count"),
                          Some(p.userId),
                          Some(initStatus),
                          Some(initQty)
                        )
                        row <- ProductRepo.findInScope(id, scope, p.tenantId).map(_.get)
                        _ <- indexProduct(row, p.tenantId)
                      } yield pvRow(row)
                    )(
                      targetIdOf = v => Some(v.id),
                      detailOf = v =>
                        Json.obj(
                          "name" -> v.name.asJson,
                          "unit" -> v.unit.asJson,
                          "propertyId" -> v.propertyId.asJson,
                          "locationId" -> v.locationId.asJson
                        )
                    )
                    .map(Right(_): Out[ProductView])
              }
      } yield res
      tx.transact(xa)
    }

  def update(xa: Transactor[IO], p: Principal, id: UUID, r: UpdateReq): IO[Out[ProductView]] =
    if (r.name.trim.isEmpty) IO.pure(Left(badReq("name is required")))
    else {
      val payload = Json.obj("name" -> r.name.trim.asJson, "propertyId" -> r.propertyId.asJson)
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
        existing <- ProductRepo.findInScope(id, scope, p.tenantId)
        res <-
          if (!authz.can(Actions.byKey("product:edit")))
            MutationBoundary.deny[ApiError, ProductView](p, "product.update", "product", Some(id), payload, forbidden)
          else
            existing match {
              case None => (Left(notFound): Out[ProductView]).pure[ConnectionIO]
              case Some(_) =>
                ProductRepo
                  .validateReferences(
                    p.tenantId,
                    r.propertyId,
                    r.locationId,
                    r.taxonomyNodeId,
                    r.preferredVendorId,
                    r.brandId
                  )
                  .flatMap {
                    case Left(msg) => (Left(badReq(msg)): Out[ProductView]).pure[ConnectionIO]
                    case Right(resolvedPropId) if scope.isDefined && !propertyAllowed(scope, resolvedPropId) =>
                      MutationBoundary
                        .deny[ApiError, ProductView](p, "product.update", "product", Some(id), payload, forbidden)
                    case Right(resolvedPropId) =>
                      MutationBoundary
                        .audited(p, "product.update", "product", Some(id), payload)(
                          for {
                            _ <- ProductRepo.updateProduct(
                              id,
                              p.tenantId,
                              r.name.trim,
                              r.preferredSpec,
                              r.unit,
                              resolvedPropId,
                              r.locationId,
                              r.taxonomyNodeId,
                              r.preferredVendorId,
                              r.brandId,
                              r.minStockQty,
                              r.reorderQty,
                              r.manualCadenceDays
                            )
                            updated <- ProductRepo.findInScope(id, scope, p.tenantId)
                            _ <- updated.traverse_(u => indexProduct(u, p.tenantId))
                          } yield updated.map(pvRow).toRight(notFound)
                        )
                  }
            }
      } yield res
      tx.transact(xa)
    }

  // ── Stock transitions & Immutable Stock Movements ──────────────────────────

  private def onStockTransition(
      p: Principal,
      id: UUID,
      previousStatus: Option[String],
      resultingStatus: String
  ): ConnectionIO[Unit] = {
    val eventAndTrigger = resultingStatus match {
      case "out" | "out_of_stock" => Some(("product.out_of_stock", "out_of_stock"))
      case "low" => Some(("product.low", "low_stock"))
      case _ => None
    }
    eventAndTrigger match {
      case None => ().pure[ConnectionIO]
      case Some((et, triggerKind)) =>
        for {
          ownerProp <- ProductRepo.ownerAndProperty(id, p.tenantId)
          _ <- ownerProp.traverse_ { case (ownerOpt, propId) =>
            EventRepo
              .emit(
                Envelope(
                  et,
                  Actor.user(p.userId),
                  Subject("product", id),
                  ownerOpt.getOrElse(p.userId),
                  propId,
                  Json.obj("previousStatus" -> previousStatus.asJson, "status" -> resultingStatus.asJson),
                  tenantId = p.tenantId
                )
              )
              .void
          }
          _ <- ReplenishmentRepo.ensureStockTransitionSuggestion(p.tenantId, id, triggerKind).void
        } yield ()
    }
  }

  /** Legacy Manager+ stock status endpoint (`POST /api/products/:id/stock`), now recording an immutable movement +
    * reviewable replenishment suggestion on `low`/`out`.
    */
  def setStock(xa: Transactor[IO], p: Principal, id: UUID, status: String): IO[Out[ProductView]] =
    if (!LEGACY_STOCK.contains(status))
      IO.pure(Left(badReq(s"status must be one of ${LEGACY_STOCK.toList.sorted.mkString(", ")}")))
    else {
      val reason = status match {
        case "low" => "mark_low"
        case "out" | "out_of_stock" => "mark_out"
        case _ => "restock"
      }
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
        existing <- ProductRepo.findInScope(id, scope, p.tenantId)
        res <-
          if (!authz.can(Actions.byKey("product:edit")))
            MutationBoundary.deny[ApiError, ProductView](
              p,
              "product.set_stock",
              "product",
              Some(id),
              Json.obj("status" -> status.asJson),
              forbidden
            )
          else
            existing match {
              case None => (Left(notFound): Out[ProductView]).pure[ConnectionIO]
              case Some(prev) =>
                val delta = if (status == "in_stock" && prev.currentQty <= 0) BigDecimal(1) else BigDecimal(0)
                MutationBoundary
                  .audited(
                    p,
                    "product.set_stock",
                    "product",
                    Some(id),
                    Json.obj("status" -> status.asJson, "previousStatus" -> prev.stockStatus.asJson)
                  )(
                    for {
                      _ <- ProductRepo.recordMovement(
                        p.tenantId,
                        id,
                        delta,
                        reason,
                        Some(s"Status set to $status"),
                        Some(p.userId),
                        Some(status)
                      )
                      _ <- onStockTransition(p, id, Some(prev.stockStatus), status)
                      updated <- ProductRepo.findInScope(id, scope, p.tenantId)
                    } yield updated.map(pvRow).toRight(notFound)
                  )
            }
      } yield res
      tx.transact(xa)
    }

  /** Issue #22 F35 deferral — `POST /api/products/:id/stock-status`: permits appropriately scoped Staff (`product` read
    * / `product:mark_stock`) to mark a product `low` or `out_of_stock` with full `MutationBoundary` audit and creates a
    * reviewable replenishment suggestion (never auto-purchasing!). Marking `in_stock` requires Manager+
    * (`product:edit`).
    */
  def markStockStatus(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      req: MarkStockStatusReq
  ): IO[Out[ProductView]] = {
    val normStatus = req.status.trim.toLowerCase match {
      case "out" => "out_of_stock"
      case other => other
    }
    if (!Set("in_stock", "low", "out_of_stock").contains(normStatus))
      IO.pure(Left(badReq("status must be one of in_stock, low, out_of_stock")))
    else {
      val payload = Json.obj("status" -> normStatus.asJson, "notes" -> req.notes.asJson)
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        canAct =
          if (normStatus == "in_stock") authz.can(Actions.byKey("product:edit"))
          else authz.can(markStockAction)
        res <-
          if (!canAct)
            MutationBoundary
              .deny[ApiError, ProductView](p, "product.mark_stock", "product", Some(id), payload, forbidden)
          else
            for {
              scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
              existing <- ProductRepo.findInScope(id, scope, p.tenantId)
              out <- existing match {
                case None => (Left(notFound): Out[ProductView]).pure[ConnectionIO]
                case Some(prev) =>
                  val reason = normStatus match {
                    case "low" => "mark_low"
                    case "out_of_stock" => "mark_out"
                    case _ => "restock"
                  }
                  val delta = if (normStatus == "in_stock" && prev.currentQty <= 0) BigDecimal(1) else BigDecimal(0)
                  MutationBoundary
                    .audited(p, "product.mark_stock", "product", Some(id), payload)(
                      for {
                        _ <- ProductRepo.recordMovement(
                          p.tenantId,
                          id,
                          delta,
                          reason,
                          req.notes.orElse(Some(s"Marked $normStatus")),
                          Some(p.userId),
                          Some(normStatus)
                        )
                        _ <- onStockTransition(p, id, Some(prev.stockStatus), normStatus)
                        updated <- ProductRepo.findInScope(id, scope, p.tenantId)
                      } yield updated.map(pvRow).toRight(notFound)
                    )
              }
            } yield out
      } yield res
      tx.transact(xa)
    }
  }

  def movements(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[List[StockMovementView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("product:view")))
          (Left(forbidden): Out[List[StockMovementView]]).pure[ConnectionIO]
        else
          for {
            scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
            prodOpt <- ProductRepo.findInScope(id, scope, p.tenantId)
            out <- prodOpt match {
              case None => (Left(notFound): Out[List[StockMovementView]]).pure[ConnectionIO]
              case Some(_) =>
                ProductRepo
                  .listMovements(id, p.tenantId)
                  .map(ms => Right(ms.map(movementView)): Out[List[StockMovementView]])
            }
          } yield out
    } yield res
    tx.transact(xa)
  }

  def recordMovement(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      req: RecordMovementReq
  ): IO[Out[StockMovementView]] =
    if (!REASONS.contains(req.reason))
      IO.pure(Left(badReq(s"reason must be one of ${REASONS.toList.sorted.mkString(", ")}")))
    else {
      val payload = Json.obj(
        "deltaQty" -> req.deltaQty.asJson,
        "reason" -> req.reason.asJson,
        "countedQty" -> req.countedQty.asJson,
        "notes" -> req.notes.asJson
      )
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
        existing <- ProductRepo.findInScope(id, scope, p.tenantId)
        res <-
          if (!authz.can(Actions.byKey("product:edit")))
            MutationBoundary.deny[ApiError, StockMovementView](
              p,
              "product.movement.record",
              "product",
              Some(id),
              payload,
              forbidden
            )
          else
            existing match {
              case None => (Left(notFound): Out[StockMovementView]).pure[ConnectionIO]
              case Some(prev) =>
                MutationBoundary
                  .audited(p, "product.movement.record", "product", Some(id), payload)(
                    for {
                      movOpt <- ProductRepo.recordMovement(
                        p.tenantId,
                        id,
                        req.deltaQty,
                        req.reason,
                        req.notes,
                        Some(p.userId),
                        explicitStatus = None,
                        countedQtyOverride = if (req.reason == "audit_count") req.countedQty else None
                      )
                      _ <- movOpt.traverse_ { mov =>
                        val recordRestock =
                          if (req.reason == "restock" && mov.deltaQty > 0)
                            ReplenishmentRepo
                              .recordPurchaseEvent(
                                p.tenantId,
                                id,
                                req.purchasedOn.getOrElse(LocalDate.now()),
                                mov.deltaQty,
                                req.unitPriceMinor,
                                req.currency,
                                req.vendorId.orElse(prev.preferredVendorId),
                                "stock_restock",
                                Some(mov.id),
                                req.notes
                              )
                              .void
                          else ().pure[ConnectionIO]
                        recordRestock *> onStockTransition(p, id, mov.previousStatus, mov.resultingStatus)
                      }
                    } yield movOpt.map(movementView).toRight(notFound)
                  )
            }
      } yield res
      tx.transact(xa)
    }

  // ── Preferred-Vendor CRUD on Product ───────────────────────────────────────

  def addProductVendor(
      xa: Transactor[IO],
      p: Principal,
      productId: UUID,
      req: ProductVendorReq
  ): IO[Out[ProductVendorView]] =
    if (req.vendorId.isEmpty && req.vendorName.forall(_.trim.isEmpty))
      IO.pure(Left(badReq("vendorId or vendorName is required")))
    else {
      val payload = Json.obj(
        "vendorId" -> req.vendorId.asJson,
        "vendorName" -> req.vendorName.asJson,
        "isPreferred" -> req.isPreferred.asJson
      )
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
        existing <- ProductRepo.findInScope(productId, scope, p.tenantId)
        res <-
          if (!authz.can(Actions.byKey("product:edit")))
            MutationBoundary.deny[ApiError, ProductVendorView](
              p,
              "product.vendor.add",
              "product",
              Some(productId),
              payload,
              forbidden
            )
          else
            existing match {
              case None => (Left(notFound): Out[ProductVendorView]).pure[ConnectionIO]
              case Some(_) =>
                ProductRepo.validateReferences(p.tenantId, None, None, None, req.vendorId, None).flatMap {
                  case Left(msg) => (Left(badReq(msg)): Out[ProductVendorView]).pure[ConnectionIO]
                  case Right(_) =>
                    MutationBoundary
                      .auditedResult(p, "product.vendor.add", "product")(
                        for {
                          v <- ProductRepo.createProductVendor(
                            p.tenantId,
                            productId,
                            req.vendorId,
                            req.vendorName,
                            req.buyUrl,
                            req.sku,
                            req.unitPriceMinor,
                            req.currency,
                            req.leadTimeDays,
                            req.isPreferred
                          )
                          row <- ProductRepo.findInScope(productId, scope, p.tenantId)
                          _ <- row.traverse_(r => indexProduct(r, p.tenantId))
                        } yield vendorView(v)
                      )(
                        targetIdOf = _ => Some(productId),
                        detailOf = v => payload.deepMerge(Json.obj("productVendorId" -> v.id.asJson))
                      )
                      .map(Right(_): Out[ProductVendorView])
                }
            }
      } yield res
      tx.transact(xa)
    }

  def updateProductVendor(
      xa: Transactor[IO],
      p: Principal,
      productId: UUID,
      pvId: UUID,
      req: ProductVendorReq
  ): IO[Out[ProductVendorView]] =
    if (req.vendorId.isEmpty && req.vendorName.forall(_.trim.isEmpty))
      IO.pure(Left(badReq("vendorId or vendorName is required")))
    else {
      val payload = Json.obj("productVendorId" -> pvId.asJson, "isPreferred" -> req.isPreferred.asJson)
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
        existing <- ProductRepo.findInScope(productId, scope, p.tenantId)
        res <-
          if (!authz.can(Actions.byKey("product:edit")))
            MutationBoundary.deny[ApiError, ProductVendorView](
              p,
              "product.vendor.update",
              "product",
              Some(productId),
              payload,
              forbidden
            )
          else
            existing match {
              case None => (Left(notFound): Out[ProductVendorView]).pure[ConnectionIO]
              case Some(_) =>
                ProductRepo.validateReferences(p.tenantId, None, None, None, req.vendorId, None).flatMap {
                  case Left(msg) => (Left(badReq(msg)): Out[ProductVendorView]).pure[ConnectionIO]
                  case Right(_) =>
                    MutationBoundary
                      .audited(p, "product.vendor.update", "product", Some(productId), payload)(
                        for {
                          vOpt <- ProductRepo.updateProductVendor(
                            p.tenantId,
                            productId,
                            pvId,
                            req.vendorId,
                            req.vendorName,
                            req.buyUrl,
                            req.sku,
                            req.unitPriceMinor,
                            req.currency,
                            req.leadTimeDays,
                            req.isPreferred
                          )
                          row <- ProductRepo.findInScope(productId, scope, p.tenantId)
                          _ <- row.traverse_(r => indexProduct(r, p.tenantId))
                        } yield vOpt.map(vendorView).toRight(notFound)
                      )
                }
            }
      } yield res
      tx.transact(xa)
    }

  def deleteProductVendor(xa: Transactor[IO], p: Principal, productId: UUID, pvId: UUID): IO[Out[OkView]] = {
    val payload = Json.obj("productVendorId" -> pvId.asJson)
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
      existing <- ProductRepo.findInScope(productId, scope, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("product:edit")))
          MutationBoundary
            .deny[ApiError, OkView](p, "product.vendor.delete", "product", Some(productId), payload, forbidden)
        else
          existing match {
            case None => (Left(notFound): Out[OkView]).pure[ConnectionIO]
            case Some(_) =>
              MutationBoundary
                .audited(p, "product.vendor.delete", "product", Some(productId), payload)(
                  ProductRepo
                    .deleteProductVendor(p.tenantId, productId, pvId)
                    .map(n => if (n > 0) Right(OkView(true)) else Left(notFound))
                )
          }
    } yield res
    tx.transact(xa)
  }

  // ── Document, Task & Shopping-List Links ───────────────────────────────────

  def linkDocument(xa: Transactor[IO], p: Principal, productId: UUID, req: LinkDocReq): IO[Out[OkView]] = {
    val payload = Json.obj("documentId" -> req.documentId.asJson, "role" -> req.role.asJson)
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
      existing <- ProductRepo.findInScope(productId, scope, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("product:edit")))
          MutationBoundary
            .deny[ApiError, OkView](p, "product.document.link", "product", Some(productId), payload, forbidden)
        else
          existing match {
            case None => (Left(notFound): Out[OkView]).pure[ConnectionIO]
            case Some(_) =>
              MutationBoundary
                .audited(p, "product.document.link", "product", Some(productId), payload)(
                  ProductRepo
                    .linkDocumentToProduct(p.tenantId, productId, req.documentId, req.role)
                    .map(ok => if (ok) Right(OkView(true)) else Left(notFound))
                )
          }
    } yield res
    tx.transact(xa)
  }

  def unlinkDocument(xa: Transactor[IO], p: Principal, productId: UUID, documentId: UUID): IO[Out[OkView]] = {
    val payload = Json.obj("documentId" -> documentId.asJson)
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
      existing <- ProductRepo.findInScope(productId, scope, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("product:edit")))
          MutationBoundary
            .deny[ApiError, OkView](p, "product.document.unlink", "product", Some(productId), payload, forbidden)
        else
          existing match {
            case None => (Left(notFound): Out[OkView]).pure[ConnectionIO]
            case Some(_) =>
              MutationBoundary
                .audited(p, "product.document.unlink", "product", Some(productId), payload)(
                  ProductRepo
                    .unlinkDocumentFromProduct(p.tenantId, productId, documentId)
                    .map(n => if (n > 0) Right(OkView(true)) else Left(notFound))
                )
          }
    } yield res
    tx.transact(xa)
  }

  def linkTask(xa: Transactor[IO], p: Principal, productId: UUID, req: LinkTaskReq): IO[Out[OkView]] = {
    val payload = Json.obj("taskId" -> req.taskId.asJson)
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
      existing <- ProductRepo.findInScope(productId, scope, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("product:edit")))
          MutationBoundary
            .deny[ApiError, OkView](p, "product.task.link", "product", Some(productId), payload, forbidden)
        else
          existing match {
            case None => (Left(notFound): Out[OkView]).pure[ConnectionIO]
            case Some(_) =>
              MutationBoundary
                .audited(p, "product.task.link", "product", Some(productId), payload)(
                  ProductRepo
                    .linkTaskToProduct(p.tenantId, productId, req.taskId)
                    .map(ok => if (ok) Right(OkView(true)) else Left(notFound))
                )
          }
    } yield res
    tx.transact(xa)
  }

  def unlinkTask(xa: Transactor[IO], p: Principal, productId: UUID, taskId: UUID): IO[Out[OkView]] = {
    val payload = Json.obj("taskId" -> taskId.asJson)
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
      existing <- ProductRepo.findInScope(productId, scope, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("product:edit")))
          MutationBoundary
            .deny[ApiError, OkView](p, "product.task.unlink", "product", Some(productId), payload, forbidden)
        else
          existing match {
            case None => (Left(notFound): Out[OkView]).pure[ConnectionIO]
            case Some(_) =>
              MutationBoundary
                .audited(p, "product.task.unlink", "product", Some(productId), payload)(
                  ProductRepo
                    .unlinkTaskFromProduct(p.tenantId, productId, taskId)
                    .map(n => if (n > 0) Right(OkView(true)) else Left(notFound))
                )
          }
    } yield res
    tx.transact(xa)
  }

  /** Propose or add a reviewable shopping-list item linked to this product (`list_items.product_id = productId`). Never
    * auto-purchases!
    */
  def proposeListItem(
      xa: Transactor[IO],
      p: Principal,
      productId: UUID,
      req: ProposeListItemReq
  ): IO[Out[ProductListItemRef]] = {
    val payload = Json.obj("listId" -> req.listId.asJson, "qty" -> req.qty.asJson)
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      canPropose = authz.can(markStockAction) || authz.can(Actions.byKey("list:propose"))
      res <-
        if (!canPropose)
          MutationBoundary.deny[ApiError, ProductListItemRef](
            p,
            "product.propose_list_item",
            "product",
            Some(productId),
            payload,
            forbidden
          )
        else
          for {
            scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
            prodOpt <- ProductRepo.findInScope(productId, scope, p.tenantId)
            out <- prodOpt match {
              case None => (Left(notFound): Out[ProductListItemRef]).pure[ConnectionIO]
              case Some(prod) =>
                val qty = req.qty.getOrElse(prod.reorderQty.map(_.toInt).getOrElse(1)).max(1)
                val isStaff = p.role == "staff"
                MutationBoundary
                  .audited(p, "product.propose_list_item", "product", Some(productId), payload)(
                    ReplenishmentRepo
                      .resolveOrCreateShoppingList(p.tenantId, req.listId, prod.propertyId, prod.vendor)
                      .flatMap {
                        case None => (Left(notFound): Out[ProductListItemRef]).pure[ConnectionIO]
                        case Some(lid) =>
                          val itemStatus = if (isStaff) "needs_approval" else "added"
                          for {
                            itemId <-
                              sql"""insert into list_items
                                      (tenant_id, list_id, product_id, name, qty, recurring, url, category, note, added_by, status)
                                    values
                                      (${p.tenantId}, $lid, $productId, ${prod.name}, $qty, true, ${prod.buyUrl},
                                       'Supplies', ${req.note}, ${p.userId}, $itemStatus)
                                    returning id""".query[UUID].unique
                            items <- ProductRepo.linkedListItems(productId, p.tenantId)
                          } yield items.find(_.id == itemId).toRight(notFound)
                      }
                  )
            }
          } yield out
    } yield res
    tx.transact(xa)
  }

  // ── Issue #18 — Persisted Purchase History & Predictive Replenishment ──────

  /** Legacy caller-supplied date forecast (`POST /api/products/forecast` — read-only calculation). */
  def forecast(xa: Transactor[IO], p: Principal, r: ForecastReq): IO[Out[ForecastResult]] = {
    val parsed = r.purchaseDates.flatMap(s => Try(LocalDate.parse(s)).toOption).sorted
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).map { a =>
      if (!a.can(Actions.byKey("product:view"))) Left(forbidden)
      else {
        val avg = ReplenishmentService.avgIntervalDays(parsed)
        val predicted = for { last <- parsed.lastOption; d <- avg } yield ReplenishmentService.predictedNext(last, d)
        val due = predicted.exists(pd => ReplenishmentService.dueSoon(pd, LocalDate.now(), r.leadDays.getOrElse(7)))
        Right(ForecastResult(avg, predicted.map(_.toString), due))
      }
    }
    tx.transact(xa)
  }

  /** Persisted tenant-scoped cadence forecast (`GET /api/products/:id/forecast`). */
  def persistedForecast(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      asOf: Option[LocalDate],
      leadDays: Option[Int]
  ): IO[Out[PersistedForecastView]] = {
    val refDate = asOf.getOrElse(LocalDate.now())
    val lead = leadDays.getOrElse(7).max(0).min(90)
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("product:view")))
          (Left(forbidden): Out[PersistedForecastView]).pure[ConnectionIO]
        else
          for {
            scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
            prodOpt <- ProductRepo.findInScope(id, scope, p.tenantId)
            out <- prodOpt match {
              case None => (Left(notFound): Out[PersistedForecastView]).pure[ConnectionIO]
              case Some(_) =>
                ReplenishmentRepo.computeForecast(id, p.tenantId, refDate, lead).map {
                  case None => Left(notFound): Out[PersistedForecastView]
                  case Some(fc) =>
                    Right(
                      PersistedForecastView(
                        id,
                        fc.cadenceDays,
                        fc.predictedDueOn,
                        fc.dueSoon,
                        fc.confidence,
                        fc.evidence
                      )
                    ): Out[PersistedForecastView]
                }
            }
          } yield out
    } yield res
    tx.transact(xa)
  }

  def listPurchaseEvents(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[List[PurchaseEventView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("product:view")))
          (Left(forbidden): Out[List[PurchaseEventView]]).pure[ConnectionIO]
        else
          for {
            scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
            prodOpt <- ProductRepo.findInScope(id, scope, p.tenantId)
            out <- prodOpt match {
              case None => (Left(notFound): Out[List[PurchaseEventView]]).pure[ConnectionIO]
              case Some(_) =>
                ReplenishmentRepo
                  .listPurchaseEvents(id, p.tenantId)
                  .map(es => Right(es.map(purchaseView)): Out[List[PurchaseEventView]])
            }
          } yield out
    } yield res
    tx.transact(xa)
  }

  def recordPurchaseEvent(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      req: RecordPurchaseEventReq
  ): IO[Out[PurchaseEventView]] = {
    val src = req.sourceType.getOrElse("manual")
    val qty = req.quantity.getOrElse(BigDecimal(1))
    if (!PURCHASE_SOURCES.contains(src))
      IO.pure(Left(badReq(s"sourceType must be one of ${PURCHASE_SOURCES.toList.sorted.mkString(", ")}")))
    else if (qty <= 0)
      IO.pure(Left(badReq("quantity must be > 0")))
    else {
      val payload = Json.obj(
        "purchasedOn" -> req.purchasedOn.asJson,
        "quantity" -> qty.asJson,
        "sourceType" -> src.asJson
      )
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
        prodOpt <- ProductRepo.findInScope(id, scope, p.tenantId)
        res <-
          if (!authz.can(Actions.byKey("product:edit")))
            MutationBoundary.deny[ApiError, PurchaseEventView](
              p,
              "product.purchase_event.record",
              "product",
              Some(id),
              payload,
              forbidden
            )
          else
            prodOpt match {
              case None => (Left(notFound): Out[PurchaseEventView]).pure[ConnectionIO]
              case Some(_) =>
                ProductRepo.validateReferences(p.tenantId, None, None, None, req.vendorId, None).flatMap {
                  case Left(msg) => (Left(badReq(msg)): Out[PurchaseEventView]).pure[ConnectionIO]
                  case Right(_) =>
                    MutationBoundary
                      .auditedResult(p, "product.purchase_event.record", "product")(
                        ReplenishmentRepo
                          .recordPurchaseEvent(
                            p.tenantId,
                            id,
                            req.purchasedOn,
                            qty,
                            req.amountMinor,
                            req.currency,
                            req.vendorId,
                            src,
                            None,
                            req.notes
                          )
                          .map(purchaseView)
                      )(
                        targetIdOf = _ => Some(id),
                        detailOf = ev => payload.deepMerge(Json.obj("purchaseEventId" -> ev.id.asJson))
                      )
                      .map(Right(_): Out[PurchaseEventView])
                }
            }
      } yield res
      tx.transact(xa)
    }
  }

  def listSuggestions(
      xa: Transactor[IO],
      p: Principal,
      status: Option[String]
  ): IO[Out[List[ReplenishmentSuggestionView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("product:view")))
          (Left(forbidden): Out[List[ReplenishmentSuggestionView]]).pure[ConnectionIO]
        else
          for {
            scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
            rows <- ReplenishmentRepo.listSuggestions(p.tenantId, status, scope)
          } yield Right(rows.map(suggestionView)): Out[List[ReplenishmentSuggestionView]]
    } yield res
    tx.transact(xa)
  }

  def runScan(xa: Transactor[IO], p: Principal, req: ScanReq): IO[Out[ScanResultView]] = {
    val asOf = req.asOf.getOrElse(LocalDate.now())
    val leadDays = req.leadDays.getOrElse(7).max(0).min(90)
    val payload = Json.obj("asOf" -> asOf.asJson, "leadDays" -> leadDays.asJson)
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("product:edit")))
          MutationBoundary
            .deny[ApiError, ScanResultView](p, "replenishment.scan", "product", None, payload, forbidden)
        else
          for {
            scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
            summary <- MutationBoundary.auditedResult(p, "replenishment.scan", "product")(
              ReplenishmentRepo.runDueScan(p.tenantId, asOf, leadDays, scope)
            )(
              targetIdOf = _ => None,
              detailOf = s =>
                payload.deepMerge(
                  Json.obj(
                    "scannedProducts" -> s.scannedProducts.asJson,
                    "createdSuggestions" -> s.createdSuggestions.asJson
                  )
                )
            )
          } yield Right(
            ScanResultView(
              summary.scannedProducts,
              summary.createdSuggestions,
              summary.skippedActive,
              summary.suggestions.map(suggestionView)
            )
          ): Out[ScanResultView]
    } yield res
    tx.transact(xa)
  }

  def reviewSuggestion(
      xa: Transactor[IO],
      p: Principal,
      suggestionId: UUID,
      req: ReviewSuggestionReq
  ): IO[Out[ReplenishmentSuggestionView]] = {
    val act = req.action.trim.toLowerCase
    if (!REVIEW_ACTIONS.contains(act))
      IO.pure(Left(badReq(s"action must be one of ${REVIEW_ACTIONS.toList.sorted.mkString(", ")}")))
    else if (act == "correct" && req.overrideCadenceDays.exists(_ <= 0))
      IO.pure(Left(badReq("overrideCadenceDays must be > 0")))
    else if (act == "correct" && req.overrideCadenceDays.isEmpty && req.excludePurchaseEventId.isEmpty)
      IO.pure(Left(badReq("correct requires overrideCadenceDays or excludePurchaseEventId")))
    else {
      val payload = Json.obj(
        "reviewAction" -> act.asJson,
        "targetListId" -> req.targetListId.asJson,
        "deferredUntil" -> req.deferredUntil.asJson,
        "overrideCadenceDays" -> req.overrideCadenceDays.asJson,
        "excludePurchaseEventId" -> req.excludePurchaseEventId.asJson
      )
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        res <-
          if (!authz.can(Actions.byKey("product:edit")))
            MutationBoundary.deny[ApiError, ReplenishmentSuggestionView](
              p,
              "replenishment.suggestion.review",
              "product",
              Some(suggestionId),
              payload,
              forbidden
            )
          else
            for {
              scope <- ProductRepo.effectivePropertyScope(p.userId, authz, p.tenantId)
              existing <- ReplenishmentRepo.findSuggestionInScope(suggestionId, scope, p.tenantId)
              out <- existing match {
                case None => (Left(suggestionNotFound): Out[ReplenishmentSuggestionView]).pure[ConnectionIO]
                case Some(s) =>
                  MutationBoundary.audited(
                    p,
                    "replenishment.suggestion.review",
                    "product",
                    Some(s.productId),
                    payload.deepMerge(Json.obj("suggestionId" -> suggestionId.asJson))
                  )(
                    (act match {
                      case "accept" =>
                        ReplenishmentRepo.acceptSuggestion(
                          suggestionId,
                          p.tenantId,
                          p.userId,
                          p.role == "staff",
                          req.targetListId
                        )
                      case "defer" =>
                        val until = req.deferredUntil.getOrElse(LocalDate.now().plusDays(7))
                        ReplenishmentRepo.deferSuggestion(suggestionId, p.tenantId, p.userId, until)
                      case "dismiss" =>
                        ReplenishmentRepo.dismissSuggestion(suggestionId, p.tenantId, p.userId)
                      case "correct" =>
                        ReplenishmentRepo.correctSuggestion(
                          suggestionId,
                          p.tenantId,
                          p.userId,
                          req.overrideCadenceDays,
                          req.excludePurchaseEventId
                        )
                    }).map(_.map(suggestionView).toRight(suggestionNotFound))
                  )
              }
            } yield out
      } yield res
      tx.transact(xa)
    }
  }

  // ── Tapir Endpoints ────────────────────────────────────────────────────────

  private lazy val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  lazy val listEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "products")
    .in(query[Option[UUID]]("propertyId"))
    .in(query[Option[UUID]]("locationId"))
    .in(query[Option[String]]("stockStatus"))
    .in(query[Option[String]]("q"))
    .errorOut(err)
    .out(jsonBody[List[ProductView]])
    .summary("Products (consumables) with property/location/stock filtering")

  lazy val reorderEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "products" / "reorder")
    .errorOut(err)
    .out(jsonBody[List[ProductView]])
    .summary("Products needing reorder (low/out)")

  lazy val createEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "products")
    .in(jsonBody[CreateReq])
    .errorOut(err)
    .out(jsonBody[ProductView])
    .summary("Add a product (Manager+)")

  lazy val detailEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id"))
    .errorOut(err)
    .out(jsonBody[ProductDetailView])
    .summary("Rich product detail with classification, suppliers, stock ledger, links & persisted forecast")

  lazy val updateEndpoint = sttp.tapir.endpoint.patch
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id"))
    .in(jsonBody[UpdateReq])
    .errorOut(err)
    .out(jsonBody[ProductView])
    .summary("Update product classification, location, supplier & stock policy (Manager+)")

  lazy val stockEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "stock")
    .in(jsonBody[StockReq])
    .errorOut(err)
    .out(jsonBody[ProductView])
    .summary("Set stock status (Manager+)")

  lazy val markStockStatusEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "stock-status")
    .in(jsonBody[MarkStockStatusReq])
    .errorOut(err)
    .out(jsonBody[ProductView])
    .summary("Mark stock low or out_of_stock (scoped Staff+) with audit & reviewable suggestion")

  lazy val movementsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "movements")
    .errorOut(err)
    .out(jsonBody[List[StockMovementView]])
    .summary("Immutable stock movement history for a product")

  lazy val recordMovementEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "movements")
    .in(jsonBody[RecordMovementReq])
    .errorOut(err)
    .out(jsonBody[StockMovementView])
    .summary("Record an immutable audited stock movement (Manager+)")

  lazy val addProductVendorEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "vendors")
    .in(jsonBody[ProductVendorReq])
    .errorOut(err)
    .out(jsonBody[ProductVendorView])
    .summary("Add a supplier / preferred vendor to a product (Manager+)")

  lazy val updateProductVendorEndpoint = sttp.tapir.endpoint.patch
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "vendors" / path[UUID]("pvId"))
    .in(jsonBody[ProductVendorReq])
    .errorOut(err)
    .out(jsonBody[ProductVendorView])
    .summary("Update a product supplier / preferred flag (Manager+)")

  lazy val deleteProductVendorEndpoint = sttp.tapir.endpoint.delete
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "vendors" / path[UUID]("pvId"))
    .errorOut(err)
    .out(jsonBody[OkView])
    .summary("Remove a product supplier link (Manager+)")

  lazy val linkProductDocEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "documents")
    .in(jsonBody[LinkDocReq])
    .errorOut(err)
    .out(jsonBody[OkView])
    .summary("Attach an existing document to a product (Manager+)")

  lazy val unlinkProductDocEndpoint = sttp.tapir.endpoint.delete
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "documents" / path[UUID]("documentId"))
    .errorOut(err)
    .out(jsonBody[OkView])
    .summary("Detach a document from a product (Manager+)")

  lazy val linkProductTaskEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "tasks")
    .in(jsonBody[LinkTaskReq])
    .errorOut(err)
    .out(jsonBody[OkView])
    .summary("Link a task to a product (Manager+)")

  lazy val unlinkProductTaskEndpoint = sttp.tapir.endpoint.delete
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "tasks" / path[UUID]("taskId"))
    .errorOut(err)
    .out(jsonBody[OkView])
    .summary("Unlink a task from a product (Manager+)")

  lazy val proposeListItemEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "propose-list-item")
    .in(jsonBody[ProposeListItemReq])
    .errorOut(err)
    .out(jsonBody[ProductListItemRef])
    .summary("Propose/add a reviewable shopping-list item for a product (scoped Staff+)")

  lazy val forecastEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "products" / "forecast")
    .in(jsonBody[ForecastReq])
    .errorOut(err)
    .out(jsonBody[ForecastResult])
    .summary("F36 — predict next purchase from caller-supplied dates")

  lazy val persistedForecastEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "forecast")
    .in(query[Option[LocalDate]]("asOf"))
    .in(query[Option[Int]]("leadDays"))
    .errorOut(err)
    .out(jsonBody[PersistedForecastView])
    .summary("Issue #18 — explainable cadence forecast from persisted tenant history")

  lazy val listPurchaseEventsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "purchase-events")
    .errorOut(err)
    .out(jsonBody[List[PurchaseEventView]])
    .summary("List persisted purchase/restock events for a product")

  lazy val recordPurchaseEventEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "products" / path[UUID]("id") / "purchase-events")
    .in(jsonBody[RecordPurchaseEventReq])
    .errorOut(err)
    .out(jsonBody[PurchaseEventView])
    .summary("Record a persisted purchase event for a product (Manager+)")

  lazy val listSuggestionsEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "products" / "replenishment" / "suggestions")
    .in(query[Option[String]]("status"))
    .errorOut(err)
    .out(jsonBody[List[ReplenishmentSuggestionView]])
    .summary("List reviewable predictive replenishment suggestions")

  lazy val scanReplenishmentEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "products" / "replenishment" / "scan")
    .in(jsonBody[ScanReq])
    .errorOut(err)
    .out(jsonBody[ScanResultView])
    .summary("Run idempotent tenant-scoped due scan for reviewable replenishment suggestions (Manager+)")

  lazy val reviewSuggestionEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "products" / "replenishment" / "suggestions" / path[UUID]("id") / "review")
    .in(jsonBody[ReviewSuggestionReq])
    .errorOut(err)
    .out(jsonBody[ReplenishmentSuggestionView])
    .summary("Accept, defer, dismiss, or correct a replenishment suggestion (Manager+)")

  // Static sub-paths MUST precede `/api/products/{id}` so Tapir routes cleanly
  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    reorderEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => reorder(xa, p)),
    forecastEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: ForecastReq) => forecast(xa, p, r)),
    listSuggestionsEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (st: Option[String]) => listSuggestions(xa, p, st)),
    scanReplenishmentEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: ScanReq) => runScan(xa, p, r)),
    reviewSuggestionEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (sid, r) => reviewSuggestion(xa, p, sid, r) }),
    listEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (pid, lid, st, q) => listFiltered(xa, p, pid, lid, st, q) }),
    createEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateReq) => create(xa, p, r)),
    detailEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => detail(xa, p, id)),
    updateEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => update(xa, p, id, r) }),
    stockEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => setStock(xa, p, id, r.status) }),
    markStockStatusEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => markStockStatus(xa, p, id, r) }),
    movementsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => movements(xa, p, id)),
    recordMovementEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => recordMovement(xa, p, id, r) }),
    addProductVendorEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => addProductVendor(xa, p, id, r) }),
    updateProductVendorEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, pvId, r) => updateProductVendor(xa, p, id, pvId, r) }),
    deleteProductVendorEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, pvId) => deleteProductVendor(xa, p, id, pvId) }),
    linkProductDocEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => linkDocument(xa, p, id, r) }),
    unlinkProductDocEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, docId) => unlinkDocument(xa, p, id, docId) }),
    linkProductTaskEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => linkTask(xa, p, id, r) }),
    unlinkProductTaskEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, taskId) => unlinkTask(xa, p, id, taskId) }),
    proposeListItemEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => proposeListItem(xa, p, id, r) }),
    persistedForecastEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, asOf, lead) => persistedForecast(xa, p, id, asOf, lead) }),
    listPurchaseEventsEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => listPurchaseEvents(xa, p, id)),
    recordPurchaseEventEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => recordPurchaseEvent(xa, p, id, r) })
  )

  lazy val endpoints: List[AnyEndpoint] = List(
    reorderEndpoint,
    forecastEndpoint,
    listSuggestionsEndpoint,
    scanReplenishmentEndpoint,
    reviewSuggestionEndpoint,
    listEndpoint,
    createEndpoint,
    detailEndpoint,
    updateEndpoint,
    stockEndpoint,
    markStockStatusEndpoint,
    movementsEndpoint,
    recordMovementEndpoint,
    addProductVendorEndpoint,
    updateProductVendorEndpoint,
    deleteProductVendorEndpoint,
    linkProductDocEndpoint,
    unlinkProductDocEndpoint,
    linkProductTaskEndpoint,
    unlinkProductTaskEndpoint,
    proposeListItemEndpoint,
    persistedForecastEndpoint,
    listPurchaseEventsEndpoint,
    recordPurchaseEventEndpoint
  )
}
