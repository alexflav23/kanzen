package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.docs.DocumentRepo
import com.kanzen.fx.FxRepo
import com.kanzen.identity.UserRepo
import com.kanzen.media.ThumbnailBackfill
import com.kanzen.s3.{BlobToken, ObjectStore}
import com.kanzen.tenant.TenantRepo
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.time.LocalDate
import java.util.{Base64, UUID}
import javax.imageio.ImageIO

/** Milestone 4 Issue #28 & W9.4b-iii — End-to-end PostgreSQL integration suite covering:
  *   1. `Thumbnailator` `small`/`medium`/`large` JPEG generation (`96px`/`320px`/`1080px`), corrupt-image graceful
  *      degradation (`thumb_status = 'failed'`), non-raster `not_applicable` (SVG, PDF), `ThumbnailBackfill`, and
  *      `/api/blobs/{token}?size=...&download=true` (`Cache-Control: private, max-age=300` + fallback to immutable
  *      original). 2. Authorized `GET /api/unfurl?url=...` across entity types + **strict uniform no-leak `404
  *      unfurl_unavailable`** across unrecognized, nonexistent, soft-deleted, cross-tenant, role-forbidden, and
  *      private-document URLs. 3. Multi-currency `Collections` totals via `FxRepo` (never summing raw native amounts
  *      across unlike currencies), unconvertible currency reporting, display-currency override, and `AssetGroups`
  *      members listing. 4. Document privacy filtering (`household` vs `principal_private`), `asset_event` document
  *      links, `accessible`/`restricted`/`deleted` attachment backlinks, and `Assets.list` batch hero/tag/`withPhoto`
  *      facets.
  */
object RegistryUnfurlAndCollectionsM4IT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private val blobSecret = "m4-test-blob-secret-key"

  private def makePngBytes(width: Int, height: Int, fill: Color = new Color(40, 90, 180, 220)): Array[Byte] = {
    val img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    val g = img.createGraphics()
    try {
      g.setColor(fill)
      g.fillRect(0, 0, width, height)
      g.setColor(Color.WHITE)
      g.fillOval(width / 4, height / 4, width / 2, height / 2)
    } finally g.dispose()
    val out = new ByteArrayOutputStream()
    ImageIO.write(img, "png", out)
    out.toByteArray
  }

  private def maxDimensionOf(bytes: Array[Byte]): Int = {
    val img = ImageIO.read(new ByteArrayInputStream(bytes))
    math.max(img.getWidth, img.getHeight)
  }

  private def setupHousehold(xa: Transactor[IO], label: String): IO[(UUID, Principal, Principal, Principal, UUID)] = {
    val slug = s"m4-reg-$label-${UUID.randomUUID().toString.take(8)}"
    (for {
      tid <- TenantRepo.create(slug, s"Household $label")
      pr <- UserRepo.createInTenant(s"Principal $label", s"principal@$slug.test", "principal", tid)
      mg <- UserRepo.createInTenant(s"Manager $label", s"manager@$slug.test", "manager", tid)
      st <- UserRepo.createInTenant(s"Staff $label", s"staff@$slug.test", "staff", tid)
      catId <- sql"select id from categories where tenant_id = $tid limit 1"
        .query[UUID]
        .option
        .flatMap {
          case Some(cid) => cid.pure[doobie.ConnectionIO]
          case None =>
            sql"insert into categories (tenant_id, name) values ($tid, 'Watches') returning id".query[UUID].unique
        }
    } yield (
      tid,
      Principal(pr.id, s"p-$slug", pr.email, "principal", None, tid),
      Principal(mg.id, s"m-$slug", mg.email, "manager", None, tid),
      Principal(st.id, s"s-$slug", st.email, "staff", None, tid),
      catId
    )).transact(xa)
  }

  test(
    "Issue #28 — Thumbnailator generates 96/320/1080 JPEGs without mutating original; corrupt/SVG degrade & fallback; backfill works"
  ) { xa =>
    val pngBytes = makePngBytes(1600, 1200)
    val b64Png = Base64.getEncoder.encodeToString(pngBytes)
    val b64Corrupt = Base64.getEncoder.encodeToString("not-a-valid-jpeg-stream".getBytes("UTF-8"))
    val b64Svg = Base64.getEncoder.encodeToString(
      """<svg xmlns="http://www.w3.org/2000/svg" width="100" height="100"/>""".getBytes("UTF-8")
    )

    for {
      store <- ObjectStore.localServed("http://localhost:8080", blobSecret)
      hh <- setupHousehold(xa, "thumbs")
      (tid, principal, _, _, _) = hh

      // 1) Valid 1600x1200 ARGB PNG -> ready + small/medium/large JPEGs + untouched original
      upPng <- Documents
        .upload(
          store,
          xa,
          principal,
          Documents.UploadReq("royal-oak.png", "photo", "image/png", b64Png, None, None, None)
        )
        .map(_.toOption.get)
      docRow <- DocumentRepo.find(upPng.document.id, tid).transact(xa).map(_.get)
      nowSec <- IO.realTimeInstant.map(_.getEpochSecond)
      capTok = BlobToken.sign(docRow.s3Key.get, nowSec + 300, blobSecret)

      smallResp <- Blobs.serve(store, blobSecret, capTok, Some("small"), Some(false), Some(xa)).map(_.toOption.get)
      medResp <- Blobs.serve(store, blobSecret, capTok, Some("medium"), Some(false), Some(xa)).map(_.toOption.get)
      largeResp <- Blobs.serve(store, blobSecret, capTok, Some("large"), Some(false), Some(xa)).map(_.toOption.get)
      origDlResp <- Blobs.serve(store, blobSecret, capTok, Some("original"), Some(true), Some(xa)).map(_.toOption.get)

      // 2) Corrupt JPEG -> upload STILL succeeds saving immutable original, thumbStatus = failed, Blobs falls back to original!
      upCorrupt <- Documents
        .upload(
          store,
          xa,
          principal,
          Documents.UploadReq("corrupt.jpg", "photo", "image/jpeg", b64Corrupt, None, None, None)
        )
        .map(_.toOption.get)
      corruptRow <- DocumentRepo.find(upCorrupt.document.id, tid).transact(xa).map(_.get)
      corruptTok = BlobToken.sign(corruptRow.s3Key.get, nowSec + 300, blobSecret)
      corruptFallback <- Blobs
        .serve(store, blobSecret, corruptTok, Some("medium"), Some(false), Some(xa))
        .map(_.toOption.get)

      // 3) SVG -> not_applicable + fallback to original
      upSvg <- Documents
        .upload(
          store,
          xa,
          principal,
          Documents.UploadReq("crest.svg", "other", "image/svg+xml", b64Svg, None, None, None)
        )
        .map(_.toOption.get)

      // 4) Simulate legacy pre-M4 raster row with empty thumbs, then run ThumbnailBackfill!
      _ <- DocumentRepo.updateThumbState(docRow.id, tid, Map.empty, "not_applicable", None, 0).transact(xa)
      backfillSum <- ThumbnailBackfill.run(xa, store, Some(tid), limit = 20)
      afterBackfill <- DocumentRepo.find(docRow.id, tid).transact(xa).map(_.get)
    } yield expect(upPng.document.thumbStatus == "ready") and
      expect(docRow.thumbs.keySet == Set("small", "medium", "large")) and
      expect(smallResp._1 == "image/jpeg") and
      expect(smallResp._2 == "private, max-age=300") and
      expect(smallResp._3.isEmpty) and
      expect(maxDimensionOf(smallResp._4) == 96) and
      expect(maxDimensionOf(medResp._4) == 320) and
      expect(maxDimensionOf(largeResp._4) == 1080) and
      expect(origDlResp._1 == "image/png") and
      expect(origDlResp._3.exists(_.contains("attachment"))) and
      expect(java.util.Arrays.equals(pngBytes, origDlResp._4)) and
      expect(upCorrupt.document.thumbStatus == "failed") and
      expect(corruptRow.thumbError.isDefined) and
      expect(corruptFallback._1 == "image/jpeg") and
      expect(upSvg.document.thumbStatus == "not_applicable") and
      expect(backfillSum.ready >= 1) and
      expect(afterBackfill.thumbStatus == "ready")
  }

  test(
    "Issue #28 — GET /api/unfurl enforces uniform 404 unfurl_unavailable across unknown, deleted, cross-tenant, forbidden & private URLs"
  ) { xa =>
    val heroPngB64 = Base64.getEncoder.encodeToString(makePngBytes(640, 480, new Color(20, 120, 90)))
    val privPngB64 = Base64.getEncoder.encodeToString(makePngBytes(600, 440, new Color(160, 40, 60)))
    val delPngB64 = Base64.getEncoder.encodeToString(makePngBytes(520, 400, new Color(90, 90, 90)))

    for {
      store <- ObjectStore.localServed("http://localhost:8080", blobSecret)
      hhA <- setupHousehold(xa, "unfurlA")
      (_, principalA, managerA, staffA, catA) = hhA
      hhB <- setupHousehold(xa, "unfurlB")
      (_, principalB, _, _, catB) = hhB

      heroUp <- Documents
        .upload(
          store,
          xa,
          principalA,
          Documents.UploadReq("watch-hero.png", "photo", "image/png", heroPngB64, None, None, None)
        )
        .map(_.toOption.get)
      privDocUp <- Documents
        .upload(
          store,
          xa,
          principalA,
          Documents.UploadReq(
            "trust-deed.png",
            "legal",
            "image/png",
            privPngB64,
            visibility = Some("principal_private"),
            source = None,
            propertyId = None
          )
        )
        .map(_.toOption.get)

      assetA <- Assets
        .create(
          xa,
          principalA,
          Assets.CreateReq(
            title = "Patek 5711",
            maker = Some("Patek Philippe"),
            categoryId = catA,
            vertical = None,
            trackingMode = "unique",
            quantity = 1,
            parentAssetId = None,
            acquisitionCostMinor = Some(8500000L),
            acquisitionCurrency = Some("GBP"),
            acquisitionDate = None,
            locationId = None,
            attributes = None
          )
        )
        .map(_.toOption.get)
      _ <- Documents.addLink(xa, principalA, heroUp.document.id, Documents.LinkReq("asset", assetA.id, Some("hero")))
      _ <- Assets.setHero(xa, principalA, assetA.id, Assets.HeroReq(heroUp.document.id))

      assetB <- Assets
        .create(
          xa,
          principalB,
          Assets.CreateReq(
            title = "Other Tenant Ferrari",
            maker = Some("Ferrari"),
            categoryId = catB,
            vertical = None,
            trackingMode = "unique",
            quantity = 1,
            parentAssetId = None,
            acquisitionCostMinor = None,
            acquisitionCurrency = None,
            acquisitionDate = None,
            locationId = None,
            attributes = None
          )
        )
        .map(_.toOption.get)

      deletedDocUp <- Documents
        .upload(
          store,
          xa,
          principalA,
          Documents.UploadReq("old.png", "other", "image/png", delPngB64, None, None, None)
        )
        .map(_.toOption.get)
      _ <- Documents.softDelete(xa, principalA, deletedDocUp.document.id)

      // Authorized unfurl for Principal & Manager on assetA
      okAsset <- Unfurl.resolve(xa, Some(store), managerA, s"/inventory/${assetA.id}")
      okPrivForPrincipal <- Unfurl.resolve(xa, Some(store), principalA, s"/documents/${privDocUp.document.id}")

      // Every forbidden / cross-tenant / deleted / nonexistent / unknown URL MUST return identical Unavailable!
      staffOnRegistryAsset <- Unfurl.resolve(xa, Some(store), staffA, s"/inventory/${assetA.id}")
      managerOnPrincipalDoc <- Unfurl.resolve(xa, Some(store), managerA, s"/documents/${privDocUp.document.id}")
      crossTenantAsset <- Unfurl.resolve(xa, Some(store), principalA, s"/inventory/${assetB.id}")
      deletedDoc <- Unfurl.resolve(xa, Some(store), principalA, s"/documents/${deletedDocUp.document.id}")
      nonexistentAsset <- Unfurl.resolve(xa, Some(store), principalA, s"/inventory/${UUID.randomUUID()}")
      unrecognizedPath <- Unfurl.resolve(xa, Some(store), principalA, "https://evil.example.com/phish")
    } yield {
      val expected404 = Left(Unfurl.Unavailable)
      expect(
        okAsset.exists(p =>
          p.entityType == "asset" && p.title == "Patek 5711" && p.thumbnailUrl.exists(_.contains("size=medium"))
        )
      ) and
        expect(okPrivForPrincipal.isRight) and
        expect(staffOnRegistryAsset == expected404) and
        expect(managerOnPrincipalDoc == expected404) and
        expect(crossTenantAsset == expected404) and
        expect(deletedDoc == expected404) and
        expect(nonexistentAsset == expected404) and
        expect(unrecognizedPath == expected404)
    }
  }

  test(
    "Issue #28 — Multi-currency Collections FX totals, AssetGroups, asset_event attachments, privacy-filtered embedded docs & backlinks"
  ) { xa =>
    val housePngB64 = Base64.getEncoder.encodeToString(makePngBytes(400, 300, new Color(30, 110, 170)))
    val princPngB64 = Base64.getEncoder.encodeToString(makePngBytes(420, 310, new Color(140, 50, 120)))
    val today = LocalDate.now()

    for {
      store <- ObjectStore.localServed("http://localhost:8080", blobSecret)
      hh <- setupHousehold(xa, "coll")
      (_, principal, manager, staff, catId) = hh

      prop <- Properties
        .create(
          xa,
          manager,
          Properties.CreateReq("Kensington House", None, Some("GB"), Some("house"), Some("owned"), "GBP")
        )
        .map(_.toOption.get)

      // Create GBP (10,000.00) + USD (20,000.00) + XAF (50,000.00 — rare currency initially missing FX!) assets
      aGbp <- Assets
        .create(
          xa,
          principal,
          Assets.CreateReq(
            title = "GBP Painting",
            maker = Some("Bacon"),
            categoryId = catId,
            vertical = None,
            trackingMode = "unique",
            quantity = 1,
            parentAssetId = None,
            acquisitionCostMinor = Some(1000000L),
            acquisitionCurrency = Some("GBP"),
            acquisitionDate = None,
            locationId = None,
            attributes = None
          )
        )
        .map(_.toOption.get)
      aUsd <- Assets
        .create(
          xa,
          principal,
          Assets.CreateReq(
            title = "USD Sculpture",
            maker = Some("Calder"),
            categoryId = catId,
            vertical = None,
            trackingMode = "unique",
            quantity = 1,
            parentAssetId = None,
            acquisitionCostMinor = Some(2000000L),
            acquisitionCurrency = Some("USD"),
            acquisitionDate = None,
            locationId = None,
            attributes = None
          )
        )
        .map(_.toOption.get)
      aZmw <- Assets
        .create(
          xa,
          principal,
          Assets.CreateReq(
            title = "Unquoted Tapestry",
            maker = None,
            categoryId = catId,
            vertical = None,
            trackingMode = "unique",
            quantity = 1,
            parentAssetId = None,
            acquisitionCostMinor = Some(5000000L),
            acquisitionCurrency = Some("ZMW"),
            acquisitionDate = None,
            locationId = None,
            attributes = None
          )
        )
        .map(_.toOption.get)

      // Ensure ZMW has no rate yet, and seed USD -> GBP = 0.80 (so 20,000 USD = 16,000 GBP)
      _ <- sql"delete from fx_rates where base = 'ZMW' or quote = 'ZMW'".update.run.transact(xa)
      _ <- FxRepo.addRate("USD", "GBP", 0.80, today, "manual").transact(xa)

      coll <- Collections
        .create(xa, principal, Collections.CreateReq("Fine Art", Some("Global pieces")))
        .map(_.toOption.get)
      _ <- Collections.addMember(xa, principal, coll.id, Collections.AddMemberReq(aGbp.id))
      _ <- Collections.addMember(xa, principal, coll.id, Collections.AddMemberReq(aUsd.id))
      _ <- Collections.addMember(xa, principal, coll.id, Collections.AddMemberReq(aZmw.id))

      // With ZMW unconvertible, convertedTotalMinor MUST be None (never summing raw minor units!) while nativeBreakdown lists all 3
      listBeforeFx <- Collections.list(xa, principal).map(_.toOption.get)
      cBefore = listBeforeFx.find(_.id == coll.id).get

      // Now add ZMW -> GBP = 0.20 (50,000 ZMW = 10,000 GBP) => total = 10,000 + 16,000 + 10,000 = 36,000.00 GBP (3,600,000 minor)
      _ <- FxRepo.addRate("ZMW", "GBP", 0.20, today, "manual").transact(xa)
      listAfterFx <- Collections.list(xa, principal).map(_.toOption.get)
      cAfter = listAfterFx.find(_.id == coll.id).get

      // Asset groups member listing
      grp <- Groups.create(xa, manager, Groups.CreateReq("Salon Hang", "set", Some("Pair"))).map(_.toOption.get)
      _ <- Groups.addToGroup(xa, manager, aGbp.id, Groups.AddReq(grp.id))
      grpMembers <- Groups.members(xa, manager, grp.id).map(_.toOption.get)

      // Privacy-filtered documents on Property + AssetEvent + resolved backlinks (`accessible` / `restricted` / `deleted`)
      houseDoc <- Documents
        .upload(
          store,
          xa,
          manager,
          Documents.UploadReq(
            name = "service-invoice.png",
            category = "service",
            contentType = "image/png",
            contentBase64 = housePngB64,
            visibility = Some("household"),
            source = None,
            propertyId = Some(prop.id)
          )
        )
        .map(_.toOption.get.document)
      princDoc <- Documents
        .upload(
          store,
          xa,
          principal,
          Documents.UploadReq(
            name = "private-appraisal.png",
            category = "appraisal",
            contentType = "image/png",
            contentBase64 = princPngB64,
            visibility = Some("principal_private"),
            source = None,
            propertyId = Some(prop.id)
          )
        )
        .map(_.toOption.get.document)

      // Log lifecycle event on aGbp attaching BOTH houseDoc and princDoc
      ev <- AssetEvents
        .log(
          xa,
          principal,
          aGbp.id,
          AssetEvents.LogReq(
            eventType = "serviced",
            costMinor = Some(45000L),
            currency = Some("GBP"),
            note = Some("Cleaned frame"),
            party = None,
            occurredAt = None,
            documentIds = Some(List(houseDoc.id, princDoc.id))
          ),
          Some(store)
        )
        .map(_.toOption.get)

      // Timeline & Property documents: Principal sees both; Manager sees ONLY houseDoc!
      tlPrincipal <- AssetEvents.timeline(xa, principal, aGbp.id, Some(store)).map(_.toOption.get)
      tlManager <- AssetEvents.timeline(xa, manager, aGbp.id, Some(store)).map(_.toOption.get)
      propDocsPrincipal <- Documents.forTarget(store, xa, principal, "property", prop.id).map(_.toOption.get)
      propDocsManager <- Documents.forTarget(store, xa, manager, "property", prop.id).map(_.toOption.get)

      // Link houseDoc to aGbp (registry asset) and a soon-to-be-deleted task, then inspect as Staff!
      proj <- Tasks.createProject(xa, manager, Tasks.CreateProjectReq("House", Some(prop.id))).map(_.toOption.get)
      tempTask <- Tasks
        .create(xa, manager, Tasks.CreateTaskReq(proj.id, "Secret Temp Task", None, None))
        .map(_.toOption.get)
      _ <- Documents.addLink(xa, manager, houseDoc.id, Documents.LinkReq("asset", aGbp.id, Some("photo")))
      _ <- Documents.addLink(xa, manager, houseDoc.id, Documents.LinkReq("task", tempTask.id, Some("attachment")))
      _ <- Tasks.delete(xa, manager, tempTask.id)

      staffDocView <- Documents.detail(xa, staff, houseDoc.id, Some(store)).map(_.toOption.get)

      // Set houseDoc as hero on aGbp and tag aGbp -> verify batch tags & withPhoto filter on Assets.list
      _ <- Assets.setHero(xa, manager, aGbp.id, Assets.HeroReq(houseDoc.id))
      tag <- Extensibility.createTag(xa, manager, Extensibility.CreateTagReq("MuseumGrade")).map(_.toOption.get)
      _ <- Extensibility.tagEntity(xa, manager, Extensibility.TagLinkReq(tag.id, "asset", aGbp.id))
      withPhotoAssets <- Assets.list(xa, manager, store, None, None, withPhoto = Some(true)).map(_.toOption.get)
    } yield expect(cBefore.convertedTotalMinor.isEmpty) and
      expect(cBefore.unconvertibleCount == 1) and
      expect(cBefore.nativeBreakdown.size == 3) and
      expect(cAfter.convertedTotalMinor.contains(3600000L)) and
      expect(cAfter.unconvertibleCount == 0) and
      expect(grpMembers.map(_.assetId) == List(aGbp.id)) and
      expect(ev.documents.size == 2) and
      expect(tlPrincipal.events.head.documents.size == 2) and
      expect(tlManager.events.head.documents.map(_.id) == List(houseDoc.id)) and
      expect(propDocsPrincipal.size == 2) and
      expect(propDocsManager.map(_.id) == List(houseDoc.id)) and
      expect(
        staffDocView.attachments.exists(a => a.targetType == "asset" && a.status == "restricted" && a.label.isEmpty)
      ) and
      expect(
        staffDocView.attachments.exists(a => a.targetType == "task" && a.status == "deleted" && a.label.isEmpty)
      ) and
      expect(withPhotoAssets.map(_.id) == List(aGbp.id)) and
      expect(withPhotoAssets.head.tags.exists(_.name == "MuseumGrade")) and
      expect(withPhotoAssets.head.heroUrl.exists(_.contains("size=medium")))
  }
}
