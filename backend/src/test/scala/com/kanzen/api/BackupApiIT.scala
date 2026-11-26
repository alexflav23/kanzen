package com.kanzen.api

import cats.effect.IO
import com.kanzen.api.Backup._
import com.kanzen.asset.AssetRepo
import com.kanzen.auth.Principal
import com.kanzen.backup.BackupService
import com.kanzen.db.TestDb
import com.kanzen.identity.UserRepo
import com.kanzen.property.PropertyRepo
import com.kanzen.tenant.TenantRepo
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.{Json, JsonObject}
import io.circe.syntax._
import weaver.IOSuite

import java.util.UUID

/** F30 / Issue #3 — backup/export/restore: self-descriptive archive (AC1), checksum/schema validation (AC2), dry-run
  * that writes nothing (AC3), faithful delete→restore round-trip (AC4), and **bidirectional Tenant A ↔ Tenant B
  * isolation** including forged-manifest PK/FK collision rejection.
  */
object BackupApiIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor
  override def maxParallelism = 1

  private val toby =
    Principal(UUID.fromString("10000000-0000-0000-0000-000000000001"), "t", "flavian@kanzen.local", "principal")
  private val lorna =
    Principal(UUID.fromString("10000000-0000-0000-0000-000000000002"), "l", "lorna@kanzen.local", "manager")
  private val owner = UUID.fromString("10000000-0000-0000-0000-000000000001")

  private def stampManifestTenant(manifest: Json, tid: UUID): Json =
    manifest.asObject
      .map((o: JsonObject) => Json.fromJsonObject(o.add("tenant_id", tid.toString.asJson)))
      .getOrElse(manifest)

  private def rewriteRowTenants(data: Map[String, Json], tid: UUID): Map[String, Json] =
    data.map { case (tbl, arrJson) =>
      val next = arrJson.asArray match {
        case None => arrJson
        case Some(arr) =>
          Json.fromValues(arr.map { r =>
            r.asObject
              .map(o => Json.fromJsonObject(o.add("tenant_id", tid.toString.asJson)))
              .getOrElse(r)
          })
      }
      tbl -> next
    }

  test("AC1/AC2 — export yields a manifest with per-section checksums; validate passes, tamper fails") { xa =>
    for {
      exp <- Backup.export(xa, toby).map(_.toOption.get)
      ok <- Backup.validate(xa, toby, ValidateReq(exp.archive)).map(_.toOption.get)
      tampered = exp.archive.copy(data = exp.archive.data.updated("assets", Json.arr()))
      bad <- Backup.validate(xa, toby, ValidateReq(tampered)).map(_.toOption.get)
    } yield expect(exp.manifest.hcursor.downField("section_checksums").succeeded) and
      expect(exp.archive.data.contains("assets")) and
      expect(ok.valid) and expect(!bad.valid) and expect(bad.errors.exists(_.contains("assets")))
  }

  test("AC3 — dry-run reports the plan in dependency order and writes nothing") { xa =>
    for {
      before <- sql"select count(*) from assets where tenant_id = ${toby.tenantId}".query[Long].unique.transact(xa)
      exp <- Backup.export(xa, toby).map(_.toOption.get)
      dry <- Backup.restore(xa, toby, RestoreReq(exp.archive, "dry_run")).map(_.toOption.get)
      after <- sql"select count(*) from assets where tenant_id = ${toby.tenantId}".query[Long].unique.transact(xa)
    } yield expect(dry.mode == "dry_run") and expect(dry.applied.isEmpty) and
      expect(dry.wouldApply.getOrElse("assets", 0L) >= 1L) and expect(before == after)
  }

  test("AC4 — delete→restore round-trips faithfully (the asset reappears, id + title intact)") { xa =>
    for {
      id <-
        sql"insert into assets (tenant_id, owner_id, title) values ('7e000000-0000-0000-0000-000000000001'::uuid, $owner, 'Round-trip widget') returning id"
          .query[UUID]
          .unique
          .transact(xa)
      exp <- Backup.export(xa, toby).map(_.toOption.get)
      _ <- sql"delete from assets where id = $id".update.run.transact(xa)
      gone <- sql"select exists(select 1 from assets where id = $id)".query[Boolean].unique.transact(xa)
      res <- Backup.restore(xa, toby, RestoreReq(exp.archive, "full")).map(_.toOption.get)
      title <- sql"select title from assets where id = $id".query[String].option.transact(xa)
    } yield expect(!gone) and expect(res.mode == "full") and
      expect(res.applied.getOrElse("assets", 0) >= 1) and
      expect(title.contains("Round-trip widget"))
  }

  test("backup is Principal-only — Manager gets 403 and denied attempt is audited") { xa =>
    for {
      res <- Backup.export(xa, lorna)
      deniedRows <- sql"""select count(*) from audit_log_entries
                          where tenant_id = ${lorna.tenantId}
                            and actor_id = ${lorna.userId}
                            and action = 'backup.export'
                            and outcome = 'denied'""".query[Long].unique.transact(xa)
    } yield expect(res.left.exists(_._1.code == 403)) and expect(deniedRows >= 1L)
  }

  test(
    "multi-tenant isolation (#3, #1) — fresh tenant exports zero demo rows, blocks cross-tenant restore, and scopes Insights + Preferences"
  ) { xa =>
    for {
      demoExp <- Backup.export(xa, toby).map(_.toOption.get)
      tidB <- TenantRepo
        .create(s"real-ws-${UUID.randomUUID().toString.take(8)}", "Real Household")
        .transact(xa)
      userB <- UserRepo
        .createInTenant("Alex", s"alex-${tidB.toString.take(8)}@real.family", "principal", tidB)
        .transact(xa)
      principalB = Principal(userB.id, userB.id.toString, userB.email, "principal", None, tidB)
      expB <- Backup.export(xa, principalB).map(_.toOption.get)
      crossRestore <- Backup.restore(xa, principalB, RestoreReq(demoExp.archive, "full"))
      analyticsB <- Insights.analytics(xa, principalB).map(_.toOption.get)
      prefsSaved <- SystemStatus
        .updatePreferences(
          xa,
          principalB,
          SystemStatus.PreferencesPatchReq(300000L, 450000L, "GBP", 10, 7, List("Main Vault"))
        )
        .map(_.toOption.get)
      prefsDemo <- SystemStatus.getPreferences(xa, toby).map(_.toOption.get)
      statusB <- SystemStatus.getStatus(xa, None, devEnabled = true, principalB).map(_.toOption.get)
    } yield expect(expB.archive.data("assets").asArray.exists(_.isEmpty)) and
      expect(expB.archive.data("properties").asArray.exists(_.isEmpty)) and
      expect(expB.archive.data("users").asArray.exists(_.size == 1)) and
      expect(crossRestore.left.exists(_._1.code == 422)) and
      expect(analyticsB.assetTotal == 0L) and
      expect(analyticsB.lifetimeSpendMinor == 0L) and
      expect(prefsSaved.approvalThresholdGbpMinor == 300000L) and
      expect(prefsDemo.approvalThresholdGbpMinor == 150000L) and
      expect(statusB.security.activeUsers == 1L) and
      expect(statusB.integrations.size == 7)
  }

  test(
    "Issue #3 bidirectional isolation — Tenant A ↔ Tenant B cannot validate, dry-run, or restore each other's archives or forged PK/FK payloads"
  ) { xa =>
    for {
      tidA <- TenantRepo.create(s"bkp-a-${UUID.randomUUID().toString.take(8)}", "Backup House A").transact(xa)
      tidB <- TenantRepo.create(s"bkp-b-${UUID.randomUUID().toString.take(8)}", "Backup House B").transact(xa)
      uA <- UserRepo.createInTenant("Owner A", s"oa-${tidA.toString.take(8)}@bkp.test", "principal", tidA).transact(xa)
      uB <- UserRepo.createInTenant("Owner B", s"ob-${tidB.toString.take(8)}@bkp.test", "principal", tidB).transact(xa)
      pA = Principal(uA.id, "ua", uA.email, "principal", None, tidA)
      pB = Principal(uB.id, "ub", uB.email, "principal", None, tidB)

      // Seed distinct properties, locations, categories, and assets in both Tenant A and Tenant B
      propA <- PropertyRepo
        .insert(uA.id, tidA, "A Manor", None, Some("uk"), Some("house"), Some("owned"), "GBP")
        .transact(xa)
      locA <- PropertyRepo.insertLocation(uA.id, tidA, propA.id, None, "room", "A Vault", None, None, None).transact(xa)
      catA <- AssetRepo.createCategory("A Watches", None, tidA).transact(xa)
      assetA <- AssetRepo
        .insert(
          uA.id,
          tidA,
          "A Patek",
          None,
          catA,
          None,
          "unique",
          1,
          None,
          Some(5000000L),
          Some("GBP"),
          None,
          Some(locA.id),
          Json.obj()
        )
        .transact(xa)

      propB <- PropertyRepo
        .insert(uB.id, tidB, "B Penthouse", None, Some("sg"), Some("flat"), Some("owned"), "SGD")
        .transact(xa)
      locB <- PropertyRepo.insertLocation(uB.id, tidB, propB.id, None, "room", "B Safe", None, None, None).transact(xa)
      catB <- AssetRepo.createCategory("B Art", None, tidB).transact(xa)
      assetB <- AssetRepo
        .insert(
          uB.id,
          tidB,
          "B Hockney",
          None,
          catB,
          None,
          "unique",
          1,
          None,
          Some(9000000L),
          Some("SGD"),
          None,
          Some(locB.id),
          Json.obj()
        )
        .transact(xa)

      expA <- Backup.export(xa, pA).map(_.toOption.get)
      expB <- Backup.export(xa, pB).map(_.toOption.get)

      // 1. Exports contain strictly own-tenant rows in BOTH directions
      idsInA = expA.archive.data("assets").asArray.get.flatMap(_.hcursor.get[UUID]("id").toOption).toSet
      idsInB = expB.archive.data("assets").asArray.get.flatMap(_.hcursor.get[UUID]("id").toOption).toSet

      // 2. Direct cross-tenant validate / dry_run / full restore rejected in BOTH directions (A -> B and B -> A)
      aValidatesB <- Backup.validate(xa, pA, ValidateReq(expB.archive)).map(_.toOption.get)
      bValidatesA <- Backup.validate(xa, pB, ValidateReq(expA.archive)).map(_.toOption.get)
      aDryRunsB <- Backup.restore(xa, pA, RestoreReq(expB.archive, "dry_run"))
      bDryRunsA <- Backup.restore(xa, pB, RestoreReq(expA.archive, "dry_run"))
      aRestoresB <- Backup.restore(xa, pA, RestoreReq(expB.archive, "full"))
      bRestoresA <- Backup.restore(xa, pB, RestoreReq(expA.archive, "full"))

      // 3. Forged PK collision: rewrite B's archive so manifest + row tenant_ids claim tidA (with valid SHA-256 checksums!)
      forgedPkData = rewriteRowTenants(expB.archive.data, tidA)
      forgedPkManifest = stampManifestTenant(BackupService.archiveManifest(forgedPkData), tidA)
      forgedPkArchive = Archive(forgedPkManifest, forgedPkData)
      aValForgedPk <- Backup.validate(xa, pA, ValidateReq(forgedPkArchive)).map(_.toOption.get)
      aRestoreForgedPk <- Backup.restore(xa, pA, RestoreReq(forgedPkArchive, "full"))

      // 4. Forged FK reference: brand-new asset UUID in B's archive claiming tidB, but pointing location_id -> A's locA!
      forgedFkAsset = Json.obj(
        "id" -> UUID.randomUUID().toString.asJson,
        "tenant_id" -> tidB.toString.asJson,
        "owner_id" -> uB.id.toString.asJson,
        "title" -> "Sneaky FK Asset".asJson,
        "location_id" -> locA.id.toString.asJson,
        "tracking_mode" -> "unique".asJson,
        "quantity" -> 1.asJson,
        "ownership_status" -> "owned".asJson,
        "custody_status" -> "in_residence".asJson,
        "attributes" -> Json.obj()
      )
      forgedFkData = Map("assets" -> Json.arr(forgedFkAsset))
      forgedFkManifest = stampManifestTenant(BackupService.archiveManifest(forgedFkData), tidB)
      forgedFkArchive = Archive(forgedFkManifest, forgedFkData)
      bValForgedFk <- Backup.validate(xa, pB, ValidateReq(forgedFkArchive)).map(_.toOption.get)
      bDryForgedFk <- Backup.restore(xa, pB, RestoreReq(forgedFkArchive, "dry_run"))
      bRestoreForgedFk <- Backup.restore(xa, pB, RestoreReq(forgedFkArchive, "full"))

      countA <- sql"select count(*) from assets where tenant_id = $tidA".query[Long].unique.transact(xa)
      countB <- sql"select count(*) from assets where tenant_id = $tidB".query[Long].unique.transact(xa)
    } yield expect.eql(Set(assetA.id), idsInA) and
      expect.eql(Set(assetB.id), idsInB) and
      expect(!aValidatesB.valid) and
      expect(!bValidatesA.valid) and
      expect(aDryRunsB.left.exists(_._1.code == 422)) and
      expect(bDryRunsA.left.exists(_._1.code == 422)) and
      expect(aRestoresB.left.exists(_._1.code == 422)) and
      expect(bRestoresA.left.exists(_._1.code == 422)) and
      expect(!aValForgedPk.valid) and
      expect(aRestoreForgedPk.left.exists(_._1.code == 422)) and
      expect(!bValForgedFk.valid) and
      expect(bDryForgedFk.left.exists(_._1.code == 422)) and
      expect(bRestoreForgedFk.left.exists(_._1.code == 422)) and
      expect.eql(1L, countA) and
      expect.eql(1L, countB)
  }
}
