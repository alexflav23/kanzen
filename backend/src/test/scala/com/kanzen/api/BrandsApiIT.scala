package com.kanzen.api

import cats.effect.IO
import com.kanzen.api.Brands.{AddAliasReq, AddModelReq, MergeReq, RecordReq}
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.identity.UserRepo
import com.kanzen.tenant.TenantRepo
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.util.UUID

/** Brand catalogue (specs/03 + Issue #22): seeded search + ranking, category normalization, alias & fuzzy matching,
  * model autocomplete, crowd enrichment, and Principal moderation/duplicate merge without cross-tenant usage leakage.
  */
object BrandsApiIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private def principal(role: String, id: UUID = UUID.randomUUID()) =
    Principal(id, s"$role-sub", s"$role@kanzen.local", role)
  private val toby = principal("principal")

  test("seeded catalogue: ranked search (marquee first); prefix filter") { xa =>
    for {
      all <- Brands.search(xa, toby, "Watches", None, Some(5)).map(_.toOption.get)
      rol <- Brands.search(xa, toby, "watches", Some("rol"), Some(5)).map(_.toOption.get)
    } yield expect(all.headOption.exists(_.name == "Rolex")) and
      expect(rol.exists(_.name == "Rolex")) and expect(rol.forall(_.name.toLowerCase.startsWith("rol")))
  }

  test("category normalization: Vehicles / cars both resolve to the vehicles catalogue") { xa =>
    for {
      v1 <- Brands.search(xa, toby, "Vehicles", Some("merc"), Some(5)).map(_.toOption.get)
      v2 <- Brands.search(xa, toby, "cars", Some("merc"), Some(5)).map(_.toOption.get)
    } yield expect(v1.exists(_.name == "Mercedes-Benz")) and expect(v2.exists(_.name == "Mercedes-Benz"))
  }

  test("record: find-or-create a community brand (idempotent on normalized); appears in search") { xa =>
    val me = principal("manager")
    val name = s"Bespoke Atelier ${UUID.randomUUID().toString.take(8)}"
    for {
      b1 <- Brands.record(xa, me, RecordReq(name, "Watches")).map(_.toOption.get)
      b2 <- Brands.record(xa, me, RecordReq(name.toUpperCase, "watches")).map(_.toOption.get)
      found <- Brands.search(xa, me, "Watches", Some(name.take(6)), Some(10)).map(_.toOption.get)
    } yield expect(b1.status == "community") and expect(b2.id == b1.id) and expect(found.exists(_.id == b1.id))
  }

  test("hot cache: an account's most-used brand outranks more globally-popular ones for that account") { xa =>
    val me = principal("principal")
    for {
      _ <- Brands.record(xa, me, RecordReq("Tudor", "Watches"))
      _ <- Brands.record(xa, me, RecordReq("Tudor", "Watches"))
      _ <- Brands.record(xa, me, RecordReq("Tudor", "Watches"))
      top <- Brands.search(xa, me, "Watches", None, Some(3)).map(_.toOption.get)
      other <- Brands.search(xa, principal("principal"), "Watches", None, Some(1)).map(_.toOption.get)
    } yield expect(top.headOption.exists(_.name == "Tudor")) and expect(other.headOption.exists(_.name == "Rolex"))
  }

  test("brands are shared reference data — even Staff can read + add (no 403)") { xa =>
    val staff = principal("staff")
    for {
      s <- Brands.search(xa, staff, "Watches", None, Some(3))
      r <- Brands.record(xa, staff, RecordReq(s"Staff add ${UUID.randomUUID().toString.take(6)}", "Watches"))
    } yield expect(s.isRight) and expect(r.isRight)
  }

  test("furniture seed (operator list + expansion) is searchable") { xa =>
    for {
      boca <- Brands.search(xa, toby, "Furniture", Some("boca"), Some(5)).map(_.toOption.get)
      eich <- Brands.search(xa, toby, "furniture", Some("eich"), Some(5)).map(_.toOption.get)
      molteni <- Brands.search(xa, toby, "Furniture", Some("molteni"), Some(5)).map(_.toOption.get)
    } yield expect(boca.exists(_.name == "Boca do Lobo")) and
      expect(eich.exists(_.name == "Eichholtz")) and expect(molteni.exists(_.name == "Molteni&C"))
  }

  test("record requires a name (400)") { xa =>
    Brands.record(xa, toby, RecordReq("   ", "Watches")).map(r => expect(r.left.exists(_._1.code == 400)))
  }

  test("Issue #22 — aliases, shorthand & fuzzy matching resolve canonical brands across watches and vehicles") { xa =>
    for {
      ap <- Brands.search(xa, toby, "Watches", Some("AP"), Some(5)).map(_.toOption.get)
      audemars <- Brands.search(xa, toby, "watches", Some("Audemars"), Some(5)).map(_.toOption.get)
      vw <- Brands.search(xa, toby, "Vehicles", Some("VW"), Some(5)).map(_.toOption.get)
      jlr <- Brands.search(xa, toby, "vehicles", Some("JLR"), Some(10)).map(_.toOption.get)
      lr <- Brands.search(xa, toby, "vehicles", Some("Land Rover"), Some(10)).map(_.toOption.get)
      fuzzyVw <- Brands.search(xa, toby, "vehicles", Some("Volkswagn"), Some(5)).map(_.toOption.get)
      recordedViaAlias <- Brands.record(xa, toby, RecordReq("AP", "watches")).map(_.toOption.get)
    } yield expect(ap.headOption.exists(_.name == "Audemars Piguet")) and
      expect(audemars.headOption.exists(_.name == "Audemars Piguet")) and
      expect(vw.headOption.exists(_.name == "Volkswagen")) and
      expect(jlr.exists(_.name == "Land Rover")) and
      expect(jlr.exists(_.name == "Range Rover")) and
      expect(lr.exists(_.name == "Land Rover")) and
      expect(lr.exists(_.name == "Range Rover")) and
      expect(fuzzyVw.exists(_.name == "Volkswagen")) and
      expect.eql("Audemars Piguet", recordedViaAlias.name)
  }

  test("Issue #22 — model autocomplete resolves Porsche, Patek Philippe, and Miele models + custom contributions") {
    xa =>
      for {
        porscheModels <- Brands
          .searchModels(xa, toby, Some("Porsche"), Some("vehicles"), None, Some(10))
          .map(_.toOption.get)
        patekModels <- Brands
          .searchModels(xa, toby, Some("Patek"), Some("watches"), Some("5711"), Some(10))
          .map(_.toOption.get)
        mieleModels <- Brands
          .searchModels(xa, toby, Some("Miele"), Some("appliances"), Some("7000"), Some(10))
          .map(_.toOption.get)
        porscheBrand <- Brands.search(xa, toby, "vehicles", Some("porsche"), Some(1)).map(_.toOption.get.head)
        added <- Brands
          .addModel(xa, principal("staff"), porscheBrand.id, AddModelReq("911 S/T", Some("992-ST")))
          .map(_.toOption.get)
        byId <- Brands.modelsByBrand(xa, toby, porscheBrand.id, Some("S/T"), Some(5)).map(_.toOption.get)
      } yield expect(porscheModels.exists(_.name == "911 GT3 Touring")) and
        expect(porscheModels.exists(_.name == "Taycan")) and
        expect(patekModels.exists(_.name == "Nautilus 5711")) and
        expect(mieleModels.exists(_.name == "G 7000")) and
        expect.eql("community", added.status) and
        expect(byId.exists(_.id == added.id))
  }

  test(
    "Issue #22 — Principal moderation (verify + duplicate merge) preserves per-tenant hot cache without cross-tenant leakage"
  ) { xa =>
    val suffix = UUID.randomUUID().toString.take(6)
    val canonName = s"Maison Canon $suffix"
    val dupName = s"Maison Dup $suffix"
    for {
      tidA <- TenantRepo.create(s"br-a-$suffix", "Brand Tenant A").transact(xa)
      uA <- UserRepo.createInTenant("Principal A", s"pa-$suffix@test.local", "principal", tidA).transact(xa)
      pA = Principal(uA.id, s"sub-a-$suffix", uA.email, "principal", None, tidA)
      staffA = Principal(UUID.randomUUID(), s"st-a-$suffix", s"st-$suffix@test.local", "staff", None, tidA)

      tidB <- TenantRepo.create(s"br-b-$suffix", "Brand Tenant B").transact(xa)
      uB <- UserRepo.createInTenant("Principal B", s"pb-$suffix@test.local", "principal", tidB).transact(xa)
      pB = Principal(uB.id, s"sub-b-$suffix", uB.email, "principal", None, tidB)

      // Tenant A records canon 1x and dup 2x; Tenant B records canon 3x and dup 4x
      canon <- Brands.record(xa, pA, RecordReq(canonName, "watches")).map(_.toOption.get)
      dup <- Brands.record(xa, pA, RecordReq(dupName, "watches")).map(_.toOption.get)
      _ <- Brands.record(xa, pA, RecordReq(dupName, "watches"))
      _ <- Brands.record(xa, pB, RecordReq(canonName, "watches"))
      _ <- Brands.record(xa, pB, RecordReq(canonName, "watches"))
      _ <- Brands.record(xa, pB, RecordReq(canonName, "watches"))
      _ <- Brands.record(xa, pB, RecordReq(dupName, "watches"))
      _ <- Brands.record(xa, pB, RecordReq(dupName, "watches"))
      _ <- Brands.record(xa, pB, RecordReq(dupName, "watches"))
      _ <- Brands.record(xa, pB, RecordReq(dupName, "watches"))

      // Staff cannot verify, add alias, or merge (403 audited deny)
      staffVerify <- Brands.verify(xa, staffA, canon.id)
      staffAlias <- Brands.addAlias(xa, staffA, canon.id, AddAliasReq(s"MC$suffix"))
      staffMerge <- Brands.merge(xa, staffA, dup.id, MergeReq(canon.id))

      // Principal verifies canonical brand and merges duplicate into it
      verified <- Brands.verify(xa, pA, canon.id).map(_.toOption.get)
      merged <- Brands.merge(xa, pA, dup.id, MergeReq(canon.id)).map(_.toOption.get)

      // Verify per-tenant usage counts stayed strictly isolated: Tenant A = 1 + 2 = 3, Tenant B = 3 + 4 = 7
      countA <- sql"""select coalesce(sum(count), 0) from brand_usage
                      where brand_id = ${canon.id} and tenant_id = $tidA""".query[Long].unique.transact(xa)
      countB <- sql"""select coalesce(sum(count), 0) from brand_usage
                      where brand_id = ${canon.id} and tenant_id = $tidB""".query[Long].unique.transact(xa)
      leftoverDup <- sql"select count(*) from brand_usage where brand_id = ${dup.id}".query[Long].unique.transact(xa)

      // Searching by the retired duplicate name resolves to the canonical brand via registered alias
      viaDupName <- Brands.search(xa, pB, "watches", Some(dupName), Some(5)).map(_.toOption.get)
    } yield expect(staffVerify.left.exists(_._1.code == 403)) and
      expect(staffAlias.left.exists(_._1.code == 403)) and
      expect(staffMerge.left.exists(_._1.code == 403)) and
      expect.eql("verified", verified.status) and
      expect.eql(canon.id, merged.id) and
      expect.eql(3L, countA) and
      expect.eql(7L, countB) and
      expect.eql(0L, leftoverDup) and
      expect(viaDupName.map(_.id) == List(canon.id))
  }
}
