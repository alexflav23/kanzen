package com.kanzen.api

import cats.effect.IO
import com.kanzen.asset.{AssetRepo, GroupRepo, RestructureRepo}
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.identity.UserRepo
import com.kanzen.tenant.TenantRepo
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.util.UUID

/** Issue #30 — End-to-end PostgreSQL integration suite covering:
  *   1. Isolated CSV staging (`staged`), column mapping + validation (`validated`), scope checks, duplicate detection,
  *      inline row fixes, `skip` / `update_existing`, and refusal without explicit human confirmation. 2. Idempotent &
  *      resumable commit (skipping rows that already carry `committed_entity_id`), integer minor-unit preservation,
  *      `summary_report` artifact, and clean `undo` (restoring `update_existing` snapshots + soft-deleting newly
  *      imported rows) with strict 2-tenant isolation. 3. Extended non-destructive restructure operations (`regroup`,
  *      `convert`, `reallocate`) + `reverse` (`undo`), enforcing minor-unit basis conservation (`sum(after) ==
  *      sum(before)`).
  */
object OnboardingAndRestructureM4IT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private def freshPrincipal(xa: Transactor[IO], prefix: String): IO[Principal] =
    for {
      tid <- TenantRepo.create(s"$prefix-${UUID.randomUUID().toString.take(8)}", s"Estate $prefix").transact(xa)
      u <- UserRepo
        .createInTenant(s"Principal $prefix", s"p-${tid.toString.take(8)}@m4onb.test", "principal", tid)
        .transact(xa)
    } yield Principal(u.id, u.id.toString, u.email, "principal", None, tid)

  test("1. CSV import staging -> mapping/validation -> inline fix & update_existing -> resumable commit -> undo") {
    xa =>
      for {
        pA <- freshPrincipal(xa, "impA")
        pB <- freshPrincipal(xa, "impB")
        catA <- AssetRepo.createCategory("Watches", None, pA.tenantId).transact(xa)

        // Existing asset in Tenant A to test duplicate detection + update_existing + snapshot undo
        existingAsset <- Assets
          .create(
            xa,
            pA,
            Assets.CreateReq(
              "Royal Oak 15202",
              Some("Audemars Piguet"),
              catA,
              Some("watch"),
              "unique",
              1,
              None,
              Some(3500000L),
              Some("GBP"),
              None,
              None,
              None
            )
          )
          .map(_.toOption.get)

        // Stage 3-row CSV: Row 1 = duplicate of existingAsset, Row 2 = missing currency error, Row 3 = clean new asset
        csv =
          """Asset Name,Brand,Price,Currency,Serial
            |Royal Oak 15202,Audemars Piguet,42000.00,GBP,AP-15202
            |Broken Vase,Ming,500.00,,MV-01
            |Submariner Date,Rolex,11500.50,GBP,RLX-99""".stripMargin

        staged <- Onboarding
          .stageImport(xa, pA, Onboarding.UploadImportReq("assets", "watches.csv", csv, Some("idem-batch-1")))
          .map(_.toOption.get)
        // Cross-tenant isolation: Tenant B gets 404 on Tenant A's batch
        bSeesABatch <- Onboarding.getBatch(xa, pB, staged.batch.id)

        mapped <- Onboarding
          .applyMapping(
            xa,
            pA,
            staged.batch.id,
            Onboarding.ApplyMappingReq(
              Map(
                "Asset Name" -> "title",
                "Brand" -> "maker",
                "Price" -> "cost_major",
                "Currency" -> "currency",
                "Serial" -> "attr:serial"
              )
            )
          )
          .map(_.toOption.get)

        row1 = mapped.rows.find(_.rowNumber == 1).get
        row2 = mapped.rows.find(_.rowNumber == 2).get
        row3 = mapped.rows.find(_.rowNumber == 3).get

        // Unconfirmed commit rejected (house rule!)
        unconfirmed <- Onboarding.commitBatch(xa, pA, staged.batch.id, Onboarding.CommitImportReq(confirmed = false))
        // Commit while Row 2 has validation error rejected
        blockedByErr <- Onboarding.commitBatch(xa, pA, staged.batch.id, Onboarding.CommitImportReq(confirmed = true))

        // Toggle Row 1 to update_existing, and fix Row 2 inline by adding Currency = GBP
        _ <- Onboarding
          .updateRow(
            xa,
            pA,
            staged.batch.id,
            row1.id,
            Onboarding.UpdateImportRowReq(resolution = Some("update_existing"))
          )
          .map(_.toOption.get)
        fixedRow2 <- Onboarding
          .updateRow(
            xa,
            pA,
            staged.batch.id,
            row2.id,
            Onboarding.UpdateImportRowReq(rawData = Some(row2.rawData + ("Currency" -> "GBP")))
          )
          .map(_.toOption.get)

        // Simulate resumability: pre-populate committed_entity_id on Row 3 to prove commit skips already-committed rows!
        preCreatedId <- RestructureRepo
          .createBare(
            pA.userId,
            "Submariner Date",
            Some(catA),
            None,
            Some(1150050L),
            Some("GBP"),
            None,
            None,
            pA.tenantId
          )
          .transact(xa)
        _ <-
          sql"update bulk_import_rows set committed_entity_id = $preCreatedId where id = ${row3.id} and tenant_id = ${pA.tenantId}".update.run
            .transact(xa)

        committed1 <- Onboarding
          .commitBatch(xa, pA, staged.batch.id, Onboarding.CommitImportReq(confirmed = true))
          .map(_.toOption.get)
        // Re-running commit is idempotent!
        committed2 <- Onboarding
          .commitBatch(xa, pA, staged.batch.id, Onboarding.CommitImportReq(confirmed = true))
          .map(_.toOption.get)

        costDuringCommit <- RestructureRepo.assetCost(existingAsset.id, pA.tenantId).transact(xa)

        // Undo batch restores existingAsset's cost back to 3500000L and soft-deletes newly imported rows!
        bTriesUndoA <- Onboarding.undoBatch(xa, pB, staged.batch.id)
        undone <- Onboarding.undoBatch(xa, pA, staged.batch.id).map(_.toOption.get)
        costAfterUndo <- RestructureRepo.assetCost(existingAsset.id, pA.tenantId).transact(xa)
        preCreatedDeleted <- AssetRepo.exists(preCreatedId, pA.tenantId).transact(xa)
      } yield expect.eql("staged", staged.batch.status) and
        expect(bSeesABatch.left.exists(_._1.code == 404)) and
        expect.eql("validated", mapped.batch.status) and
        expect(row1.duplicateOfId.contains(existingAsset.id)) and
        expect(row2.validationErrors.exists(_.contains("currency"))) and
        expect(unconfirmed.left.exists(_._1.code == 400)) and
        expect(blockedByErr.left.exists(_._1.code == 400)) and
        expect(fixedRow2.validationErrors.isEmpty) and
        expect(!committed1.alreadyCommitted) and
        expect(committed2.alreadyCommitted) and
        expect.eql(Some(1), committed1.batch.summaryReport.hcursor.get[Int]("importedCount").toOption) and
        expect.eql(Some(1), committed1.batch.summaryReport.hcursor.get[Int]("updatedCount").toOption) and
        expect.eql(Some(1), committed1.batch.summaryReport.hcursor.get[Int]("alreadyCommittedCount").toOption) and
        expect.eql(Some(4200000L), costDuringCommit) and
        expect(bTriesUndoA.left.exists(_._1.code == 404)) and
        expect.eql("undone", undone.batch.status) and
        expect.eql(Some(3500000L), costAfterUndo) and
        expect(!preCreatedDeleted)
  }

  test("2. extended non-destructive restructure: regroup, convert, and reallocate conserve cost & reverse cleanly") {
    xa =>
      for {
        p <- freshPrincipal(xa, "rst")
        cat1 <- AssetRepo.createCategory("Furniture", None, p.tenantId).transact(xa)
        cat2 <- AssetRepo.createCategory("Collectibles", None, p.tenantId).transact(xa)
        grpId <- GroupRepo.create(p.userId, "Dining Suite", "set", None, p.tenantId).transact(xa)

        parentId <- RestructureRepo
          .createBare(p.userId, "Dining Table", Some(cat1), None, Some(200000L), Some("GBP"), None, None, p.tenantId)
          .transact(xa)
        chair1 <- RestructureRepo
          .createBare(p.userId, "Chair 1", Some(cat1), None, Some(60000L), Some("GBP"), None, None, p.tenantId)
          .transact(xa)
        chair2 <- RestructureRepo
          .createBare(p.userId, "Chair 2", Some(cat1), None, Some(40000L), Some("GBP"), None, None, p.tenantId)
          .transact(xa)

        // 1. Regroup chairs into grpId + under parentId (self-parent cycle rejected!)
        cycleRegroup <- Restructure.regroup(
          xa,
          p,
          Restructure.RegroupReq(List(chair1), parentAssetId = Some(chair1))
        )
        regrouped <- Restructure
          .regroup(
            xa,
            p,
            Restructure.RegroupReq(
              List(chair1, chair2),
              targetGroupId = Some(grpId),
              parentAssetId = Some(parentId),
              confirmed = Some(true),
              note = Some("Pair with dining table")
            )
          )
          .map(_.toOption.get)
        membersDuring <- GroupRepo.members(grpId, p.tenantId).transact(xa)
        _ <- Restructure.reverse(xa, p, regrouped.opId).map(_.toOption.get)
        membersAfterUndo <- GroupRepo.members(grpId, p.tenantId).transact(xa)
        chair1ParentAfterUndo <-
          sql"select parent_asset_id from assets where id = $chair1".query[Option[UUID]].unique.transact(xa)

        // 2. Convert chair1 from unique(1) -> grouped_quantity(4) & cat2 while preserving 60000 GBP cost, then undo!
        converted <- Restructure
          .convert(
            xa,
            p,
            Restructure.ConvertReq(
              chair1,
              targetTrackingMode = Some("grouped_quantity"),
              targetQuantity = Some(4),
              targetCategoryId = Some(cat2),
              targetVertical = Some("furniture"),
              confirmed = Some(true)
            )
          )
          .map(_.toOption.get)
        _ <- Restructure.reverse(xa, p, converted.opId).map(_.toOption.get)
        chair1Restored <- AssetRepo.get(chair1, p.tenantId).transact(xa).map(_.get)

        // 3. Reallocate cost basis between chair1 (60000) and chair2 (40000) -> total 100000 minor units
        badNonConserving <- Restructure.reallocate(
          xa,
          p,
          Restructure.ReallocateReq(
            List(
              Restructure.AssetAllocationIn(chair1, costMinor = Some(70000L)),
              Restructure.AssetAllocationIn(chair2, costMinor = Some(40000L)) // 110000 != 100000!
            ),
            mode = Some("explicit"),
            confirmed = Some(true)
          )
        )
        reallocated <- Restructure
          .reallocate(
            xa,
            p,
            Restructure.ReallocateReq(
              List(
                Restructure.AssetAllocationIn(chair1, weight = Some(1L)),
                Restructure.AssetAllocationIn(chair2, weight = Some(3L))
              ),
              mode = Some("proportional"),
              confirmed = Some(true)
            )
          )
          .map(_.toOption.get)
        c1During <- RestructureRepo.assetCost(chair1, p.tenantId).transact(xa)
        c2During <- RestructureRepo.assetCost(chair2, p.tenantId).transact(xa)
        _ <- Restructure.reverse(xa, p, reallocated.opId).map(_.toOption.get)
        c1Undo <- RestructureRepo.assetCost(chair1, p.tenantId).transact(xa)
        c2Undo <- RestructureRepo.assetCost(chair2, p.tenantId).transact(xa)
        doubleUndo <- Restructure.reverse(xa, p, reallocated.opId)
      } yield expect(cycleRegroup.left.exists(_._1.code == 400)) and
        expect.eql(2, membersDuring.size) and
        expect(membersAfterUndo.isEmpty) and
        expect.eql(None, chair1ParentAfterUndo) and
        expect.eql("grouped_quantity", converted.trackingMode) and
        expect.eql(4, converted.quantity) and
        expect.eql(Some(60000L), converted.preservedCostMinor) and
        expect.eql("unique", chair1Restored.trackingMode) and
        expect.eql(1, chair1Restored.quantity) and
        expect.eql(Some(cat1), chair1Restored.categoryId) and
        expect(badNonConserving.left.exists(_._1.code == 400)) and
        expect.eql(100000L, reallocated.totalMinor) and
        expect.eql(Some(25000L), c1During) and
        expect.eql(Some(75000L), c2During) and
        expect.eql(Some(60000L), c1Undo) and
        expect.eql(Some(40000L), c2Undo) and
        expect(doubleUndo.left.exists(_._1.code == 409))
  }
}
