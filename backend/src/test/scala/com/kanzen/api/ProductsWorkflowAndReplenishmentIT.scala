package com.kanzen.api

import cats.effect.IO
import com.kanzen.api.Products._
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.docs.DocumentRepo
import com.kanzen.identity.UserRepo
import com.kanzen.tenant.TenantRepo
import com.kanzen.vendor.VendorRepo
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.time.LocalDate
import java.util.UUID

/** End-to-end PostgreSQL integration suite for Milestone 4 Issues #18 & #22:
  *   - Product detail, classification/taxonomy, property/location scope, preferred-vendor CRUD, immutable stock
  *     movements, document/task/shopping-list links, and search indexing (#22).
  *   - Appropriately scoped Staff marking low/out_of_stock with audit + domain event + reviewable suggestion, and
  *     strict property scope enforcement (#22).
  *   - Persisted tenant purchase history + receipt line-item integration + idempotent due scan + accept/defer/dismiss/
  *     correct review workflow with zero cross-tenant leakage and zero auto-purchasing (#18).
  */
object ProductsWorkflowAndReplenishmentIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private def setupHousehold(xa: Transactor[IO], label: String): IO[(UUID, Principal, Principal, Principal)] = {
    val slug = s"m4-$label-${UUID.randomUUID().toString.take(8)}"
    (for {
      tid <- TenantRepo.create(slug, s"Estate $label")
      pr <- UserRepo.createInTenant(s"Principal $label", s"principal@$slug.test", "principal", tid)
      mg <- UserRepo.createInTenant(s"Manager $label", s"manager@$slug.test", "manager", tid)
      st <- UserRepo.createInTenant(s"Staff $label", s"staff@$slug.test", "staff", tid)
    } yield (
      tid,
      Principal(pr.id, s"p-$slug", pr.email, "principal", None, tid),
      Principal(mg.id, s"m-$slug", mg.email, "manager", None, tid),
      Principal(st.id, s"s-$slug", st.email, "staff", None, tid)
    )).transact(xa)
  }

  test(
    "Issue #22 — complete product detail, taxonomy, location, supplier CRUD, immutable movements, links & search"
  ) { xa =>
    for {
      hh <- setupHousehold(xa, "detail")
      (tid, principal, manager, _) = hh
      propA <- Properties
        .create(
          xa,
          manager,
          Properties.CreateReq("Belgravia House", None, Some("uk"), Some("house"), Some("owned"), "GBP")
        )
        .map(_.toOption.get)
      pantry <- Locations
        .create(xa, manager, Locations.CreateReq(propA.id, None, "room", "Butler Pantry", Some("G"), None, None))
        .map(_.toOption.get)
      tax <- Extensibility
        .createTaxonomy(xa, principal, Extensibility.CreateTaxonomyReq("Household Supplies", "product"))
        .map(_.toOption.get)
      node <- Extensibility
        .addNode(xa, principal, tax.id, Extensibility.NodeReq(None, "Coffee & Tea"))
        .map(_.toOption.get)
      vendor <- VendorRepo
        .insert(manager.userId, tid, "Monmouth Coffee Co", "business", Some("groceries"), None, None, Some(5))
        .transact(xa)
      doc <- DocumentRepo
        .insert(
          UUID.randomUUID(),
          manager.userId,
          tid,
          "monmouth-spec.pdf",
          "manual",
          Some("application/pdf"),
          Some(2048L),
          s"docs/$tid/monmouth.pdf",
          s"sha-${UUID.randomUUID()}",
          "household",
          "manual",
          Some(propA.id)
        )
        .transact(xa)
      proj <- Tasks.createProject(xa, manager, Tasks.CreateProjectReq("Pantry Ops", Some(propA.id))).map(_.toOption.get)
      task <- Tasks
        .create(xa, manager, Tasks.CreateTaskReq(proj.id, "Clean espresso grinder", None, None))
        .map(_.toOption.get)

      uniqueToken = s"GeishaRoast${UUID.randomUUID().toString.filter(_.isLetterOrDigit).take(6)}"
      created <- Products
        .create(
          xa,
          manager,
          CreateReq(
            name = s"Espresso Beans $uniqueToken",
            preferredSpec = Some("Single origin whole bean"),
            unit = Some("kg"),
            propertyId = Some(propA.id),
            locationId = Some(pantry.id),
            taxonomyNodeId = Some(node.id),
            preferredVendorId = Some(vendor.id),
            currentQty = Some(BigDecimal(5)),
            minStockQty = Some(BigDecimal(2)),
            reorderQty = Some(BigDecimal(4)),
            manualCadenceDays = Some(BigDecimal(14))
          )
        )
        .map(_.toOption.get)

      // Add two suppliers and switch preferred supplier
      v1 <- Products
        .addProductVendor(
          xa,
          manager,
          created.id,
          ProductVendorReq(
            vendorId = Some(vendor.id),
            buyUrl = Some("https://monmouthcoffee.co.uk/beans"),
            sku = Some("MON-1KG"),
            unitPriceMinor = Some(2800L),
            currency = Some("GBP"),
            leadTimeDays = Some(2),
            isPreferred = true
          )
        )
        .map(_.toOption.get)
      v2 <- Products
        .addProductVendor(
          xa,
          manager,
          created.id,
          ProductVendorReq(
            vendorName = Some("Harrods Food Hall"),
            buyUrl = Some("https://harrods.com/coffee"),
            sku = Some("HRD-ESP"),
            unitPriceMinor = Some(3400L),
            currency = Some("GBP"),
            leadTimeDays = Some(1),
            isPreferred = false
          )
        )
        .map(_.toOption.get)
      _ <- Products
        .updateProductVendor(
          xa,
          manager,
          created.id,
          v2.id,
          ProductVendorReq(
            vendorName = Some("Harrods Food Hall"),
            buyUrl = Some("https://harrods.com/coffee"),
            sku = Some("HRD-ESP-V2"),
            unitPriceMinor = Some(3300L),
            currency = Some("GBP"),
            leadTimeDays = Some(1),
            isPreferred = true
          )
        )
        .map(_.toOption.get)

      // Record audited consumption (-4 -> resulting 1 <= min 2 -> transitions to low!)
      mov1 <- Products
        .recordMovement(
          xa,
          manager,
          created.id,
          RecordMovementReq(deltaQty = BigDecimal(-4), reason = "consumption", notes = Some("Weekend house guests"))
        )
        .map(_.toOption.get)

      // Attach document, task, and propose shopping-list item
      _ <- Products.linkDocument(xa, manager, created.id, LinkDocReq(doc.id, Some("spec_sheet"))).map(_.toOption.get)
      _ <- Products.linkTask(xa, manager, created.id, LinkTaskReq(task.id)).map(_.toOption.get)
      listItem <- Products
        .proposeListItem(xa, manager, created.id, ProposeListItemReq(None, Some(4), Some("Restock pantry")))
        .map(_.toOption.get)

      // Fetch full detail + filtered list + full-text search
      det <- Products.detail(xa, manager, created.id).map(_.toOption.get)
      filteredHit <- Products
        .listFiltered(xa, manager, Some(propA.id), Some(pantry.id), Some("low"), None)
        .map(_.toOption.get)
      searchRes <- Search.search(xa, manager, uniqueToken).map(_.toOption.get)

      // Delete non-preferred vendor
      _ <- Products.deleteProductVendor(xa, manager, created.id, v1.id).map(_.toOption.get)
      detAfterDel <- Products.detail(xa, manager, created.id).map(_.toOption.get)
    } yield expect.eql(BigDecimal(1), mov1.resultingQty) and
      expect.eql("low", mov1.resultingStatus) and
      expect.eql("low", det.product.stockStatus) and
      expect.eql(Some("Butler Pantry"), det.product.locationName) and
      expect.eql(Some("Coffee & Tea"), det.product.taxonomyNodeName) and
      expect.eql(Some("Harrods Food Hall"), det.product.vendor) and
      expect(det.movements.size >= 2) and // initial restock + weekend consumption
      expect(det.documents.exists(_.id == doc.id)) and
      expect(det.tasks.exists(_.id == task.id)) and
      expect(det.listItems.exists(_.id == listItem.id)) and
      expect(det.suggestions.exists(_.status == "pending")) and
      expect(filteredHit.exists(_.id == created.id)) and
      expect(searchRes.hits.exists(h => h.entityType == "product" && h.entityId == created.id)) and
      expect.eql(1, detAfterDel.vendors.size)
  }

  test(
    "Issue #22 — strict property scope isolates Staff across list/detail/movements/vendors while permitting scoped low/out with audit"
  ) { xa =>
    for {
      hh <- setupHousehold(xa, "scope")
      (tid, _, manager, staffScoped) = hh
      propAllowed <- Properties
        .create(
          xa,
          manager,
          Properties.CreateReq("Mayfair Flat", None, Some("uk"), Some("apartment"), Some("owned"), "GBP")
        )
        .map(_.toOption.get)
      propOther <- Properties
        .create(
          xa,
          manager,
          Properties.CreateReq("Gstaad Chalet", None, Some("ch"), Some("house"), Some("owned"), "CHF")
        )
        .map(_.toOption.get)

      // Restrict staffScoped strictly to propAllowed
      _ <- sql"""insert into user_property_scopes (tenant_id, user_id, property_id)
                 values ($tid, ${staffScoped.userId}, ${propAllowed.id})""".update.run.transact(xa)

      allowedProd <- Products
        .create(
          xa,
          manager,
          CreateReq("Firewood Birch Logs", Some("Kiln dried"), Some("crate"), propertyId = Some(propAllowed.id))
        )
        .map(_.toOption.get)
      otherProd <- Products
        .create(
          xa,
          manager,
          CreateReq("Chalet Fondue Gruyere", Some("Aged"), Some("wheel"), propertyId = Some(propOther.id))
        )
        .map(_.toOption.get)

      // Staff sees only propAllowed product in list, and gets 404 on out-of-scope product detail/movements/stock-status
      staffList <- Products.list(xa, staffScoped).map(_.toOption.get)
      staffOtherDetail <- Products.detail(xa, staffScoped, otherProd.id)
      staffOtherMoves <- Products.movements(xa, staffScoped, otherProd.id)
      staffMarksOtherOut <- Products.markStockStatus(
        xa,
        staffScoped,
        otherProd.id,
        MarkStockStatusReq("out_of_stock", Some("Should 404"))
      )

      // Staff CAN mark in-scope product out_of_stock with full audit + immutable movement + reviewable suggestion!
      markedOut <- Products
        .markStockStatus(
          xa,
          staffScoped,
          allowedProd.id,
          MarkStockStatusReq("out_of_stock", Some("Used last crate for drawing room hearth"))
        )
        .map(_.toOption.get)

      // Staff CANNOT mark in_stock or add vendors (403 audited deny)
      staffMarksInStock <- Products.markStockStatus(xa, staffScoped, allowedProd.id, MarkStockStatusReq("in_stock"))
      staffAddsVendor <- Products.addProductVendor(
        xa,
        staffScoped,
        allowedProd.id,
        ProductVendorReq(vendorName = Some("Unauthorized Supplier"), isPreferred = true)
      )

      // Verify audit log, outbox event, immutable movement, and reviewable suggestion (no auto-order!)
      auditAllowCount <- sql"""select count(*) from audit_log_entries
                               where tenant_id = $tid and actor_id = ${staffScoped.userId}
                                 and action = 'product.mark_stock' and outcome = 'allow'"""
        .query[Long]
        .unique
        .transact(xa)
      auditDenyCount <- sql"""select count(*) from audit_log_entries
                              where tenant_id = $tid and actor_id = ${staffScoped.userId}
                                and outcome = 'denied'"""
        .query[Long]
        .unique
        .transact(xa)
      outboxCount <- sql"""select count(*) from event_outbox
                           where tenant_id = $tid and event_type = 'product.out_of_stock'
                             and aggregate_id = ${allowedProd.id}"""
        .query[Long]
        .unique
        .transact(xa)
      det <- Products.detail(xa, staffScoped, allowedProd.id).map(_.toOption.get)
    } yield expect.eql(List(allowedProd.id), staffList.map(_.id)) and
      expect(staffOtherDetail.left.exists(_._1.code == 404)) and
      expect(staffOtherMoves.left.exists(_._1.code == 404)) and
      expect(staffMarksOtherOut.left.exists(_._1.code == 404)) and
      expect.eql("out_of_stock", markedOut.stockStatus) and
      expect(staffMarksInStock.left.exists(_._1.code == 403)) and
      expect(staffAddsVendor.left.exists(_._1.code == 403)) and
      expect.eql(1L, auditAllowCount) and
      expect(auditDenyCount >= 2L) and
      expect.eql(1L, outboxCount) and
      expect(det.movements.exists(m => m.reason == "mark_out" && m.actorId.contains(staffScoped.userId))) and
      expect(det.suggestions.exists(s => s.triggerKind == "out_of_stock" && s.status == "pending"))
  }

  test(
    "Issue #18 — persisted purchase + receipt history drives due scans, accept/defer/dismiss/correct reviews, and isolates tenants"
  ) { xa =>
    val today = LocalDate.now()
    for {
      hhA <- setupHousehold(xa, "repA")
      (tidA, _, mgrA, _) = hhA
      hhB <- setupHousehold(xa, "repB")
      (_, _, mgrB, _) = hhB

      // Create product in Tenant A and Tenant B
      milkA <- Products
        .create(
          xa,
          mgrA,
          CreateReq(
            "Daylesford Organic Milk",
            Some("Whole 2L"),
            Some("bottle"),
            currentQty = Some(BigDecimal(2)),
            reorderQty = Some(BigDecimal(3))
          )
        )
        .map(_.toOption.get)
      _ <- Products
        .addProductVendor(
          xa,
          mgrA,
          milkA.id,
          ProductVendorReq(
            vendorName = Some("Daylesford"),
            buyUrl = Some("https://daylesford.com/milk"),
            unitPriceMinor = Some(350L),
            currency = Some("GBP"),
            isPreferred = true
          )
        )
        .map(_.toOption.get)

      milkB <- Products
        .create(xa, mgrB, CreateReq("Daylesford Organic Milk", Some("Whole 2L"), Some("bottle")))
        .map(_.toOption.get)

      // Persist 3 purchases in Tenant A: two via manual events (today-28, today-14) + one linked receipt line (today-7)
      _ <- Products
        .recordPurchaseEvent(
          xa,
          mgrA,
          milkA.id,
          RecordPurchaseEventReq(purchasedOn = today.minusDays(28), quantity = Some(BigDecimal(2)))
        )
        .map(_.toOption.get)
      outlierEv <- Products
        .recordPurchaseEvent(
          xa,
          mgrA,
          milkA.id,
          RecordPurchaseEventReq(
            purchasedOn = today.minusDays(200),
            quantity = Some(BigDecimal(1)),
            notes = Some("Old outlier")
          )
        )
        .map(_.toOption.get)
      _ <- Products
        .recordPurchaseEvent(
          xa,
          mgrA,
          milkA.id,
          RecordPurchaseEventReq(purchasedOn = today.minusDays(14), quantity = Some(BigDecimal(2)))
        )
        .map(_.toOption.get)
      recId <-
        sql"""insert into receipts (tenant_id, owner_id, kind, merchant, total_minor, currency, status, receipt_date)
                     values ($tidA, ${mgrA.userId}, 'receipt', 'Daylesford', 700, 'GBP', 'confirmed', ${today.minusDays(
            7
          )})
                     returning id""".query[UUID].unique.transact(xa)
      _ <-
        sql"""insert into receipt_line_items (tenant_id, receipt_id, line_no, description, total_minor, currency, product_id, quantity, status)
                 values ($tidA, $recId, 1, 'Organic Milk', 700, 'GBP', ${milkA.id}, 2, 'confirmed')""".update.run
          .transact(xa)

      // Forecast in Tenant A derives cadence (~7d after trimming 172d gap) and predicts due today; Tenant B has insufficient_history!
      fcA <- Products.persistedForecast(xa, mgrA, milkA.id, Some(today), Some(7)).map(_.toOption.get)
      fcB <- Products.persistedForecast(xa, mgrB, milkB.id, Some(today), Some(7)).map(_.toOption.get)
      bReadsAForecast <- Products.persistedForecast(xa, mgrB, milkA.id, Some(today), Some(7))

      // Run idempotent due scan in Tenant A
      scan1 <- Products.runScan(xa, mgrA, ScanReq(Some(today), Some(7))).map(_.toOption.get)
      scan2 <- Products.runScan(xa, mgrA, ScanReq(Some(today), Some(7))).map(_.toOption.get)
      sug1 = scan1.suggestions.find(_.productId == milkA.id).get

      // Cross-tenant review attempt returns 404
      bReviewsASug <- Products.reviewSuggestion(xa, mgrB, sug1.id, ReviewSuggestionReq("dismiss"))

      // 1) Correct suggestion: exclude outlier event + override cadence to 10 days
      corrected <- Products
        .reviewSuggestion(
          xa,
          mgrA,
          sug1.id,
          ReviewSuggestionReq(
            action = "correct",
            overrideCadenceDays = Some(BigDecimal(10)),
            excludePurchaseEventId = Some(outlierEv.id)
          )
        )
        .map(_.toOption.get)

      // 2) Defer suggestion until today + 14 days -> subsequent scan skips snoozed product!
      deferred <- Products
        .reviewSuggestion(
          xa,
          mgrA,
          sug1.id,
          ReviewSuggestionReq(action = "defer", deferredUntil = Some(today.plusDays(14)))
        )
        .map(_.toOption.get)
      scanWhileDeferred <- Products.runScan(xa, mgrA, ScanReq(Some(today), Some(7))).map(_.toOption.get)

      // Advance asOf past deferredUntil (today + 15 days) -> scan creates fresh pending suggestion, then accept -> shopping list item!
      scanAfterDefer <- Products.runScan(xa, mgrA, ScanReq(Some(today.plusDays(15)), Some(7))).map(_.toOption.get)
      sug2 = scanAfterDefer.suggestions.find(_.productId == milkA.id).get
      accepted <- Products
        .reviewSuggestion(xa, mgrA, sug2.id, ReviewSuggestionReq(action = "accept"))
        .map(_.toOption.get)

      // Dismiss a third suggestion on another product and verify dismissal feedback stays strictly in Tenant A
      soapA <- Products
        .create(
          xa,
          mgrA,
          CreateReq("Aesop Hand Wash", None, Some("bottle"), manualCadenceDays = Some(BigDecimal(20)))
        )
        .map(_.toOption.get)
      _ <- Products
        .recordPurchaseEvent(xa, mgrA, soapA.id, RecordPurchaseEventReq(purchasedOn = today.minusDays(18)))
        .map(_.toOption.get)
      soapScan <- Products.runScan(xa, mgrA, ScanReq(Some(today), Some(7))).map(_.toOption.get)
      soapSug = soapScan.suggestions.find(_.productId == soapA.id).get
      _ <- Products.reviewSuggestion(xa, mgrA, soapSug.id, ReviewSuggestionReq("dismiss")).map(_.toOption.get)
      soapFcAfterDismiss <- Products.persistedForecast(xa, mgrA, soapA.id, Some(today), Some(7)).map(_.toOption.get)
      fcBStillIsolated <- Products.persistedForecast(xa, mgrB, milkB.id, Some(today), Some(7)).map(_.toOption.get)

      detMilkA <- Products.detail(xa, mgrA, milkA.id).map(_.toOption.get)
    } yield expect(fcA.dueSoon) and
      expect(fcA.confidence >= 0.40) and
      expect(corrected.confidence >= BigDecimal(0.85)) and
      expect.eql(4, fcA.evidence.sampleSize) and
      expect(fcA.evidence.outlierIntervalsDays.nonEmpty) and
      expect.eql("insufficient_history", fcB.evidence.regime) and
      expect(fcB.predictedDueOn.isEmpty) and
      expect(bReadsAForecast.left.exists(_._1.code == 404)) and
      expect.eql(1, scan1.createdSuggestions) and
      expect.eql(0, scan2.createdSuggestions) and
      expect.eql(1, scan2.skippedActive) and
      expect(bReviewsASug.left.exists(_._1.code == 404)) and
      expect.eql(Some(BigDecimal(10)), corrected.overrideCadenceDays) and
      expect.eql("deferred", deferred.status) and
      expect.eql(0, scanWhileDeferred.createdSuggestions) and
      expect.eql(1, scanAfterDefer.createdSuggestions) and
      expect.eql("accepted", accepted.status) and
      expect(accepted.targetListId.isDefined) and
      expect(accepted.createdListItemId.isDefined) and
      expect(detMilkA.listItems.exists(i => accepted.createdListItemId.contains(i.id) && i.qty == 3)) and
      expect.eql(1, soapFcAfterDismiss.evidence.dismissalCount) and
      expect(soapFcAfterDismiss.cadenceDays.exists(_ > 20.0)) and
      expect.eql(0, fcBStillIsolated.evidence.dismissalCount)
  }
}
