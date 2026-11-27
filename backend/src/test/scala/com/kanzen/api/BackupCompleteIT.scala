package com.kanzen.api

import cats.effect.IO
import com.kanzen.api.Backup._
import com.kanzen.auth.Principal
import com.kanzen.backup.{BackupRepo, BackupService}
import com.kanzen.db.TestDb
import com.kanzen.s3.ObjectStore
import com.kanzen.tenant.TenantRepo
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.{Json, JsonObject}
import io.circe.syntax._
import weaver.IOSuite

import java.util.UUID

/** Issue #6 — Complete encrypted backup & restore including S3 blobs, 100% table classification guard, self-referencing
  * & mutual FK replay into a wiped environment, corruption/wrong-passphrase detection, and schema compatibility.
  */
object BackupCompleteIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor
  override def maxParallelism = 1

  private val globalOrRootTables: Set[String] = Set(
    "tenants",
    "brands",
    "brand_models",
    "brand_aliases",
    "currencies",
    "fx_rates",
    "permission_set_grants",
    "security_prices",
    "flyway_schema_history"
  )

  test(
    "AC1 — 100% of live PostgreSQL tables are either in BackupRepo.tables, BackupRepo.excludedTables, or global reference tables"
  ) { xa =>
    sql"""select table_name from information_schema.tables
            where table_schema = 'public' and table_type = 'BASE TABLE'"""
      .query[String]
      .to[Set]
      .transact(xa)
      .map { liveTables =>
        val accounted = BackupRepo.tables.toSet ++ BackupRepo.excludedTables.keySet ++ globalOrRootTables
        val unaccounted = liveTables -- accounted
        val missingFromDb = BackupRepo.tables.toSet -- liveTables
        expect.eql(Set.empty[String], unaccounted) and expect.eql(Set.empty[String], missingFromDb)
      }
  }

  test(
    "AC2/AC3/AC4/AC5 — encrypted export with S3 blobs restores cleanly after domain + S3 wipe, including mutual & self FKs"
  ) { xa =>
    val slug = s"bk-complete-${UUID.randomUUID().toString.take(8)}"
    val passphrase = "kanzen-family-office-master-key"
    val blobKey = s"tenants/$slug/deed-wardian.pdf"
    val blobBytes = "Immutable Deed PDF Content v1".getBytes("UTF-8")
    val blobSha = BackupService.checksumBytes(blobBytes)

    for {
      sourceStore <- ObjectStore.inMemory
      _ <- sourceStore.put(blobKey, "application/pdf", blobBytes)

      setup <- (for {
        tid <- TenantRepo.create(slug, "Backup Complete Estate")
        uid <- sql"""insert into users (display_name, email, role, status, tenant_id)
                     values ('Estate Principal', ${s"principal@$slug.test"}, 'principal', 'active', $tid)
                     returning id""".query[UUID].unique
        propId <- sql"""insert into properties (owner_id, name, jurisdiction, default_currency, status, tenant_id)
                        values ($uid, 'Mayfair Townhouse', 'uk', 'GBP', 'active', $tid)
                        returning id""".query[UUID].unique
        projId <- sql"""insert into task_projects (name, property_id, tenant_id)
                        values ('Mayfair Ops', $propId, $tid)
                        returning id""".query[UUID].unique
        _ <- sql"update properties set task_project_id = $projId where id = $propId and tenant_id = $tid".update.run
        rootLocId <- sql"""insert into locations (owner_id, property_id, parent_id, name, kind, tenant_id)
                           values ($uid, $propId, null, 'Ground Floor', 'floor', $tid)
                           returning id""".query[UUID].unique
        childLocId <- sql"""insert into locations (owner_id, property_id, parent_id, name, kind, tenant_id)
                            values ($uid, $propId, $rootLocId, 'Vault Room', 'room', $tid)
                            returning id""".query[UUID].unique
        docId <-
          sql"""insert into documents (owner_id, tenant_id, name, category, content_type, size_bytes, s3_key, sha256, visibility, source, property_id, immutable)
                       values ($uid, $tid, 'deed-wardian.pdf', 'legal', 'application/pdf', ${blobBytes.length.toLong}, $blobKey, $blobSha, 'household', 'upload', $propId, true)
                       returning id""".query[UUID].unique
        catId <- sql"""insert into categories (owner_id, name, slug, parent_id, tenant_id)
                       values ($uid, ${s"Fine Art $slug"}, ${s"fine-art-$slug"}, null, $tid)
                       returning id""".query[UUID].unique
        parentAssetId <-
          sql"""insert into assets (owner_id, category_id, title, tracking_mode, quantity, location_id, hero_document_id, tenant_id)
                               values ($uid, $catId, 'Triptych Set', 'unique', 1, $childLocId, $docId, $tid)
                               returning id""".query[UUID].unique
        childAssetId <-
          sql"""insert into assets (owner_id, category_id, title, tracking_mode, quantity, parent_asset_id, location_id, tenant_id)
                              values ($uid, $catId, 'Panel I', 'unique', 1, $parentAssetId, $childLocId, $tid)
                              returning id""".query[UUID].unique
      } yield (tid, uid, propId, projId, childLocId, docId, parentAssetId, childAssetId)).transact(xa)
      (tid, uid, propId, projId, childLocId, docId, parentAssetId, childAssetId) = setup
      principal = Principal(uid, s"sub-$slug", s"principal@$slug.test", "principal", None, tid)

      expRes <- Backup
        .exportWithStore(
          xa,
          Some(sourceStore),
          principal,
          ExportReq(passphrase = Some(passphrase), includeBlobs = Some(true))
        )
        .map(_.toOption.get)

      valOk <- Backup.validate(xa, principal, ValidateReq(expRes.archive, Some(passphrase))).map(_.toOption.get)
      valWrongPw <- Backup.validate(xa, principal, ValidateReq(expRes.archive, Some("wrong-key"))).map(_.toOption.get)
      valNoPw <- Backup.validate(xa, principal, ValidateReq(expRes.archive, None)).map(_.toOption.get)

      _ <- (for {
        _ <- sql"update properties set task_project_id = null where tenant_id = $tid".update.run
        _ <- sql"delete from assets where tenant_id = $tid".update.run
        _ <- sql"delete from documents where tenant_id = $tid".update.run
        _ <- sql"delete from task_projects where tenant_id = $tid".update.run
        _ <- sql"delete from locations where tenant_id = $tid".update.run
        _ <- sql"delete from properties where tenant_id = $tid".update.run
      } yield ()).transact(xa)

      freshStore <- ObjectStore.inMemory
      dry <- Backup
        .restoreWithStore(xa, Some(freshStore), principal, RestoreReq(expRes.archive, "dry_run", Some(passphrase)))
        .map(_.toOption.get)
      blobBeforeFull <- freshStore.exists(blobKey)

      restored <- Backup
        .restoreWithStore(xa, Some(freshStore), principal, RestoreReq(expRes.archive, "full", Some(passphrase)))
        .map(_.toOption.get)
      restoredBlob <- freshStore.getObject(blobKey)

      checks <- (for {
        propProj <- sql"select task_project_id from properties where id = $propId and tenant_id = $tid"
          .query[Option[UUID]]
          .unique
        locParent <- sql"select parent_id from locations where id = $childLocId and tenant_id = $tid"
          .query[Option[UUID]]
          .unique
        assetHero <- sql"select hero_document_id from assets where id = $parentAssetId and tenant_id = $tid"
          .query[Option[UUID]]
          .unique
        childParent <- sql"select parent_asset_id from assets where id = $childAssetId and tenant_id = $tid"
          .query[Option[UUID]]
          .unique
      } yield (propProj, locParent, assetHero, childParent)).transact(xa)
    } yield {
      val (propProj, locParent, assetHero, childParent) = checks
      expect(expRes.archive.data.isEmpty && expRes.archive.blobs.isEmpty && expRes.archive.encrypted.isDefined) and
        expect(valOk.valid) and
        expect(!valWrongPw.valid) and
        expect(!valNoPw.valid) and
        expect(!blobBeforeFull) and
        expect(dry.wouldRestoreBlobs.contains(1)) and
        expect(restored.blobsRestored.contains(1)) and
        expect(restoredBlob.exists { case (ct, b) => ct == "application/pdf" && b.sameElements(blobBytes) }) and
        expect(propProj.contains(projId)) and
        expect(locParent.isDefined) and
        expect(assetHero.contains(docId)) and
        expect(childParent.contains(parentAssetId))
    }
  }

  test("AC6 — detects partial archives (missing declared blobs) and honors older schema_version compatibility") { xa =>
    val slug = s"bk-compat-${UUID.randomUUID().toString.take(8)}"
    for {
      tid <- TenantRepo.create(slug, "Compat Estate").transact(xa)
      uid <- sql"""insert into users (display_name, email, role, status, tenant_id)
                   values ('Compat Principal', ${s"p@$slug.test"}, 'principal', 'active', $tid)
                   returning id""".query[UUID].unique.transact(xa)
      p = Principal(uid, s"sub-$slug", s"p@$slug.test", "principal", None, tid)
      exp <- Backup.export(xa, p).map(_.toOption.get)

      olderManifest = exp.manifest.asObject
        .map((o: JsonObject) => Json.fromJsonObject(o.add("schema_version", "2026-05".asJson)))
        .get
      olderRes <- Backup.validate(xa, p, ValidateReq(exp.archive.copy(manifest = olderManifest))).map(_.toOption.get)

      futureManifest = exp.manifest.asObject
        .map((o: JsonObject) => Json.fromJsonObject(o.add("schema_version", "2099-01".asJson)))
        .get
      futureRes <- Backup.validate(xa, p, ValidateReq(exp.archive.copy(manifest = futureManifest))).map(_.toOption.get)

      missingBlobManifest = exp.manifest.asObject
        .map((o: JsonObject) =>
          Json.fromJsonObject(o.add("blob_checksums", Json.obj("docs/missing.pdf" -> "abcd".asJson)))
        )
        .get
      partialRes <- Backup
        .validate(xa, p, ValidateReq(exp.archive.copy(manifest = missingBlobManifest, blobs = None)))
        .map(_.toOption.get)
    } yield expect(olderRes.valid) and
      expect(!futureRes.valid) and
      expect(futureRes.errors.exists(_.contains("2099-01"))) and
      expect(!partialRes.valid) and
      expect(partialRes.errors.exists(_.contains("blob")))
  }
}
