package com.kanzen.replenishment

import cats.data.NonEmptyList
import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json
import io.circe.generic.auto._
import io.circe.syntax._

import java.time.{Instant, LocalDate}
import java.util.UUID

final case class PurchaseEventRow(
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

final case class ReplenishmentSuggestionRow(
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

final case class ScanSummary(
    scannedProducts: Int,
    createdSuggestions: Int,
    skippedActive: Int,
    suggestions: List[ReplenishmentSuggestionRow]
)

/** Issue #18 — Persisted purchase history & reviewable replenishment repository. Strictly scoped to `tenantId`; never
  * auto-purchases.
  */
object ReplenishmentRepo {

  /** Materialize any linked `receipt_line_items` and `restock` stock movements into `product_purchase_events`
    * idempotently within `tenantId`.
    */
  def syncDerivedHistory(tenantId: UUID, productId: Option[UUID] = None): ConnectionIO[Int] = {
    val prodReceiptFilter = productId.fold(Fragment.empty)(pid => fr"and rli.product_id = $pid")
    val prodMoveFilter = productId.fold(Fragment.empty)(pid => fr"and m.product_id = $pid")

    val fromReceipts =
      (fr"""insert into product_purchase_events
              (tenant_id, product_id, purchased_on, quantity, amount_minor, currency, source_type, source_id, notes)
            select rli.tenant_id,
                   rli.product_id,
                   coalesce(r.receipt_date, r.created_at::date),
                   greatest(coalesce(rli.quantity, 1), 1),
                   rli.total_minor,
                   coalesce(rli.currency, r.currency),
                   'receipt',
                   rli.id,
                   r.merchant
            from receipt_line_items rli
            join receipts r on r.id = rli.receipt_id and r.tenant_id = $tenantId
            join products p on p.id = rli.product_id and p.tenant_id = $tenantId and p.deleted_at is null
            where rli.tenant_id = $tenantId
              and rli.product_id is not null
              and rli.status <> 'ignored' """ ++ prodReceiptFilter ++
        fr"""on conflict (tenant_id, product_id, source_type, source_id) where source_id is not null
             do nothing""").update.run

    val fromRestocks =
      (fr"""insert into product_purchase_events
              (tenant_id, product_id, purchased_on, quantity, source_type, source_id, notes)
            select m.tenant_id,
                   m.product_id,
                   m.created_at::date,
                   greatest(m.delta_qty, 1),
                   'stock_restock',
                   m.id,
                   m.notes
            from product_stock_movements m
            join products p on p.id = m.product_id and p.tenant_id = $tenantId and p.deleted_at is null
            where m.tenant_id = $tenantId
              and m.reason = 'restock'
              and m.delta_qty > 0 """ ++ prodMoveFilter ++
        fr"""on conflict (tenant_id, product_id, source_type, source_id) where source_id is not null
             do nothing""").update.run

    for {
      n1 <- fromReceipts
      n2 <- fromRestocks
    } yield n1 + n2
  }

  def recordPurchaseEvent(
      tenantId: UUID,
      productId: UUID,
      purchasedOn: LocalDate,
      quantity: BigDecimal,
      amountMinor: Option[Long],
      currency: Option[String],
      vendorId: Option[UUID],
      sourceType: String,
      sourceId: Option[UUID],
      notes: Option[String]
  ): ConnectionIO[PurchaseEventRow] =
    sql"""insert into product_purchase_events
            (tenant_id, product_id, purchased_on, quantity, amount_minor, currency, vendor_id, source_type, source_id, notes)
          values ($tenantId, $productId, $purchasedOn, $quantity, $amountMinor, $currency, $vendorId, $sourceType, $sourceId, $notes)
          returning id, product_id, purchased_on, quantity, amount_minor, currency, vendor_id, source_type, source_id, excluded, notes, created_at"""
      .query[PurchaseEventRow]
      .unique

  def listPurchaseEvents(productId: UUID, tenantId: UUID): ConnectionIO[List[PurchaseEventRow]] =
    sql"""select id, product_id, purchased_on, quantity, amount_minor, currency, vendor_id, source_type, source_id, excluded, notes, created_at
          from product_purchase_events
          where product_id = $productId and tenant_id = $tenantId
          order by purchased_on desc, created_at desc"""
      .query[PurchaseEventRow]
      .to[List]

  /** Unified read-only observations for `GET /api/products/:id/forecast` (includes persisted `product_purchase_events`
    * plus any not-yet-synced `receipt_line_items` and `restock` movements within `tenantId`).
    */
  def observationsFor(productId: UUID, tenantId: UUID): ConnectionIO[List[PurchaseObservation]] =
    for {
      persisted <- sql"""select id, purchased_on, quantity::double precision, excluded, source_type, source_id
                         from product_purchase_events
                         where product_id = $productId and tenant_id = $tenantId
                         order by purchased_on asc"""
        .query[(UUID, LocalDate, Double, Boolean, String, Option[UUID])]
        .to[List]
      knownReceiptIds = persisted.collect { case (_, _, _, _, "receipt", Some(sid)) => sid }.toSet
      knownRestockIds = persisted.collect { case (_, _, _, _, "stock_restock", Some(sid)) => sid }.toSet
      extraReceipts <-
        sql"""select rli.id, coalesce(r.receipt_date, r.created_at::date), coalesce(rli.quantity, 1)::double precision
                             from receipt_line_items rli
                             join receipts r on r.id = rli.receipt_id and r.tenant_id = $tenantId
                             where rli.product_id = $productId and rli.tenant_id = $tenantId and rli.status <> 'ignored'"""
          .query[(UUID, LocalDate, Double)]
          .to[List]
      extraRestocks <- sql"""select id, created_at::date, delta_qty::double precision
                             from product_stock_movements
                             where product_id = $productId and tenant_id = $tenantId and reason = 'restock' and delta_qty > 0"""
        .query[(UUID, LocalDate, Double)]
        .to[List]
    } yield {
      val base = persisted.map { case (id, d, q, ex, st, _) => PurchaseObservation(Some(id), d, q, ex, st) }
      val recObs = extraReceipts
        .filterNot { case (rid, _, _) => knownReceiptIds.contains(rid) }
        .map { case (rid, d, q) => PurchaseObservation(Some(rid), d, math.max(1.0, q), excluded = false, "receipt") }
      val moveObs = extraRestocks
        .filterNot { case (mid, _, _) => knownRestockIds.contains(mid) }
        .map { case (mid, d, q) =>
          PurchaseObservation(Some(mid), d, math.max(1.0, q), excluded = false, "stock_restock")
        }
      base ++ recObs ++ moveObs
    }

  /** Fetch tenant-scoped feedback state (`latestOverrideCadence`, `dismissalCount`) for a product. */
  def feedbackFor(productId: UUID, tenantId: UUID): ConnectionIO[(Option[Double], Int)] =
    for {
      overrideOpt <- sql"""select override_cadence_days::double precision
                           from replenishment_suggestions
                           where product_id = $productId and tenant_id = $tenantId and override_cadence_days is not null
                           order by coalesce(reviewed_at, created_at) desc
                           limit 1"""
        .query[Double]
        .option
      dismissed <- sql"""select count(*)
                         from replenishment_suggestions
                         where product_id = $productId and tenant_id = $tenantId and status = 'dismissed'"""
        .query[Int]
        .unique
    } yield (overrideOpt, dismissed)

  def computeForecast(
      productId: UUID,
      tenantId: UUID,
      asOf: LocalDate,
      leadDays: Int
  ): ConnectionIO[Option[CadenceAnalysis]] =
    sql"""select manual_cadence_days::double precision
          from products
          where id = $productId and tenant_id = $tenantId and deleted_at is null"""
      .query[Option[Double]]
      .option
      .flatMap {
        case None => Option.empty[CadenceAnalysis].pure[ConnectionIO]
        case Some(manualOpt) =>
          for {
            obs <- observationsFor(productId, tenantId)
            fb <- feedbackFor(productId, tenantId)
            (overrideOpt, dismissed) = fb
          } yield Some(ReplenishmentService.analyze(obs, asOf, leadDays, manualOpt, overrideOpt, dismissed))
      }

  private final case class SuggestionCore(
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
      overrideCadenceDays: Option[BigDecimal]
  )

  private final case class SuggestionAudit(
      targetListId: Option[UUID],
      targetListName: Option[String],
      createdListItemId: Option[UUID],
      reviewedBy: Option[UUID],
      reviewedAt: Option[Instant],
      createdAt: Instant
  )

  private def toSuggestionRow(c: SuggestionCore, a: SuggestionAudit): ReplenishmentSuggestionRow =
    ReplenishmentSuggestionRow(
      c.id,
      c.productId,
      c.productName,
      c.propertyId,
      c.propertyName,
      c.locationName,
      c.preferredVendorName,
      c.preferredBuyUrl,
      c.triggerKind,
      c.predictedDueOn,
      c.cadenceDays,
      c.confidence,
      c.evidence,
      c.status,
      c.deferredUntil,
      c.overrideCadenceDays,
      a.targetListId,
      a.targetListName,
      a.createdListItemId,
      a.reviewedBy,
      a.reviewedAt,
      a.createdAt
    )

  private def querySuggestions(whereExtra: Fragment, tenantId: UUID): ConnectionIO[List[ReplenishmentSuggestionRow]] =
    (fr"""select s.id,
                 s.product_id,
                 p.name,
                 p.property_id,
                 pr.name,
                 loc.name,
                 coalesce(pv.vendor_name, vd.name),
                 pv.buy_url,
                 s.trigger_kind,
                 s.predicted_due_on,
                 s.cadence_days,
                 s.confidence,
                 s.evidence,
                 s.status,
                 s.deferred_until,
                 s.override_cadence_days,
                 s.target_list_id,
                 sl.name,
                 s.created_list_item_id,
                 s.reviewed_by,
                 s.reviewed_at,
                 s.created_at
          from replenishment_suggestions s
          join products p on p.id = s.product_id and p.tenant_id = $tenantId and p.deleted_at is null
          left join properties pr on pr.id = p.property_id and pr.tenant_id = $tenantId and pr.deleted_at is null
          left join locations loc on loc.id = p.location_id and loc.tenant_id = $tenantId and loc.deleted_at is null
          left join vendors vd on vd.id = p.preferred_vendor_id and vd.tenant_id = $tenantId and vd.deleted_at is null
          left join lateral (
            select vendor_name, buy_url
            from product_vendors
            where product_id = p.id and tenant_id = $tenantId
            order by preferred desc, created_at asc
            limit 1
          ) pv on true
          left join shopping_lists sl on sl.id = s.target_list_id and sl.tenant_id = $tenantId
          where s.tenant_id = $tenantId """ ++ whereExtra ++
      fr"""order by
             case s.status when 'pending' then 0 when 'deferred' then 1 when 'accepted' then 2 else 3 end,
             s.predicted_due_on asc nulls last,
             s.created_at desc""")
      .query[(SuggestionCore, SuggestionAudit)]
      .to[List]
      .map(_.map { case (c, a) => toSuggestionRow(c, a) })

  def listSuggestions(
      tenantId: UUID,
      status: Option[String],
      propertyScope: Option[Set[UUID]],
      productId: Option[UUID] = None
  ): ConnectionIO[List[ReplenishmentSuggestionRow]] = {
    val statusFrag = status.filter(_.nonEmpty).fold(Fragment.empty)(st => fr"and s.status = $st")
    val prodFrag = productId.fold(Fragment.empty)(pid => fr"and s.product_id = $pid")
    propertyScope match {
      case Some(allowed) =>
        NonEmptyList.fromList(allowed.toList) match {
          case None => List.empty[ReplenishmentSuggestionRow].pure[ConnectionIO]
          case Some(nel) =>
            querySuggestions(statusFrag ++ prodFrag ++ fr"and" ++ Fragments.in(fr"p.property_id", nel), tenantId)
        }
      case None =>
        querySuggestions(statusFrag ++ prodFrag, tenantId)
    }
  }

  def findSuggestionInScope(
      suggestionId: UUID,
      propertyScope: Option[Set[UUID]],
      tenantId: UUID
  ): ConnectionIO[Option[ReplenishmentSuggestionRow]] =
    listSuggestions(tenantId, None, propertyScope).map(_.find(_.id == suggestionId))

  /** Ensure a reviewable `pending` suggestion exists when a product transitions to `low` or `out_of_stock` (Issue #22
    * F35 deferral — never auto-purchases!).
    */
  def ensureStockTransitionSuggestion(
      tenantId: UUID,
      productId: UUID,
      triggerKind: String,
      asOf: LocalDate = LocalDate.now()
  ): ConnectionIO[UUID] =
    for {
      existing <- sql"""select id from replenishment_suggestions
                        where tenant_id = $tenantId and product_id = $productId and status = 'pending'
                        order by created_at desc limit 1"""
        .query[UUID]
        .option
      sid <- existing match {
        case Some(id) =>
          sql"""update replenishment_suggestions
                set trigger_kind = case when $triggerKind = 'out_of_stock' then 'out_of_stock' else trigger_kind end,
                    predicted_due_on = least(coalesce(predicted_due_on, $asOf), $asOf)
                where id = $id and tenant_id = $tenantId""".update.run
            .as(id)
        case None =>
          for {
            forecastOpt <- computeForecast(productId, tenantId, asOf, leadDays = 7)
            cadence = forecastOpt.flatMap(_.cadenceDays).map(BigDecimal(_))
            conf = BigDecimal(forecastOpt.map(f => math.max(0.75, f.confidence)).getOrElse(0.85))
            evJson = forecastOpt
              .map(_.evidence.asJson)
              .getOrElse(
                Json.obj(
                  "regime" -> triggerKind.asJson,
                  "explanation" -> s"Product marked $triggerKind; proposed for replenishment review.".asJson
                )
              )
            createdId <- sql"""insert into replenishment_suggestions
                                 (tenant_id, product_id, trigger_kind, predicted_due_on, cadence_days, confidence, evidence, status)
                               values ($tenantId, $productId, $triggerKind, $asOf, $cadence, $conf, $evJson, 'pending')
                               returning id"""
              .query[UUID]
              .unique
          } yield createdId
      }
    } yield sid

  /** Run an idempotent tenant-scoped replenishment scan creating reviewable `pending` suggestions for due or low/out
    * products without duplicating active `pending` or active `deferred` (`deferred_until > asOf`) suggestions.
    */
  def runDueScan(
      tenantId: UUID,
      asOf: LocalDate,
      leadDays: Int,
      propertyScope: Option[Set[UUID]]
  ): ConnectionIO[ScanSummary] =
    for {
      _ <- syncDerivedHistory(tenantId)
      products <- {
        val base = fr"""select id, stock_status, manual_cadence_days::double precision
                        from products
                        where tenant_id = $tenantId and deleted_at is null"""
        propertyScope match {
          case Some(allowed) =>
            NonEmptyList.fromList(allowed.toList) match {
              case None => List.empty[(UUID, String, Option[Double])].pure[ConnectionIO]
              case Some(nel) =>
                (base ++ fr"and" ++ Fragments.in(fr"property_id", nel))
                  .query[(UUID, String, Option[Double])]
                  .to[List]
            }
          case None => base.query[(UUID, String, Option[Double])].to[List]
        }
      }
      outcomes <- products.traverse { case (pid, stockStatus, manualOpt) =>
        for {
          activeBlocking <- sql"""select exists(
                                    select 1 from replenishment_suggestions
                                    where tenant_id = $tenantId
                                      and product_id = $pid
                                      and (
                                        status = 'pending'
                                        or (status = 'deferred' and deferred_until is not null and deferred_until > $asOf)
                                      )
                                  )"""
            .query[Boolean]
            .unique
          obs <- observationsFor(pid, tenantId)
          fb <- feedbackFor(pid, tenantId)
          analysis = ReplenishmentService.analyze(obs, asOf, leadDays, manualOpt, fb._1, fb._2)
          isStockLowOrOut = stockStatus == "low" || stockStatus == "out" || stockStatus == "out_of_stock"
          shouldPropose = analysis.dueSoon || isStockLowOrOut
          flag <-
            if (!shouldPropose) (0, 0).pure[ConnectionIO]
            else if (activeBlocking) (0, 1).pure[ConnectionIO]
            else {
              val trigger =
                if (stockStatus == "out" || stockStatus == "out_of_stock") "out_of_stock"
                else if (stockStatus == "low") "low_stock"
                else "cadence_scan"
              val dueDate = analysis.predictedDueOn.orElse(if (isStockLowOrOut) Some(asOf) else None)
              val cadence = analysis.cadenceDays.map(BigDecimal(_))
              val conf = BigDecimal(if (isStockLowOrOut && analysis.confidence == 0.0) 0.80 else analysis.confidence)
              val evJson = analysis.evidence.asJson
              sql"""insert into replenishment_suggestions
                      (tenant_id, product_id, trigger_kind, predicted_due_on, cadence_days, confidence, evidence, status)
                    values ($tenantId, $pid, $trigger, $dueDate, $cadence, $conf, $evJson, 'pending')""".update.run
                .as((1, 0))
            }
        } yield flag
      }
      created = outcomes.map(_._1).sum
      skipped = outcomes.map(_._2).sum
      active <- listSuggestions(tenantId, Some("pending"), propertyScope)
    } yield ScanSummary(products.size, created, skipped, active)

  /** Resolve or create a tenant-scoped household shopping list to receive accepted replenishment items (never
    * auto-orders!).
    */
  def resolveOrCreateShoppingList(
      tenantId: UUID,
      preferredListId: Option[UUID],
      propertyId: Option[UUID],
      vendorName: Option[String]
  ): ConnectionIO[Option[UUID]] =
    preferredListId match {
      case Some(lid) =>
        sql"""select id from shopping_lists
              where id = $lid and tenant_id = $tenantId and deleted_at is null"""
          .query[UUID]
          .option
      case None =>
        sql"""select id from shopping_lists
              where tenant_id = $tenantId
                and deleted_at is null
                and status = 'active'
              order by (property_id is not distinct from $propertyId) desc, created_at asc
              limit 1"""
          .query[UUID]
          .option
          .flatMap {
            case Some(id) => (Some(id): Option[UUID]).pure[ConnectionIO]
            case None =>
              sql"""insert into shopping_lists (tenant_id, property_id, name, vendor, type, status)
                    values ($tenantId, $propertyId, 'Household Replenishment', $vendorName, 'household', 'active')
                    returning id"""
                .query[UUID]
                .unique
                .map(Some(_))
          }
    }

  /** Accept a replenishment suggestion: creates a reviewable `list_items` row (`status = 'added'` for Manager+,
    * `'needs_approval'` for Staff) linked via `product_id` — NEVER places an automatic order!
    */
  def acceptSuggestion(
      suggestionId: UUID,
      tenantId: UUID,
      reviewerId: UUID,
      proposedByStaff: Boolean,
      targetListIdOpt: Option[UUID]
  ): ConnectionIO[Option[ReplenishmentSuggestionRow]] =
    sql"""select s.product_id,
                 p.name,
                 p.property_id,
                 greatest(coalesce(round(p.reorder_qty)::int, 1), 1),
                 coalesce(pv.vendor_name, vd.name),
                 pv.buy_url,
                 pv.unit_price_minor,
                 pv.currency
          from replenishment_suggestions s
          join products p on p.id = s.product_id and p.tenant_id = $tenantId and p.deleted_at is null
          left join vendors vd on vd.id = p.preferred_vendor_id and vd.tenant_id = $tenantId and vd.deleted_at is null
          left join lateral (
            select vendor_name, buy_url, unit_price_minor, currency
            from product_vendors
            where product_id = p.id and tenant_id = $tenantId
            order by preferred desc, created_at asc
            limit 1
          ) pv on true
          where s.id = $suggestionId and s.tenant_id = $tenantId"""
      .query[(UUID, String, Option[UUID], Int, Option[String], Option[String], Option[Long], Option[String])]
      .option
      .flatMap {
        case None => Option.empty[ReplenishmentSuggestionRow].pure[ConnectionIO]
        case Some((prodId, prodName, propId, qty, vendorName, buyUrl, unitPrice, currency)) =>
          resolveOrCreateShoppingList(tenantId, targetListIdOpt, propId, vendorName).flatMap {
            case None => Option.empty[ReplenishmentSuggestionRow].pure[ConnectionIO]
            case Some(listId) =>
              val itemStatus = if (proposedByStaff) "needs_approval" else "added"
              val estTotal = unitPrice.map(_ * qty.toLong)
              for {
                itemId <- sql"""insert into list_items
                                  (tenant_id, list_id, product_id, name, qty, recurring, url, category, note, est_price_minor, currency, added_by, status)
                                values
                                  ($tenantId, $listId, $prodId, $prodName, $qty, true, $buyUrl, 'Replenishment',
                                   'Proposed from predictive replenishment', $estTotal, $currency, $reviewerId, $itemStatus)
                                returning id"""
                  .query[UUID]
                  .unique
                _ <- sql"""update replenishment_suggestions
                           set status = 'accepted',
                               target_list_id = $listId,
                               created_list_item_id = $itemId,
                               reviewed_by = $reviewerId,
                               reviewed_at = now()
                           where id = $suggestionId and tenant_id = $tenantId""".update.run
                updated <- findSuggestionInScope(suggestionId, None, tenantId)
              } yield updated
          }
      }

  def deferSuggestion(
      suggestionId: UUID,
      tenantId: UUID,
      reviewerId: UUID,
      deferredUntil: LocalDate
  ): ConnectionIO[Option[ReplenishmentSuggestionRow]] =
    for {
      n <- sql"""update replenishment_suggestions
                 set status = 'deferred',
                     deferred_until = $deferredUntil,
                     reviewed_by = $reviewerId,
                     reviewed_at = now()
                 where id = $suggestionId and tenant_id = $tenantId""".update.run
      res <- if (n > 0) findSuggestionInScope(suggestionId, None, tenantId) else Option.empty.pure[ConnectionIO]
    } yield res

  def dismissSuggestion(
      suggestionId: UUID,
      tenantId: UUID,
      reviewerId: UUID
  ): ConnectionIO[Option[ReplenishmentSuggestionRow]] =
    for {
      n <- sql"""update replenishment_suggestions
                 set status = 'dismissed',
                     reviewed_by = $reviewerId,
                     reviewed_at = now()
                 where id = $suggestionId and tenant_id = $tenantId""".update.run
      res <- if (n > 0) findSuggestionInScope(suggestionId, None, tenantId) else Option.empty.pure[ConnectionIO]
    } yield res

  /** User correction: optionally override cadence days and/or exclude an outlier purchase event strictly within
    * `tenantId`, then recompute prediction & evidence on the suggestion!
    */
  def correctSuggestion(
      suggestionId: UUID,
      tenantId: UUID,
      reviewerId: UUID,
      overrideCadenceDays: Option[BigDecimal],
      excludePurchaseEventId: Option[UUID],
      asOf: LocalDate = LocalDate.now(),
      leadDays: Int = 7
  ): ConnectionIO[Option[ReplenishmentSuggestionRow]] =
    sql"""select product_id from replenishment_suggestions
          where id = $suggestionId and tenant_id = $tenantId"""
      .query[UUID]
      .option
      .flatMap {
        case None => Option.empty[ReplenishmentSuggestionRow].pure[ConnectionIO]
        case Some(productId) =>
          for {
            _ <- excludePurchaseEventId.traverse_ { evId =>
              sql"""update product_purchase_events
                    set excluded = true
                    where id = $evId and product_id = $productId and tenant_id = $tenantId""".update.run.void
            }
            _ <- overrideCadenceDays.traverse_ { ov =>
              sql"""update products
                    set manual_cadence_days = $ov
                    where id = $productId and tenant_id = $tenantId""".update.run.void
            }
            _ <- sql"""update replenishment_suggestions
                       set override_cadence_days = coalesce($overrideCadenceDays, override_cadence_days),
                           reviewed_by = $reviewerId,
                           reviewed_at = now()
                       where id = $suggestionId and tenant_id = $tenantId""".update.run
            recomputed <- computeForecast(productId, tenantId, asOf, leadDays)
            _ <- recomputed.traverse_ { f =>
              val cad = f.cadenceDays.map(BigDecimal(_))
              val conf = BigDecimal(f.confidence)
              val ev = f.evidence.asJson
              sql"""update replenishment_suggestions
                    set cadence_days = $cad,
                        predicted_due_on = ${f.predictedDueOn},
                        confidence = $conf,
                        evidence = $ev
                    where id = $suggestionId and tenant_id = $tenantId""".update.run.void
            }
            updated <- findSuggestionInScope(suggestionId, None, tenantId)
          } yield updated
      }
}
