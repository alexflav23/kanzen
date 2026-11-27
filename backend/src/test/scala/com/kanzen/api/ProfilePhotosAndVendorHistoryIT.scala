package com.kanzen.api

import cats.effect.IO
import com.kanzen.api.Documents.{LinkReq, UploadReq}
import com.kanzen.asset.AssetRepo
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.docs.DocumentRepo
import com.kanzen.identity.UserRepo
import com.kanzen.people.PeopleRepo
import com.kanzen.product.ProductRepo
import com.kanzen.s3.ObjectStore
import com.kanzen.tenant.TenantRepo
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.time.LocalDate
import java.util.{Base64, UUID}

/** Issue #35 — End-to-end PostgreSQL integration tests for:
  *   1. Profile photo upload, replacement, removal (`DELETE /api/me/photo`, `DELETE /api/people/:id/photo`), and
  *      consistent resolution across `Me`, `People` (`list` + `detail`), and `Chat`. 2. Safe degradation when photo
  *      media is soft-deleted, missing from `ObjectStore`, or `hr_private` / under impersonation. 3. Vendor connected
  *      history (`GET /api/vendors/:id/history`) across Maintenance (plans, logs, defects), Bills & Expenses,
  *      Documents, and Asset/Product Supply Roles, including pagination, search filtering, property scope, `restricted
  *      \= true` financial/insurance redaction, and cross-tenant `404` isolation.
  */
object ProfilePhotosAndVendorHistoryIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private def b64(s: String): String = Base64.getEncoder.encodeToString(s.getBytes("UTF-8"))

  test(
    "AC1/AC2/AC3/AC6 — Profile photo upload, replace, remove, Chat/Me/People resolution & safe degradation on deleted/missing/hr_private media"
  ) { xa =>
    val slug = s"photo-${UUID.randomUUID().toString.take(8)}"
    for {
      store <- ObjectStore.inMemory
      setup <- (for {
        tid <- TenantRepo.create(slug, s"Estate $slug")
        pUser <- UserRepo.createInTenant("Principal Owner", s"p@$slug.test", "principal", tid)
        mUser <- UserRepo.createInTenant("House Manager", s"m@$slug.test", "manager", tid)
        sUser <- UserRepo.createInTenant("Housekeeper", s"s@$slug.test", "staff", tid)
        person <- PeopleRepo.insert(
          pUser.id,
          tid,
          Some(sUser.id),
          "Clara Bell",
          Some("Housekeeper"),
          Some("uk"),
          None,
          None,
          None
        )
      } yield (
        tid,
        Principal(pUser.id, s"p-$slug", pUser.email, "principal", None, tid),
        Principal(mUser.id, s"m-$slug", mUser.email, "manager", None, tid),
        Principal(sUser.id, s"s-$slug", sUser.email, "staff", None, tid),
        person
      )).transact(xa)
      (tid, principal, manager, staff, person) = setup

      // 1. Upload photo v1 and set on Clara via /api/me/photo -> resolves in Me, People.list, People.detail, and Chat.list
      photo1 <- Documents
        .upload(
          store,
          xa,
          manager,
          UploadReq("clara-v1.jpg", "photo", "image/jpeg", b64("JPEG-V1"), Some("household"), Some("manual"), None)
        )
        .map(_.toOption.get.document)
      _ <- Me.setPhoto(xa, staff, Me.PhotoReq(Some(photo1.id))).map(_.toOption.get)
      _ <- Chat.create(xa, manager, Chat.CreateChatReq(List(staff.userId)), Some(store)).map(_.toOption.get)

      meWithV1 <- Me.getMe(xa, staff, Some(store)).map(_.toOption.get)
      rosterWithV1 <- People.list(xa, manager, Some(store)).map(_.toOption.get)
      chatsWithV1 <- Chat.list(xa, manager, Some(store)).map(_.toOption.get)

      // 2. Replace with photo v2 via People.setPhoto
      photo2 <- Documents
        .upload(
          store,
          xa,
          manager,
          UploadReq("clara-v2.jpg", "photo", "image/jpeg", b64("JPEG-V2"), Some("household"), Some("manual"), None)
        )
        .map(_.toOption.get.document)
      detailWithV2 <- People
        .setPhoto(xa, manager, person.id, People.PhotoReq(Some(photo2.id)), Some(store))
        .map(_.toOption.get)
      meWithV2 <- Me.getMe(xa, staff, Some(store)).map(_.toOption.get)

      // 3. Remove via DELETE /api/people/:id/photo -> photoUrl becomes None while S3 original remains intact
      afterPersonDelete <- People.deletePhoto(xa, manager, person.id, Some(store)).map(_.toOption.get)
      meAfterDelete <- Me.getMe(xa, staff, Some(store)).map(_.toOption.get)
      v2OriginalStillInStore <- store.exists(s"documents/${manager.userId}/${photo2.id}/original.jpg")

      // Also verify DELETE /api/me/photo directly
      _ <- Me.setPhoto(xa, staff, Me.PhotoReq(Some(photo1.id))).map(_.toOption.get)
      _ <- Me.deletePhoto(xa, staff).map(_.toOption.get)
      meAfterSelfDelete <- Me.getMe(xa, staff, Some(store)).map(_.toOption.get)

      // 4. Soft-deleted photo document degrades cleanly to photoUrl = None (no 404/500)
      photo3 <- Documents
        .upload(
          store,
          xa,
          manager,
          UploadReq("clara-v3.jpg", "photo", "image/jpeg", b64("JPEG-V3"), Some("household"), Some("manual"), None)
        )
        .map(_.toOption.get.document)
      _ <- People.setPhoto(xa, manager, person.id, People.PhotoReq(Some(photo3.id)), Some(store)).map(_.toOption.get)
      _ <- Documents.softDelete(xa, manager, photo3.id).map(_.toOption.get)
      detailAfterSoftDel <- People.detail(xa, manager, person.id, Some(store)).map(_.toOption.get)

      // 5. Missing blob in ObjectStore degrades cleanly to photoUrl = None
      danglingDoc <- DocumentRepo
        .insert(
          UUID.randomUUID(),
          principal.userId,
          tid,
          "missing-blob.jpg",
          "photo",
          Some("image/jpeg"),
          Some(10L),
          "documents/missing/nonexistent.jpg",
          "deadbeef",
          "household",
          "manual",
          None
        )
        .transact(xa)
      _ <- PeopleRepo.setPhoto(person.id, tid, Some(danglingDoc.id)).transact(xa)
      detailWithMissingBlob <- People.detail(xa, principal, person.id, Some(store)).map(_.toOption.get)

      // 6. hr_private photo media obeys visibility & impersonation: visible to Principal, None for Manager & Impersonated Staff
      hrPhoto <- Documents
        .upload(
          store,
          xa,
          principal,
          UploadReq("id-scan.jpg", "photo", "image/jpeg", b64("HR-ID-SCAN"), Some("hr_private"), Some("manual"), None)
        )
        .map(_.toOption.get.document)
      // Manager cannot attach an inaccessible hr_private docId as avatar (no existence oracle)
      mgrProbeHrPhoto <- People.setPhoto(xa, manager, person.id, People.PhotoReq(Some(hrPhoto.id)), Some(store))
      _ <- People.setPhoto(xa, principal, person.id, People.PhotoReq(Some(hrPhoto.id)), Some(store)).map(_.toOption.get)
      principalSeesHrPhoto <- People.detail(xa, principal, person.id, Some(store)).map(_.toOption.get)
      mgrSeesNoHrPhoto <- People.detail(xa, manager, person.id, Some(store)).map(_.toOption.get)
      impStaffSeesNoHrPhoto <- Me
        .getMe(xa, staff.copy(impersonatedBy = Some(principal.userId)), Some(store))
        .map(_.toOption.get)
    } yield expect(meWithV1.photoUrl.exists(_.contains(photo1.id.toString))) and
      expect(rosterWithV1.find(_.id == person.id).flatMap(_.photoUrl).exists(_.contains(photo1.id.toString))) and
      expect(chatsWithV1.head.memberProfiles.head.photoUrl.exists(_.contains(photo1.id.toString))) and
      expect(detailWithV2.photoUrl.exists(_.contains(photo2.id.toString))) and
      expect(meWithV2.photoUrl.exists(_.contains(photo2.id.toString))) and
      expect(afterPersonDelete.photoUrl.isEmpty) and
      expect(meAfterDelete.photoUrl.isEmpty) and
      expect(v2OriginalStillInStore) and
      expect(meAfterSelfDelete.photoUrl.isEmpty) and
      expect(detailAfterSoftDel.photoUrl.isEmpty) and
      expect(detailWithMissingBlob.photoUrl.isEmpty) and
      expect(mgrProbeHrPhoto.left.exists(_._1.code == 400)) and
      expect(principalSeesHrPhoto.photoUrl.isDefined) and
      expect(mgrSeesNoHrPhoto.photoUrl.isEmpty) and
      expect(impStaffSeesNoHrPhoto.photoUrl.isEmpty)
  }

  test(
    "AC4/AC5/AC6 — Vendor connected history shows maintenance, bills/expenses, documents & asset/product roles with pagination, filtering & role/property/tenant boundaries"
  ) { xa =>
    val slug = s"vhist-${UUID.randomUUID().toString.take(8)}"
    val vendorName = "Bespoke Climate & Conservation Ltd"
    for {
      store <- ObjectStore.inMemory
      setup <- (for {
        tid <- TenantRepo.create(slug, s"Estate $slug")
        otherTid <- TenantRepo.create(s"other-$slug", "Foreign Estate")
        pUser <- UserRepo.createInTenant("Principal", s"p@$slug.test", "principal", tid)
        mUser <- UserRepo.createInTenant("Manager", s"m@$slug.test", "manager", tid)
        lonStaffUser <- UserRepo.createInTenant("London Staff", s"lon@$slug.test", "staff", tid)
        sgStaffUser <- UserRepo.createInTenant("SG Staff", s"sg@$slug.test", "staff", tid)
        foreignUser <- UserRepo.createInTenant("Foreign Principal", s"fp@$slug.test", "principal", otherTid)

        londonProp <-
          sql"""insert into properties (owner_id, name, jurisdiction, default_currency, status, tenant_id)
                  values (${pUser.id}, 'Belgravia House', 'uk', 'GBP', 'active', $tid) returning id"""
            .query[UUID]
            .unique
        sgProp <-
          sql"""insert into properties (owner_id, name, jurisdiction, default_currency, status, tenant_id)
                  values (${pUser.id}, 'Nassim Villa', 'sg', 'SGD', 'active', $tid) returning id""".query[UUID].unique
        londonLoc <-
          sql"""insert into locations (owner_id, property_id, name, kind, tenant_id)
                  values (${pUser.id}, $londonProp, 'Wine Cellar', 'room', $tid) returning id""".query[UUID].unique

        _ <-
          sql"""insert into user_property_scopes (user_id, property_id, tenant_id) values
                  (${lonStaffUser.id}, $londonProp, $tid),
                  (${sgStaffUser.id}, $sgProp, $tid)""".update.run
        // Grant staff maintenance:view + defect:view so London Staff can inspect property maintenance without finance
        _ <-
          sql"""insert into permission_rules (role_name, resource, field, level, tenant_id) values
                  ('staff', 'maintenance', null, 'read', $tid),
                  ('staff', 'defect', null, 'read', $tid)
                  on conflict do nothing""".update.run
      } yield (
        tid,
        londonProp,
        sgProp,
        londonLoc,
        Principal(pUser.id, s"p-$slug", pUser.email, "principal", None, tid),
        Principal(mUser.id, s"m-$slug", mUser.email, "manager", None, tid),
        Principal(lonStaffUser.id, s"ls-$slug", lonStaffUser.email, "staff", None, tid),
        Principal(sgStaffUser.id, s"ss-$slug", sgStaffUser.email, "staff", None, tid),
        Principal(foreignUser.id, s"fp-$slug", foreignUser.email, "principal", None, otherTid)
      )).transact(xa)
      (tid, londonProp, sgProp, londonLoc, principal, manager, lonStaff, sgStaff, foreignPrincipal) = setup

      // Create vendor and approve for Belgravia House (London)
      vendor <- Vendors
        .create(
          xa,
          manager,
          Vendors.CreateReq(vendorName, Some("business"), Some("hvac"), None, Some(LocalDate.now().plusDays(180)), None)
        )
        .map(_.toOption.get)
      _ <- Vendors.approve(xa, manager, vendor.id, londonProp).map(_.toOption.get)

      // 1. Maintenance: London plan + completed log + assigned defect, PLUS an out-of-scope Singapore plan
      lonPlan <- Maintenance
        .create(
          xa,
          manager,
          Maintenance.CreateReq(
            "Cellar Chiller Service",
            Some(londonProp),
            Some(vendorName),
            "quarterly",
            LocalDate.now().plusDays(15),
            Some(7)
          )
        )
        .map(_.toOption.get)
      _ <- Maintenance
        .complete(xa, manager, lonPlan.id, Maintenance.CompleteReq(Some(LocalDate.now().minusDays(2)), Some(45000L)))
        .map(_.toOption.get)
      _ <- Maintenance
        .create(
          xa,
          manager,
          Maintenance.CreateReq(
            "Singapore Aircon Overhaul",
            Some(sgProp),
            Some(vendorName),
            "annually",
            LocalDate.now().plusDays(30),
            Some(7)
          )
        )
        .map(_.toOption.get)
      defect <- Defects
        .raise(
          xa,
          manager,
          Defects.RaiseReq(londonProp, Some(londonLoc), "Cellar humidity spike", Some("Check condenser"), "high")
        )
        .map(_.toOption.get)
      _ <- Defects.assign(xa, manager, defect.id, Defects.AssignReq(Some(vendor.id))).map(_.toOption.get)

      // 2. Finance: Bill + Expense
      _ <- Finance
        .createBill(
          xa,
          manager,
          Finance.CreateBillReq(vendorName, Some(londonProp), Some("HVAC"), 120000L, "GBP", Some("quarterly"))
        )
        .map(_.toOption.get)
      _ <- Expenses
        .submit(
          xa,
          manager,
          Expenses.SubmitReq(
            Some(vendorName),
            Some("Emergency refrigerant top-up"),
            38000L,
            "GBP",
            Some(londonProp),
            None,
            None,
            None,
            None
          )
        )
        .map(_.toOption.get)

      // 3. Documents: household insurance cert + hr_private background check
      certDoc <- Documents
        .upload(
          store,
          xa,
          manager,
          UploadReq(
            "liability-certificate.pdf",
            "insurance",
            "application/pdf",
            b64("CERT-PDF"),
            Some("household"),
            Some("manual"),
            Some(londonProp)
          )
        )
        .map(_.toOption.get.document)
      _ <- Documents
        .addLink(xa, manager, certDoc.id, LinkReq("vendor", vendor.id, Some("insurance_cert")))
        .map(_.toOption.get)
      hrVendorDoc <- Documents
        .upload(
          store,
          xa,
          principal,
          UploadReq(
            "vetting-background.pdf",
            "hr",
            "application/pdf",
            b64("VET-PDF"),
            Some("hr_private"),
            Some("manual"),
            Some(londonProp)
          )
        )
        .map(_.toOption.get.document)
      _ <- Documents
        .addLink(xa, principal, hrVendorDoc.id, LinkReq("vendor", vendor.id, Some("vetting")))
        .map(_.toOption.get)

      // 4. Asset provenance party, warranty, Principal-private insurance, and Product preferred vendor
      catId <- AssetRepo.createCategory("Climate Equipment", None, tid).transact(xa)
      cellarAsset <- Assets
        .create(
          xa,
          principal,
          Assets.CreateReq(
            "EuroCave Royale",
            Some("EuroCave"),
            catId,
            None,
            "unique",
            1,
            None,
            None,
            None,
            None,
            Some(londonLoc),
            None
          )
        )
        .map(_.toOption.get)
      _ <- Provenance
        .addParty(
          xa,
          manager,
          cellarAsset.id,
          Provenance.AddPartyReq("restorer", vendorName, Some("Annual calibration"))
        )
        .map(_.toOption.get)
      _ <- Provenance
        .addWarranty(
          xa,
          manager,
          cellarAsset.id,
          Provenance.AddWarrantyReq(Some(vendorName), Some(LocalDate.now()), Some(LocalDate.now().plusYears(2)))
        )
        .map(_.toOption.get)
      _ <- Provenance
        .setInsurance(
          xa,
          principal,
          cellarAsset.id,
          Provenance.SetInsuranceReq(insured = true, Some("POL-99"), Some(vendorName), Some(2500000L), None)
        )
        .map(_.toOption.get)
      prod <- ProductRepo
        .insertOwned(principal.userId, "HEPA Cellar Filter Cartridge", Some("H13"), Some("pack"), tid)
        .transact(xa)
      _ <- ProductRepo
        .addVendor(prod.id, Some(vendorName), Some("https://bespoke-climate.example/filters"), preferred = true, tid)
        .transact(xa)

      // Query as Principal (full access)
      pHist <- Vendors.history(xa, principal, vendor.id, store = Some(store)).map(_.toOption.get)

      // Query as Manager (no hr_private doc, no Principal-private asset_insurance!)
      mHist <- Vendors.history(xa, manager, vendor.id, store = Some(store)).map(_.toOption.get)

      // Query as London Staff (scoped to Belgravia only; finance & docs & assets restricted, maintenance costs stripped!)
      sHist <- Vendors.history(xa, lonStaff, vendor.id, store = Some(store)).map(_.toOption.get)

      // Singapore Staff denied on London-only vendor (403); Foreign Tenant Principal gets 404
      sgDenied <- Vendors.history(xa, sgStaff, vendor.id, store = Some(store))
      foreign404 <- Vendors.history(xa, foreignPrincipal, vendor.id, store = Some(store))

      // Pagination & query filtering check
      filteredChiller <- Vendors
        .history(xa, principal, vendor.id, q = Some("Chiller"), store = Some(store))
        .map(_.toOption.get)
      page1 <- Vendors
        .history(
          xa,
          principal,
          vendor.id,
          kind = Some("assets"),
          limit = Some(2),
          offset = Some(0),
          store = Some(store)
        )
        .map(_.toOption.get)
      page2 <- Vendors
        .history(
          xa,
          principal,
          vendor.id,
          kind = Some("assets"),
          limit = Some(2),
          offset = Some(2),
          store = Some(store)
        )
        .map(_.toOption.get)
    } yield expect.eql(4, pHist.maintenance.total) and // 2 plans + 1 log + 1 defect
      expect.eql(2, pHist.finance.total) and // 1 bill + 1 expense
      expect(!pHist.finance.restricted) and
      expect.eql(2, pHist.documents.total) and // household + hr_private
      expect.eql(4, pHist.assetRoles.total) and // party + warranty + insurance + product_vendor
      expect(pHist.assetRoles.items.exists(a => a.kind == "party" && a.route == s"/inventory/${cellarAsset.id}")) and
      expect(pHist.assetRoles.items.exists(a => a.kind == "product_vendor" && a.route == "/supplies")) and
      // Manager sees household doc only & no Principal-private insurance role
      expect.eql(1, mHist.documents.total) and
      expect(mHist.documents.items.forall(_.visibility == "household")) and
      expect.eql(3, mHist.assetRoles.total) and
      expect(!mHist.assetRoles.items.exists(_.kind == "insurance")) and
      // London Staff sees only London maintenance (no Singapore plan!), stripped costs, restricted finance,
      // household London doc only (no hr_private!), and product supply role only (no registry asset roles!)
      expect(sHist.maintenance.items.nonEmpty) and
      expect(!sHist.maintenance.items.exists(_.title.contains("Singapore"))) and
      expect(sHist.maintenance.items.forall(_.costMinor.isEmpty)) and
      expect(sHist.finance.restricted && sHist.finance.items.isEmpty) and
      expect.eql(List(certDoc.id), sHist.documents.items.map(_.id)) and
      expect(sHist.assetRoles.items.forall(_.kind == "product_vendor")) and
      expect(sgDenied.left.exists(_._1.code == 403)) and
      expect(foreign404.left.exists(_._1.code == 404)) and
      // Filter & pagination
      expect(filteredChiller.maintenance.items.forall(_.title.contains("Chiller"))) and
      expect.eql(0, filteredChiller.documents.total) and
      expect.eql(2, page1.assetRoles.items.size) and
      expect.eql(4, page1.assetRoles.total) and
      expect.eql(2, page2.assetRoles.items.size) and
      expect(page1.assetRoles.items.map(_.kind).intersect(page2.assetRoles.items.map(_.kind)).isEmpty)
  }
}
