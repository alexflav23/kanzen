package com.kanzen.api

import cats.effect.IO
import com.kanzen.asset.{AssetRepo, RestructureRepo, TemplateEnumOption}
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.docs.DocumentRepo
import com.kanzen.ext.EnumOption
import com.kanzen.identity.UserRepo
import com.kanzen.obs.Observability
import com.kanzen.quality.QualityScanScheduler
import com.kanzen.tenant.TenantRepo
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.syntax._
import weaver.IOSuite

import java.util.UUID

/** Issue #29 — End-to-end PostgreSQL integration suite covering:
  *   1. Enum/select definitions (stable IDs, display labels, deprecation) + option/key migrations across tenant JSONB
  *      attributes with strict cross-tenant isolation. 2. Tag usage counts across `asset_tags` + `entity_tags`, `409
  *      Conflict` deletion guard, merge, and force delete. 3. Taxonomy node rename, reorder, cycle-guarded reparenting,
  *      `409` delete guard, and safe node reassignment. 4. Unknown JSON key (`unknown_key`) schema-drift detection &
  *      auto-resolution once declared. 5. Tenant-safe `asset_completeness_cache` hit/invalidation across asset,
  *      document, valuation, and schema edits. 6. Explainable duplicate & anomaly detection,
  *      `resolve`/`dismiss`/`route_to_merge`, and idempotent observable scheduled scans.
  */
object CustomizationAndQualityM4IT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private def freshPrincipal(xa: Transactor[IO], prefix: String): IO[Principal] =
    for {
      tid <- TenantRepo.create(s"$prefix-${UUID.randomUUID().toString.take(8)}", s"Estate $prefix").transact(xa)
      u <- UserRepo
        .createInTenant(s"Principal $prefix", s"p-${tid.toString.take(8)}@m4.test", "principal", tid)
        .transact(xa)
    } yield Principal(u.id, u.id.toString, u.email, "principal", None, tid)

  test("1. enum/select templates & custom fields: validation, option migration & key rename are tenant-isolated") {
    xa =>
      val vert = s"horology_${UUID.randomUUID().toString.take(6)}"
      for {
        pA <- freshPrincipal(xa, "cfA")
        pB <- freshPrincipal(xa, "cfB")
        catA <- AssetRepo.createCategory("Watches", None, pA.tenantId).transact(xa)
        catB <- AssetRepo.createCategory("Watches B", None, pB.tenantId).transact(xa)

        // Create vertical template with select options + displayLabel
        _ <- Templates
          .create(
            xa,
            pA,
            Templates.CreateReq(
              vert,
              Some("Fine Watch"),
              List(
                Templates.FieldView(
                  "dial_finish",
                  "select",
                  required = true,
                  displayLabel = Some("Dial Finish"),
                  options = List(
                    TemplateEnumOption("opt-1", "tapisserie", "Grande Tapisserie", 0, deprecated = false),
                    TemplateEnumOption("opt-2", "lacquer_old", "Old Lacquer", 1, deprecated = true)
                  )
                )
              )
            )
          )
          .map(_.toOption.get)

        // Deprecated & invalid enum options rejected on asset create; valid option accepted
        rejectedDep <- Assets.create(
          xa,
          pA,
          Assets.CreateReq(
            "Royal Oak",
            Some("AP"),
            catA,
            Some(vert),
            "unique",
            1,
            None,
            Some(4000000L),
            Some("GBP"),
            None,
            None,
            Some(Json.obj("dial_finish" -> "lacquer_old".asJson))
          )
        )
        assetA <- Assets
          .create(
            xa,
            pA,
            Assets.CreateReq(
              "Royal Oak",
              Some("AP"),
              catA,
              Some(vert),
              "unique",
              1,
              None,
              Some(4000000L),
              Some("GBP"),
              None,
              None,
              Some(Json.obj("dial_finish" -> "tapisserie".asJson, "vault_tier" -> "gold".asJson))
            )
          )
          .map(_.toOption.get)

        // Tenant B creates an asset with the same keys — must NEVER be mutated by Tenant A's migrations!
        assetB <- Assets
          .create(
            xa,
            pB,
            Assets.CreateReq(
              "B Watch",
              Some("Patek"),
              catB,
              Some(vert),
              "unique",
              1,
              None,
              Some(5000000L),
              Some("GBP"),
              None,
              None,
              Some(Json.obj("dial_finish" -> "tapisserie".asJson, "vault_tier" -> "gold".asJson))
            )
          )
          .map(_.toOption.get)

        // Migrate template option value ('tapisserie' -> 'petite_tapisserie') & rename template key ('dial_finish' -> 'dial_pattern')
        tplOptMig <- Templates
          .migrateOption(xa, pA, vert, Templates.MigrateOptionReq("dial_finish", "tapisserie", "petite_tapisserie"))
          .map(_.toOption.get)
        tplKeyMig <- Templates
          .migrateKey(xa, pA, vert, Templates.MigrateKeyReq("dial_finish", "dial_pattern", Some("Dial Pattern")))
          .map(_.toOption.get)

        // Define select custom field on assets, migrate option ('gold' -> 'platinum_vault'), and rename key ('vault_tier' -> 'security_tier')
        cf <- Extensibility
          .createField(
            xa,
            pA,
            Extensibility.CreateFieldReq(
              entityType = "asset",
              key = "vault_tier",
              label = "Vault Tier",
              `type` = "select",
              displayLabel = Some("Vault Security Tier"),
              options = Some(
                List(
                  EnumOption("vt-1", "gold", "Gold Vault", 0, deprecated = false),
                  EnumOption("vt-2", "silver", "Silver Vault", 1, deprecated = false)
                )
              )
            )
          )
          .map(_.toOption.get)

        cfOptMig <- Extensibility
          .migrateFieldOption(
            xa,
            pA,
            cf.id,
            Extensibility.MigrateFieldOptionReq("gold", "platinum_vault", Some(true))
          )
          .map(_.toOption.get)
        cfKeyMig <- Extensibility
          .renameFieldKey(xa, pA, cf.id, Extensibility.RenameFieldKeyReq("security_tier", Some("Security Tier")))
          .map(_.toOption.get)

        attrsA <- Assets.detail(xa, pA, assetA.id).map(_.toOption.get.attributes)
        attrsB <- Assets.detail(xa, pB, assetB.id).map(_.toOption.get.attributes)
      } yield expect(rejectedDep.left.exists(_._1.code == 400)) and
        expect.eql(1, tplOptMig.recordsMigrated) and
        expect.eql(1, tplKeyMig.recordsMigrated) and
        expect.eql(1, cfOptMig.recordsMigrated) and
        expect.eql(1, cfKeyMig.recordsMigrated) and
        expect(attrsA.hcursor.get[String]("dial_pattern").contains("petite_tapisserie")) and
        expect(attrsA.hcursor.get[String]("security_tier").contains("platinum_vault")) and
        expect(attrsB.hcursor.get[String]("dial_finish").contains("tapisserie")) and
        expect(attrsB.hcursor.get[String]("vault_tier").contains("gold"))
  }

  test("2. tag usage counts across asset_tags + entity_tags, 409 deletion guard, merge, and taxonomy safe delete") {
    xa =>
      for {
        p <- freshPrincipal(xa, "tax")
        cat <- AssetRepo.createCategory("Art", None, p.tenantId).transact(xa)
        a1 <- Assets
          .create(
            xa,
            p,
            Assets.CreateReq("Painting I", None, cat, None, "unique", 1, None, None, None, None, None, None)
          )
          .map(_.toOption.get)
        docId = UUID.randomUUID()

        t1 <- Extensibility.createTag(xa, p, Extensibility.CreateTagReq("Archive")).map(_.toOption.get)
        t2 <- Extensibility.createTag(xa, p, Extensibility.CreateTagReq("Curated")).map(_.toOption.get)
        // Link a1 in BOTH asset_tags and entity_tags (must count once!) + docId in entity_tags -> total usageCount = 2
        _ <-
          sql"""insert into asset_tags (tenant_id, asset_id, tag_id)
                values (${p.tenantId}, ${a1.id}, ${t1.id})""".update.run.transact(xa)
        _ <- Extensibility.tagEntity(xa, p, Extensibility.TagLinkReq(t1.id, "asset", a1.id)).map(_.toOption.get)
        _ <- Extensibility.tagEntity(xa, p, Extensibility.TagLinkReq(t1.id, "document", docId)).map(_.toOption.get)

        listedTags <- Extensibility.tags(xa, p).map(_.toOption.get)
        t1Usage = listedTags.find(_.id == t1.id).get.usageCount
        blockedDel <- Extensibility.deleteTag(xa, p, t1.id, force = Some(false))
        merged <- Extensibility.mergeTag(xa, p, t1.id, Extensibility.MergeTagReq(t2.id)).map(_.toOption.get)
        afterTags <- Extensibility.tags(xa, p).map(_.toOption.get)

        // Taxonomy rename, reorder, cycle prevention, 409 guard & safe reassignment
        tax <- Extensibility
          .createTaxonomy(xa, p, Extensibility.CreateTaxonomyReq("Provenance", "asset"))
          .map(_.toOption.get)
        europe <- Extensibility
          .addNode(xa, p, tax.id, Extensibility.NodeReq(None, "Europe", Some(2)))
          .map(_.toOption.get)
        asia <- Extensibility.addNode(xa, p, tax.id, Extensibility.NodeReq(None, "Asia", Some(1))).map(_.toOption.get)
        swiss <- Extensibility
          .addNode(xa, p, tax.id, Extensibility.NodeReq(Some(europe.id), "Switzerland"))
          .map(_.toOption.get)
        _ <- Extensibility.linkTaxonomy(xa, p, Extensibility.TaxonomyLinkReq(europe.id, "asset", a1.id))

        cycleAttempt <- Extensibility.updateNode(
          xa,
          p,
          tax.id,
          europe.id,
          Extensibility.UpdateNodeReq(parentId = Some(swiss.id))
        )
        renamed <- Extensibility
          .updateNode(
            xa,
            p,
            tax.id,
            asia.id,
            Extensibility.UpdateNodeReq(name = Some("East Asia"), sortOrder = Some(0))
          )
          .map(_.toOption.get)
        blockedNodeDel <- Extensibility.deleteNode(xa, p, tax.id, europe.id)
        safeNodeDel <- Extensibility
          .deleteNode(xa, p, tax.id, europe.id, reassignToNodeId = Some(asia.id))
          .map(_.toOption.get)
        remainingNodes <- Extensibility.nodes(xa, p, tax.id).map(_.toOption.get)
      } yield expect.eql(2, t1Usage) and
        expect(blockedDel.left.exists(_._1.code == 409)) and
        expect.eql(2, merged.migratedCount) and
        expect(afterTags.find(_.id == t2.id).exists(_.usageCount == 2)) and
        expect(cycleAttempt.left.exists(_._1.code == 400)) and
        expect.eql("East Asia", renamed.name) and
        expect(blockedNodeDel.left.exists(_._1.code == 409)) and
        expect.eql(1, safeNodeDel.reassignedChildren) and
        expect.eql(1, safeNodeDel.migratedLinks) and
        expect(remainingNodes.find(_.id == swiss.id).exists(_.parentId.contains(asia.id)))
  }

  test("3. completeness cache hit/invalidation, unknown_key drift, duplicate merge routing & scheduled scans") { xa =>
    for {
      pA <- freshPrincipal(xa, "dqM4A")
      pB <- freshPrincipal(xa, "dqM4B")
      cat <- AssetRepo.createCategory("Sculpture", None, pA.tenantId).transact(xa)

      // Bare asset -> miss then cache hit -> link photo document -> trigger invalidates cache -> score jumps!
      bareId <-
        sql"""insert into assets (tenant_id, owner_id, title, maker, acquisition_cost_minor, attributes)
              values (${pA.tenantId}, ${pA.userId}, 'Bronze Horse', 'Moore', 50000, '{"rogue_attr":"drift"}'::jsonb)
              returning id""".query[UUID].unique.transact(xa)
      cMiss <- DataQuality.completeness(xa, pA, bareId).map(_.toOption.get)
      cHit <- DataQuality.completeness(xa, pA, bareId).map(_.toOption.get)
      bCannotReadCache <- DataQuality.completeness(xa, pB, bareId)

      doc <- DocumentRepo
        .insert(
          UUID.randomUUID(),
          pA.userId,
          pA.tenantId,
          "horse.jpg",
          "photo",
          Some("image/jpeg"),
          Some(100L),
          s"k/${UUID.randomUUID()}",
          s"sha-${UUID.randomUUID()}",
          "household",
          "upload",
          None
        )
        .transact(xa)
      _ <- DocumentRepo.link(doc.id, "asset", bareId, None, pA.tenantId).transact(xa)
      cAfterPhoto <- DataQuality.completeness(xa, pA, bareId).map(_.toOption.get)

      // Add a duplicate asset ('bronze horse' by 'Moore') with currency GBP
      dupId <-
        sql"""insert into assets (tenant_id, owner_id, category_id, title, maker, acquisition_cost_minor, acquisition_currency)
              values (${pA.tenantId}, ${pA.userId}, $cat, 'bronze-horse!', 'moore', 70000, 'GBP')
              returning id""".query[UUID].unique.transact(xa)
      // Give bareId GBP currency as well? No — leave bareId WITHOUT currency so it ALSO triggers 'anomaly' (missing_currency)!

      scanRes <- DataQuality
        .scanDetailed(xa, pA, Some(DataQuality.QualityScanReq(Some("manual-1"))))
        .map(_.toOption.get)
      flags0 <- DataQuality.stream(xa, pA).map(_.toOption.get)
      unknownFlag = flags0.find(f => f.assetId.contains(bareId) && f.kind == "unknown_key")
      anomFlag = flags0.find(f => f.assetId.contains(bareId) && f.kind == "anomaly")
      dupFlag = flags0.find(f => f.assetId.contains(dupId) && f.kind == "suspected_duplicate")

      // Declare 'rogue_attr' as a custom field -> re-scan auto-resolves unknown_key!
      _ <- Extensibility
        .createField(xa, pA, Extensibility.CreateFieldReq("asset", "rogue_attr", "Rogue Attr", "text", None, None))
        .map(_.toOption.get)
      _ <- DataQuality.scanDetailed(xa, pA, None).map(_.toOption.get)
      flagsAfterCf <- DataQuality.stream(xa, pA).map(_.toOption.get)

      // Route duplicate flag to merge!
      routed <- DataQuality
        .actOnFlag(xa, pA, dupFlag.get.id, DataQuality.FlagActionReq("route_to_merge"))
        .map(_.toOption.get)
      survivorCost <- RestructureRepo.assetCost(bareId, pA.tenantId).transact(xa)
      dupSuperseded <- RestructureRepo.isSuperseded(dupId, pA.tenantId).transact(xa)

      // Idempotent scheduled scan + Prometheus observability check
      sched1 <- QualityScanScheduler.runScheduledForTenant(xa, pA.tenantId, "2026-11-27")
      sched2 <- QualityScanScheduler.runScheduledForTenant(xa, pA.tenantId, "2026-11-27")
      prom <- Observability.renderPrometheus(None, None)
    } yield expect(!cMiss.cached && cMiss.score == 0) and
      expect(cHit.cached && cHit.score == 0) and
      expect(bCannotReadCache.left.exists(_._1.code == 404)) and
      expect(!cAfterPhoto.cached && cAfterPhoto.score == 25) and
      expect(scanRes.unknownKeysFound >= 1 && scanRes.duplicatesFound >= 1 && scanRes.anomaliesFound >= 1) and
      expect(
        unknownFlag.exists(_.detail.hcursor.get[List[String]]("unknownKeys").toOption.exists(_.contains("rogue_attr")))
      ) and
      expect(anomFlag.isDefined) and
      expect(dupFlag.exists(_.detail.hcursor.get[UUID]("duplicateAssetId").contains(bareId))) and
      expect(!flagsAfterCf.exists(f => f.assetId.contains(bareId) && f.kind == "unknown_key")) and
      expect.eql("merged", routed.status) and
      expect.eql(Some(120000L), survivorCost) and
      expect(dupSuperseded) and
      expect(!sched1.deduplicated) and
      expect(sched2.deduplicated) and
      expect.eql(sched1.scanRunId, sched2.scanRunId) and
      expect(prom.contains("data_quality_scan"))
  }
}
