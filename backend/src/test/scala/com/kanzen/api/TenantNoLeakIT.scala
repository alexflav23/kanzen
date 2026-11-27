package com.kanzen.api

import cats.effect.IO
import com.kanzen.api.Assets.CreateReq
import com.kanzen.asset.AssetRepo
import com.kanzen.auth.Principal
import com.kanzen.authz.Authz
import com.kanzen.bank.BankRepo
import com.kanzen.calendar.CalendarRepo
import com.kanzen.db.TestDb
import com.kanzen.docs.DocumentRepo
import com.kanzen.events.{Actor, Envelope, EventRepo, Subject}
import com.kanzen.identity.UserRepo
import com.kanzen.inbox.{CollabInboxRepo, StubEmailSource}
import com.kanzen.index.{EntityDocRepo, IndexReconcile}
import com.kanzen.ledger.{LedgerRepo, LedgerService}
import com.kanzen.notify.DeviceRepo
import com.kanzen.people.PeopleRepo
import com.kanzen.realtime.{RealtimeFilter, RtEvent}
import com.kanzen.s3.ObjectStore
import com.kanzen.search.SearchRepo
import com.kanzen.tasks.TaskRepo
import com.kanzen.tenant.{Tenant, TenantRepo}
import com.kanzen.vendor.VendorRepo
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.syntax._
import weaver.IOSuite

import java.time.LocalDate
import java.util.UUID

/** Issues #1 & #2 — Comprehensive 2-tenant bidirectional isolation suite across every tenant-owned domain.
  *
  * Verifies that Tenant A and Tenant B never leak rows, existence (cross-tenant direct-ID reads/updates/deletes return
  * `404`), aggregates, search hits, NL/RAG documents, outbox/realtime frames, notifications, audit entries, or custom
  * RBAC definitions in either direction.
  */
object TenantNoLeakIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  // Tenant A = seeded default tenant; tobyA is its principal
  private val tobyA =
    Principal(UUID.fromString("10000000-0000-0000-0000-000000000001"), "t", "flavian@kanzen.local", "principal")

  private def newPrincipal(xa: Transactor[IO], prefix: String = "tnl"): IO[Principal] =
    for {
      tid <- TenantRepo.create(s"$prefix-${UUID.randomUUID().toString.take(8)}", s"Tenant $prefix").transact(xa)
      u <- UserRepo
        .createInTenant(s"Owner $prefix", s"owner-${tid.toString.take(8)}@tnl.test", "principal", tid)
        .transact(xa)
    } yield Principal(u.id, u.id.toString, u.email, "principal", None, tid)

  private def newTenant(xa: Transactor[IO]): IO[UUID] = newPrincipal(xa).map(_.tenantId)

  private def req(title: String, cat: UUID, cost: Option[Long] = None) =
    CreateReq(title, None, cat, None, "unique", 1, None, cost, cost.map(_ => "GBP"), None, None, None)

  test("1. assets & restructure: list, direct-ID 404, cross-tenant category 400/no-leak, and merge/split isolation") {
    xa =>
      for {
        store <- ObjectStore.inMemory
        pB <- newPrincipal(xa, "asset")
        catA <- AssetRepo.createCategory("TNL-cat-A", None, Tenant.DefaultId).transact(xa)
        catB <- AssetRepo.createCategory("TNL-cat-B", None, pB.tenantId).transact(xa)
        // Cross-tenant category reference on create is rejected
        bForgesCatA <- Assets.create(xa, pB, req("Forged category", catA))
        aAsset <- Assets.create(xa, tobyA, req("A-only widget", catA, Some(10000L))).map(_.toOption.get)
        bAsset <- Assets.create(xa, pB, req("B-secret heirloom", catB, Some(25000L))).map(_.toOption.get)

        aList <- Assets.list(xa, tobyA, store, None, None).map(_.toOption.get)
        bList <- Assets.list(xa, pB, store, None, None).map(_.toOption.get)
        aSeesBById <- Assets.detail(xa, tobyA, bAsset.id)
        bSeesAById <- Assets.detail(xa, pB, aAsset.id)
        aEditsB <- Assets.update(xa, tobyA, bAsset.id, Assets.EditReq("Hijack", None, catA, "owned"))
        bMovesA <- Assets.move(xa, pB, aAsset.id, Assets.MoveReq(None, Some("Hijack move")))
        aCustodyB <- Assets.changeCustody(xa, tobyA, bAsset.id, Assets.CustodyReq("in_storage", None))
        // Restructure cross-tenant merge & split return 404 without mutating either asset
        aMergesB <- Restructure.merge(xa, tobyA, Restructure.MergeReq(aAsset.id, bAsset.id))
        bSplitsA <- Restructure.split(xa, pB, Restructure.SplitReq(aAsset.id, 2))
      } yield expect(bForgesCatA.isLeft) and
        expect(aList.exists(_.id == aAsset.id)) and
        expect(!aList.exists(_.id == bAsset.id)) and
        expect(bList.exists(_.id == bAsset.id)) and
        expect(!bList.exists(_.id == aAsset.id)) and
        expect(aSeesBById.left.exists(_._1.code == 404)) and
        expect(bSeesAById.left.exists(_._1.code == 404)) and
        expect(aEditsB.left.exists(_._1.code == 404)) and
        expect(bMovesA.left.exists(_._1.code == 404)) and
        expect(aCustodyB.left.exists(_._1.code == 404)) and
        expect(aMergesB.left.exists(_._1.code == 404)) and
        expect(bSplitsA.left.exists(_._1.code == 404))
  }

  test("2. asset events, valuations, warranties, insurance & provenance: cross-tenant reads/writes return 404") { xa =>
    for {
      pA <- newPrincipal(xa, "provA")
      pB <- newPrincipal(xa, "provB")
      catA <- AssetRepo.createCategory("Prov-A", None, pA.tenantId).transact(xa)
      catB <- AssetRepo.createCategory("Prov-B", None, pB.tenantId).transact(xa)
      aAsset <- Assets.create(xa, pA, req("A Patek", catA)).map(_.toOption.get)
      bAsset <- Assets.create(xa, pB, req("B Picasso", catB)).map(_.toOption.get)

      _ <- AssetEvents
        .log(xa, pA, aAsset.id, AssetEvents.LogReq("serviced", Some(45000L), Some("GBP"), Some("Service")))
        .map(_.toOption.get)
      _ <- Valuations
        .record(xa, pB, bAsset.id, Valuations.RecordReq("appraisal", 9000000L, "GBP", Some("Sotheby's")))
        .map(_.toOption.get)
      _ <- Provenance
        .addWarranty(xa, pA, aAsset.id, Provenance.AddWarrantyReq(Some("Patek"), None, None))
        .map(_.toOption.get)
      _ <- Provenance
        .setInsurance(
          xa,
          pB,
          bAsset.id,
          Provenance.SetInsuranceReq(insured = true, Some("CHB-9"), Some("Chubb"), Some(9000000L), None)
        )
        .map(_.toOption.get)

      bReadsATimeline <- AssetEvents.timeline(xa, pB, aAsset.id)
      bLogsOnA <- AssetEvents.log(xa, pB, aAsset.id, AssetEvents.LogReq("note", None, None, Some("intrude")))
      aReadsBVals <- Valuations.list(xa, pA, bAsset.id)
      aValsOnB <- Valuations.record(xa, pA, bAsset.id, Valuations.RecordReq("market", 1L, "GBP", None))
      bReadsAWarr <- Provenance.warranties(xa, pB, aAsset.id)
      aReadsBIns <- Provenance.getInsurance(xa, pA, bAsset.id)
      aSetsBIns <- Provenance.setInsurance(
        xa,
        pA,
        bAsset.id,
        Provenance.SetInsuranceReq(insured = false, None, None, None, None)
      )
      bInsStillIntact <- Provenance.getInsurance(xa, pB, bAsset.id).map(_.toOption.get)
    } yield expect(bReadsATimeline.left.exists(_._1.code == 404)) and
      expect(bLogsOnA.left.exists(_._1.code == 404)) and
      expect(aReadsBVals.left.exists(_._1.code == 404)) and
      expect(aValsOnB.left.exists(_._1.code == 404)) and
      expect(bReadsAWarr.left.exists(_._1.code == 404)) and
      expect(aReadsBIns.left.exists(_._1.code == 404)) and
      expect(aSetsBIns.left.exists(_._1.code == 404)) and
      expect(bInsStillIntact.insured)
  }

  test("3. collections & asset groups: lists, members, and cross-tenant membership mutations are isolated") { xa =>
    for {
      pA <- newPrincipal(xa, "colA")
      pB <- newPrincipal(xa, "colB")
      catA <- AssetRepo.createCategory("ColCatA", None, pA.tenantId).transact(xa)
      catB <- AssetRepo.createCategory("ColCatB", None, pB.tenantId).transact(xa)
      aAsset <- Assets.create(xa, pA, req("A Chair", catA)).map(_.toOption.get)
      bAsset <- Assets.create(xa, pB, req("B Sculpture", catB)).map(_.toOption.get)

      cA <- Collections.create(xa, pA, Collections.CreateReq("A Gallery", None)).map(_.toOption.get)
      cB <- Collections.create(xa, pB, Collections.CreateReq("B Vault", None)).map(_.toOption.get)
      _ <- Collections.addMember(xa, pA, cA.id, Collections.AddMemberReq(aAsset.id)).map(_.toOption.get)

      gA <- Groups.create(xa, pA, Groups.CreateReq("A Dining Set", "set", None)).map(_.toOption.get)
      gB <- Groups.create(xa, pB, Groups.CreateReq("B Lighting Rig", "rig", None)).map(_.toOption.get)
      _ <- Groups.addToGroup(xa, pA, aAsset.id, Groups.AddReq(gA.id)).map(_.toOption.get)

      aCols <- Collections.list(xa, pA).map(_.toOption.get)
      bSeesAColMembers <- Collections.members(xa, pB, cA.id)
      aAddsBAssetToACol <- Collections.addMember(xa, pA, cA.id, Collections.AddMemberReq(bAsset.id))
      aAddsAAssetToBCol <- Collections.addMember(xa, pA, cB.id, Collections.AddMemberReq(aAsset.id))

      bGroups <- Groups.list(xa, pB).map(_.toOption.get)
      bSeesAGroupsForAsset <- Groups.forAsset(xa, pB, aAsset.id)
      aAddsBAssetToAGroup <- Groups.addToGroup(xa, pA, bAsset.id, Groups.AddReq(gA.id))
      bRemovesAAssetFromAGroup <- Groups.removeFromGroup(xa, pB, aAsset.id, gA.id)
    } yield expect(aCols.map(_.id) == List(cA.id)) and
      expect(bSeesAColMembers.left.exists(_._1.code == 404)) and
      expect(aAddsBAssetToACol.left.exists(_._1.code == 404)) and
      expect(aAddsAAssetToBCol.left.exists(_._1.code == 404)) and
      expect(bGroups.map(_.id) == List(gB.id)) and
      expect(bSeesAGroupsForAsset.left.exists(_._1.code == 404)) and
      expect(aAddsBAssetToAGroup.left.exists(_._1.code == 404)) and
      expect(bRemovesAAssetFromAGroup.left.exists(_._1.code == 404))
  }

  test("4. tasks & projects: lists, direct-ID reads, and cross-tenant complete/update/delete return 404") { xa =>
    for {
      pA <- newPrincipal(xa, "tskA")
      pB <- newPrincipal(xa, "tskB")
      projA <- Tasks.createProject(xa, pA, Tasks.CreateProjectReq("A Ops", None)).map(_.toOption.get)
      projB <- Tasks.createProject(xa, pB, Tasks.CreateProjectReq("B Ops", None)).map(_.toOption.get)
      bCreatesInProjA <- Tasks.create(xa, pB, Tasks.CreateTaskReq(projA.id, "Cross-tenant task", None, None))
      aTask <- Tasks.create(xa, pA, Tasks.CreateTaskReq(projA.id, "A-only task", None, None)).map(_.toOption.get)
      bTask <- Tasks.create(xa, pB, Tasks.CreateTaskReq(projB.id, "B-only task", None, None)).map(_.toOption.get)

      aList <- Tasks.list(xa, pA, None).map(_.toOption.get)
      bList <- Tasks.list(xa, pB, None).map(_.toOption.get)
      aSeesB <- TaskRepo.get(bTask.id, pA.tenantId).transact(xa)
      bCompletesA <- Tasks.complete(xa, pB, aTask.id)
      aDeletesB <- Tasks.delete(xa, pA, bTask.id)
    } yield expect(bCreatesInProjA.left.exists(_._1.code == 404)) and
      expect(aList.map(_.id) == List(aTask.id)) and
      expect(bList.map(_.id) == List(bTask.id)) and
      expect(aSeesB.isEmpty) and
      expect(bCompletesA.left.exists(_._1.code == 404)) and
      expect(aDeletesB.left.exists(_._1.code == 404))
  }

  test("5. finance: bills, pay queue, expenses, budgets, receipts, bank & reconciliation are strictly isolated") { xa =>
    for {
      pA <- newPrincipal(xa, "finA")
      pB <- newPrincipal(xa, "finB")

      // Bills + Pay Queue
      aBill <- Finance
        .createBill(xa, pA, Finance.CreateBillReq("A Water", None, None, 5000L, "GBP", Some("monthly")))
        .map(_.toOption.get)
      bBill <- Finance
        .createBill(xa, pB, Finance.CreateBillReq("B Power", None, None, 9000L, "GBP", Some("monthly")))
        .map(_.toOption.get)
      aPmt <- Finance
        .schedule(xa, pA, Finance.ScheduleReq(Some(aBill.id), None, 5000L, "GBP", "manual"))
        .map(_.toOption.get)
      bSchedulesABill <- Finance.schedule(xa, pB, Finance.ScheduleReq(Some(aBill.id), None, 5000L, "GBP", "manual"))
      bMarksAPmtPaid <- Finance.markPaid(xa, pB, aPmt.id)
      aSeenBBill <- Finance.recordSeen(xa, pA, bBill.id, 9100L)
      aQueue <- Finance.queue(xa, pA).map(_.toOption.get)
      bQueue <- Finance.queue(xa, pB).map(_.toOption.get)

      // Expenses + Budgets (actuals rollup must not cross tenants!)
      aBudget <- Expenses
        .createBudget(xa, pA, Expenses.CreateBudgetReq(None, None, "monthly", 100000L, "GBP"))
        .map(_.toOption.get)
      bExp <- Expenses
        .submit(xa, pB, Expenses.SubmitReq(Some("B Vendor"), None, 40000L, "GBP", None, None, None, None, None))
        .map(_.toOption.get)
      _ <- Expenses.approve(xa, pB, bExp.id).map(_.toOption.get)
      aApprovesBExp <- Expenses.approve(xa, pA, bExp.id)
      bDeletesABudget <- Expenses.deleteBudget(xa, pB, aBudget.id)
      aBudgets <- Expenses.listBudgets(xa, pA).map(_.toOption.get)

      // Receipts + Brand Spend
      aRec <- Receipts
        .create(
          xa,
          pA,
          Receipts.CreateReq(
            None,
            Some("Harrods"),
            Some(12000L),
            Some("GBP"),
            List(Receipts.LineIn(Some("Fortnum Tea"), Some(12000L), Some("GBP"), Some("groceries")))
          )
        )
        .map(_.toOption.get)
      bRec <- Receipts
        .create(
          xa,
          pB,
          Receipts.CreateReq(
            None,
            Some("Harrods"),
            Some(88000L),
            Some("GBP"),
            List(Receipts.LineIn(Some("Fortnum Tea"), Some(88000L), Some("GBP"), Some("groceries")))
          )
        )
        .map(_.toOption.get)
      aSeesBRec <- Receipts.detail(xa, pA, bRec.receipt.id)
      bConfirmsALine <- Receipts.confirmLine(xa, pB, aRec.receipt.id, aRec.lines.head.id, "food")
      aSpend <- Receipts.spend(xa, pA, "Fortnum Tea").map(_.toOption.get)
      bSpend <- Receipts.spend(xa, pB, "Fortnum Tea").map(_.toOption.get)

      // Bank + Reconciliation
      aBank <- BankRepo.createAccount("A Coutts", "GBP", Some("checking"), pA.tenantId).transact(xa)
      _ <- Bank.importCsv(xa, pA, aBank.id, "tx-1,2026-07-01,-12000,GBP,debit,Harrods").map(_.toOption.get)
      aTxns <- Bank.transactions(xa, pA, aBank.id).map(_.toOption.get)
      bReadsABank <- Bank.transactions(xa, pB, aBank.id)
      bUnmatchedA <- Reconciliation.unmatched(xa, pB, aBank.id)
      aMatchesBReceipt <- Reconciliation.matchTxn(xa, pA, Reconciliation.MatchReq(aTxns.head.id, bRec.receipt.id))
    } yield expect(bSchedulesABill.left.exists(_._1.code == 404)) and
      expect(bMarksAPmtPaid.left.exists(_._1.code == 404)) and
      expect(aSeenBBill.left.exists(_._1.code == 404)) and
      expect(aQueue.map(_.id) == List(aPmt.id)) and
      expect(bQueue.isEmpty) and
      expect(aApprovesBExp.left.exists(_._1.code == 404)) and
      expect(bDeletesABudget.left.exists(_._1.code == 404)) and
      expect.eql(0L, aBudgets.find(_.id == aBudget.id).get.actualMinor) and
      expect(aSeesBRec.left.exists(_._1.code == 404)) and
      expect(bConfirmsALine.left.exists(_._1.code == 404)) and
      expect.eql(12000L, aSpend.totalMinor) and
      expect.eql(88000L, bSpend.totalMinor) and
      expect(bReadsABank.left.exists(_._1.code == 404)) and
      expect(bUnmatchedA.left.exists(_._1.code == 404)) and
      expect(aMatchesBReceipt.left.exists(_._1.code == 404))
  }

  test("6. calendar: merged window and event updates/deletes are strictly tenant-isolated") { xa =>
    val day = LocalDate.of(2026, 7, 15)
    for {
      tenantB <- newTenant(xa)
      aEv <- CalendarRepo
        .createNative(UUID.randomUUID(), Tenant.DefaultId, "A dentist", day, "manual", None, "manual", None)
        .transact(xa)
      bEv <- CalendarRepo
        .createNative(UUID.randomUUID(), tenantB, "B board meeting", day, "manual", None, "manual", None)
        .transact(xa)
      aMerged <- CalendarRepo.merged(Tenant.DefaultId, day, day).transact(xa)
      bMerged <- CalendarRepo.merged(tenantB, day, day).transact(xa)
      bDeletesA <- CalendarRepo.softDelete(aEv, tenantB).transact(xa)
    } yield expect(aMerged.exists(_.id == aEv)) and expect(!aMerged.exists(_.id == bEv)) and
      expect(bMerged.exists(_.id == bEv)) and expect(!bMerged.exists(_.id == aEv)) and
      expect.eql(0, bDeletesA)
  }

  test("7. properties, locations & defects: scoping primitive and cross-tenant mutations return 404") { xa =>
    for {
      pA <- newPrincipal(xa, "prpA")
      pB <- newPrincipal(xa, "prpB")
      aProp <- Properties
        .create(xa, pA, Properties.CreateReq("A Townhouse", None, Some("uk"), Some("house"), Some("owned"), "GBP"))
        .map(_.toOption.get)
      bProp <- Properties
        .create(xa, pB, Properties.CreateReq("B Villa", None, Some("sg"), Some("house"), Some("owned"), "SGD"))
        .map(_.toOption.get)
      aLoc <- Locations
        .create(xa, pA, Locations.CreateReq(aProp.id, None, "room", "Vault Room", None, None, None))
        .map(_.toOption.get)
      aDef <- Defects
        .raise(xa, pA, Defects.RaiseReq(aProp.id, Some(aLoc.id), "Damp wall", None, "medium"))
        .map(_.toOption.get)

      aVisible <- Properties.list(xa, pA).map(_.toOption.get)
      bVisible <- Properties.list(xa, pB).map(_.toOption.get)
      bPatchesAProp <- Properties.patch(xa, pB, aProp.id, Properties.PatchReq("Hijacked", None, None, None, None))
      bReadsATree <- Locations.tree(xa, pB, aProp.id)
      bCreatesLocInA <- Locations.create(
        xa,
        pB,
        Locations.CreateReq(aProp.id, None, "room", "Intruder", None, None, None)
      )
      bReadsADefects <- Defects.list(xa, pB, aProp.id, None)
      bTransitionsADefect <- Defects.transition(xa, pB, aDef.id, "resolved")
    } yield expect(aVisible.map(_.id) == List(aProp.id)) and
      expect(bVisible.map(_.id) == List(bProp.id)) and
      expect(bPatchesAProp.left.exists(_._1.code == 404)) and
      expect(bReadsATree.left.exists(_._1.code == 404)) and
      expect(bCreatesLocInA.left.exists(_._1.code == 404)) and
      expect(bReadsADefects.left.exists(_._1.code == 404)) and
      expect(bTransitionsADefect.left.exists(_._1.code == 404))
  }

  test("8. comms: comments, mailboxes & threads are tenant-isolated (cross-tenant sync/detail returns 404)") { xa =>
    val ent = UUID.randomUUID()
    for {
      pB <- newPrincipal(xa, "comB")
      tenantB = pB.tenantId
      aCid <- CollabInboxRepo
        .addComment(UUID.randomUUID(), Tenant.DefaultId, "asset", ent, UUID.randomUUID(), "A internal note", Nil)
        .transact(xa)
      bCid <- CollabInboxRepo
        .addComment(UUID.randomUUID(), tenantB, "asset", ent, UUID.randomUUID(), "B internal note", Nil)
        .transact(xa)
      aComments <- CollabInboxRepo.comments(Tenant.DefaultId, "asset", ent).transact(xa)
      bComments <- CollabInboxRepo.comments(tenantB, "asset", ent).transact(xa)
      bInbox <-
        sql"""insert into mail_inboxes (owner_id, tenant_id, address, label, kind, visibility)
              values (${pB.userId}, $tenantB, ${"b-" + UUID.randomUUID() + "@x"}, 'B Box', 'operational', 'staff')
              returning id""".query[UUID].unique.transact(xa)
      bThread <-
        sql"""insert into email_threads (owner_id, inbox_id, tenant_id, subject, snippet, status)
              values (${pB.userId}, $bInbox, $tenantB, 'B Private Wire', 'confidential', 'open')
              returning id""".query[UUID].unique.transact(xa)
      aInboxes <- CollabInboxRepo.inboxes(Tenant.DefaultId, None, "principal").transact(xa)
      aSyncsBInbox <- Inbox.syncInbox(xa, tobyA, bInbox, StubEmailSource)
      aReadsBThread <- Inbox.detail(xa, tobyA, bThread)
    } yield expect(aComments.exists(_.id == aCid)) and expect(!aComments.exists(_.id == bCid)) and
      expect(bComments.exists(_.id == bCid)) and expect(!bComments.exists(_.id == aCid)) and
      expect(aInboxes.nonEmpty) and expect(!aInboxes.exists(_.id == bInbox)) and
      expect(aSyncsBInbox.left.exists(_._1.code == 404)) and
      expect(aReadsBThread.left.exists(_._1.code == 404))
  }

  test("9. documents: list/detail/delete and SHA-256 deduplication are strictly per-tenant") { xa =>
    val sha = s"sha-${UUID.randomUUID()}"
    for {
      pB <- newPrincipal(xa, "docB")
      aDoc <- DocumentRepo
        .insert(
          UUID.randomUUID(),
          tobyA.userId,
          Tenant.DefaultId,
          "A.pdf",
          "receipt",
          Some("application/pdf"),
          Some(1L),
          s"k/a-${UUID.randomUUID()}",
          sha,
          "household",
          "manual",
          None
        )
        .transact(xa)
      bDoc <- DocumentRepo
        .insert(
          UUID.randomUUID(),
          pB.userId,
          pB.tenantId,
          "B.pdf",
          "receipt",
          Some("application/pdf"),
          Some(1L),
          s"k/b-${UUID.randomUUID()}",
          sha,
          "household",
          "manual",
          None
        )
        .transact(xa)
      aList <- DocumentRepo.list(Tenant.DefaultId, None, None).transact(xa)
      aSeesBDetail <- Documents.detail(xa, tobyA, bDoc.id)
      aDeletesBDoc <- Documents.softDelete(xa, tobyA, bDoc.id)
      aDedup <- DocumentRepo.findBySha256(sha, Tenant.DefaultId).transact(xa)
    } yield expect(aList.exists(_.id == aDoc.id)) and expect(!aList.exists(_.id == bDoc.id)) and
      expect(aSeesBDetail.left.exists(_._1.code == 404)) and
      expect(aDeletesBDoc.left.exists(_._1.code == 404)) and
      expect(aDedup.exists(_.id == aDoc.id))
  }

  test(
    "10. wealth, investments & general ledger: entities, custom securities, GL codes & balances are tenant-isolated"
  ) { xa =>
    for {
      pA <- newPrincipal(xa, "wltA")
      pB <- newPrincipal(xa, "wltB")

      // Wealth entities + net worth
      eA <- Wealth
        .createEntity(xa, pA, Wealth.CreateEntityReq("A Family Trust", "trust", Some("uk"), Some("GBP"), None))
        .map(_.toOption.get)
      eB <- Wealth
        .createEntity(xa, pB, Wealth.CreateEntityReq("B Holdings Ltd", "company", Some("sg"), Some("SGD"), None))
        .map(_.toOption.get)
      bCreatesAcctOnA <- Wealth.createAccount(
        xa,
        pB,
        Wealth.CreateAccountReq(eA.id, "1010", "Cash", "asset", Some("GBP"), None)
      )
      aEntities <- Wealth.entities(xa, pA).map(_.toOption.get)
      bEntities <- Wealth.entities(xa, pB).map(_.toOption.get)

      // Investments: custom ticker created in Tenant A is invisible & 404 in Tenant B
      secA <- Investments
        .createSecurity(
          xa,
          pA,
          Investments.CreateSecurityReq(
            s"PRV-${UUID.randomUUID().toString.take(4)}",
            "Private SPV",
            Some("GBP"),
            Some("private_equity")
          )
        )
        .map(_.toOption.get)
      bSecs <- Investments.securities(xa, pB).map(_.toOption.get)
      bBuysASec <- Investments.buy(xa, pB, Investments.BuyReq(eB.id, secA.id, 10.0, 50000L, None))

      // General Ledger (`gl_accounts` + `ledger_accounts`): same account code "1100" allowed in both tenants; balances isolated
      glA1 <- Ledger.createAccount(xa, pA, Ledger.AccountReq("1100", "A Cash", "asset", "GBP")).map(_.toOption.get)
      glA2 <- Ledger.createAccount(xa, pA, Ledger.AccountReq("3100", "A Equity", "equity", "GBP")).map(_.toOption.get)
      glB1 <- Ledger.createAccount(xa, pB, Ledger.AccountReq("1100", "B Cash", "asset", "GBP")).map(_.toOption.get)
      _ <- Ledger
        .post(
          xa,
          pA,
          Ledger.PostReq(
            "journal",
            Some("Opening"),
            None,
            List(Ledger.SplitIn(glA1.id, 75000L, None), Ledger.SplitIn(glA2.id, -75000L, None))
          )
        )
        .map(_.toOption.get)
      bReadsABal <- Ledger.balance(xa, pB, glA1.id)
      bPostsToA <- Ledger.post(
        xa,
        pB,
        Ledger.PostReq(
          "journal",
          None,
          None,
          List(Ledger.SplitIn(glA1.id, 100L, None), Ledger.SplitIn(glB1.id, -100L, None))
        )
      )

      // Double-entry sub-ledger (`ledger_accounts` + `ledger_posting_groups` + `ledger_postings`)
      laId <- LedgerRepo.createAccount("1000-CASH", "Cash", "asset", "GBP", pA.tenantId).transact(xa)
      laEq <- LedgerRepo.createAccount("3000-EQ", "Equity", "equity", "GBP", pA.tenantId).transact(xa)
      lbId <- LedgerRepo.createAccount("1000-CASH", "Cash", "asset", "GBP", pB.tenantId).transact(xa)
      _ <- LedgerRepo
        .postGroup("journal", List(LedgerService.Entry(laId, laEq, 5000L)), "GBP", pA.tenantId)
        .transact(xa)
      aSubBal <- LedgerRepo.balanceOf(laId, pA.tenantId).transact(xa)
      bReadsASubBal <- LedgerRepo.balanceOf(laId, pB.tenantId).transact(xa)
    } yield expect(bCreatesAcctOnA.left.exists(_._1.code == 404)) and
      expect(aEntities.map(_.id) == List(eA.id)) and
      expect(bEntities.map(_.id) == List(eB.id)) and
      expect(!bSecs.exists(_.id == secA.id)) and
      expect(bBuysASec.left.exists(_._1.code == 404)) and
      expect(glA1.id != glB1.id) and
      expect(bReadsABal.left.exists(_._1.code == 404)) and
      expect(bPostsToA.left.exists(_._1.code == 404)) and
      expect(laId != lbId) and
      expect.eql(5000L, aSubBal) and
      expect.eql(0L, bReadsASubBal)
  }

  test("11. people, vendors & brands: rosters, vendor directories, and brand hot-cache usage are isolated") { xa =>
    for {
      pA <- newPrincipal(xa, "pvbA")
      pB <- newPrincipal(xa, "pvbB")
      bPerson <- PeopleRepo
        .insert(
          pB.userId,
          pB.tenantId,
          None,
          "B Housekeeper",
          Some("Housekeeper"),
          Some("sg"),
          None,
          Some(LocalDate.now().plusDays(10)),
          None
        )
        .transact(xa)
      bVendor <- VendorRepo
        .insert(pB.userId, pB.tenantId, "B Plumbing", "business", None, None, None, None)
        .transact(xa)
      aRoster <- People.list(xa, pA).map(_.toOption.get)
      aExpiring <- People.expiring(xa, pA, 30).map(_.toOption.get)
      aSeesBPerson <- People.detail(xa, pA, bPerson.id)
      aVendors <- Vendors.list(xa, pA).map(_.toOption.get)
      aSeesBVendor <- Vendors.detail(xa, pA, bVendor.id)

      // Brand usage count in Tenant B never affects Tenant A's `brand_usage` table
      brandName = s"Atelier-${UUID.randomUUID().toString.take(6)}"
      recorded <- Brands.record(xa, pB, Brands.RecordReq(brandName, "watches")).map(_.toOption.get)
      aUsageCount <-
        sql"select count(*) from brand_usage where brand_id = ${recorded.id} and tenant_id = ${pA.tenantId}"
          .query[Long]
          .unique
          .transact(xa)
      bUsageCount <-
        sql"select count(*) from brand_usage where brand_id = ${recorded.id} and tenant_id = ${pB.tenantId}"
          .query[Long]
          .unique
          .transact(xa)
    } yield expect(aRoster.isEmpty) and
      expect(!aExpiring.exists(_.id == bPerson.id)) and
      expect(aSeesBPerson.left.exists(_._1.code == 404)) and
      expect(aVendors.isEmpty) and
      expect(aSeesBVendor.left.exists(_._1.code == 404)) and
      expect.eql(0L, aUsageCount) and
      expect.eql(1L, bUsageCount)
  }

  test("12. products, shopping lists & maintenance: stock/reorder, list items, and service plans are isolated") { xa =>
    for {
      pA <- newPrincipal(xa, "plmA")
      pB <- newPrincipal(xa, "plmB")

      // Products + reorder
      prodA <- Products
        .create(xa, pA, Products.CreateReq("San Pellegrino", Some("750ml glass"), Some("case")))
        .map(_.toOption.get)
      _ <- Products.setStock(xa, pA, prodA.id, "out").map(_.toOption.get)
      bSetsAStock <- Products.setStock(xa, pB, prodA.id, "in_stock")
      aReorder <- Products.reorder(xa, pA).map(_.toOption.get)
      bReorder <- Products.reorder(xa, pB).map(_.toOption.get)

      // Shopping lists
      listA <- Lists.createList(xa, pA, Lists.CreateListReq("A Groceries", None, None)).map(_.toOption.get)
      listB <- Lists.createList(xa, pB, Lists.CreateListReq("B Groceries", None, None)).map(_.toOption.get)
      aLists <- Lists.lists(xa, pA).map(_.toOption.get)
      bReadsAItems <- Lists.items(xa, pB, listA.id)
      bAddsItemToA <- Lists.addItem(xa, pB, listA.id, Lists.AddItemReq("Intruder caviar", Some(1), Some(false), None))

      // Maintenance plans
      planA <- Maintenance
        .create(
          xa,
          pA,
          Maintenance.CreateReq("Boiler service", None, Some("Pimlico"), "annual", LocalDate.now().plusDays(3), Some(7))
        )
        .map(_.toOption.get)
      bPlans <- Maintenance.list(xa, pB).map(_.toOption.get)
      bCompletesAPlan <- Maintenance.complete(xa, pB, planA.id, Maintenance.CompleteReq(None, Some(15000L)))
      bSpawnsFromAPlan <- Maintenance.spawnTask(xa, pB, planA.id)
    } yield expect(bSetsAStock.left.exists(_._1.code == 404)) and
      expect(aReorder.map(_.id) == List(prodA.id)) and
      expect(bReorder.isEmpty) and
      expect(aLists.map(_.id) == List(listA.id)) and
      expect(!aLists.exists(_.id == listB.id)) and
      expect(bReadsAItems.left.exists(_._1.code == 404)) and
      expect(bAddsItemToA.left.exists(_._1.code == 404)) and
      expect(bPlans.isEmpty) and
      expect(bCompletesAPlan.left.exists(_._1.code == 404)) and
      expect(bSpawnsFromAPlan.left.exists(_._1.code == 404))
  }

  test("13. extensibility & category templates: tags, taxonomies, custom fields & template overrides are isolated") {
    xa =>
      val verticalKey = s"bespoke_vert_${UUID.randomUUID().toString.take(6)}"
      for {
        pA <- newPrincipal(xa, "extA")
        pB <- newPrincipal(xa, "extB")

        // Tags
        tagA <- Extensibility.createTag(xa, pA, Extensibility.CreateTagReq("museum-loan")).map(_.toOption.get)
        bTags <- Extensibility.tags(xa, pB).map(_.toOption.get)
        bReadsATagEntities <- Extensibility.entitiesWithTag(xa, pB, tagA.id)
        bLinksATag <- Extensibility.tagEntity(xa, pB, Extensibility.TagLinkReq(tagA.id, "asset", UUID.randomUUID()))

        // Taxonomies
        taxA <- Extensibility
          .createTaxonomy(xa, pA, Extensibility.CreateTaxonomyReq("Wine Regions", "asset"))
          .map(_.toOption.get)
        nodeA <- Extensibility.addNode(xa, pA, taxA.id, Extensibility.NodeReq(None, "Burgundy")).map(_.toOption.get)
        bReadsANodes <- Extensibility.nodes(xa, pB, taxA.id)
        bLinksANode <- Extensibility.linkTaxonomy(
          xa,
          pB,
          Extensibility.TaxonomyLinkReq(nodeA.id, "asset", UUID.randomUUID())
        )

        // Custom fields: same (entityType, key) allowed independently in both tenants; cross-tenant delete 404
        cfA <- Extensibility
          .createField(
            xa,
            pA,
            Extensibility.CreateFieldReq("asset", "provenance_code", "Provenance Code", "text", None, Some(true))
          )
          .map(_.toOption.get)
        cfB <- Extensibility
          .createField(
            xa,
            pB,
            Extensibility.CreateFieldReq("asset", "provenance_code", "Provenance Code", "text", None, Some(false))
          )
          .map(_.toOption.get)
        bDeletesACf <- Extensibility.deleteField(xa, pB, cfA.id)

        // Category templates: Tenant A's custom schema never overrides Tenant B's view
        _ <- Templates
          .create(
            xa,
            pA,
            Templates
              .CreateReq(verticalKey, Some("A Custom"), List(Templates.FieldView("calibre", "text", required = true)))
          )
          .map(_.toOption.get)
        aSchema <- Templates.schema(xa, pA, verticalKey).map(_.toOption.get)
        bSchema <- Templates.schema(xa, pB, verticalKey).map(_.toOption.get)
      } yield expect(!bTags.exists(_.id == tagA.id)) and
        expect(bReadsATagEntities.left.exists(_._1.code == 404)) and
        expect(bLinksATag.left.exists(_._1.code == 404)) and
        expect(bReadsANodes.left.exists(_._1.code == 404)) and
        expect(bLinksANode.left.exists(_._1.code == 404)) and
        expect(cfA.id != cfB.id) and
        expect(bDeletesACf.left.exists(_._1.code == 404)) and
        expect.eql(1, aSchema.size) and
        expect(bSchema.isEmpty)
  }

  test("14. data quality: completeness, registryHealth aggregate, scan job, and flag resolution are tenant-isolated") {
    xa =>
      for {
        pA <- newPrincipal(xa, "dqA")
        pB <- newPrincipal(xa, "dqB")
        catA <- AssetRepo.createCategory("DQ-A", None, pA.tenantId).transact(xa)
        // Bare asset in A (missing photo, location, valuation -> raises quality flags on scan)
        aAsset <- Assets.create(xa, pA, req("Incomplete Amphora", catA)).map(_.toOption.get)

        bChecksACompleteness <- DataQuality.completeness(xa, pB, aAsset.id)
        aHealth <- DataQuality.registryHealth(xa, pA).map(_.toOption.get)
        bHealth <- DataQuality.registryHealth(xa, pB).map(_.toOption.get)

        scanA <- DataQuality.scan(xa, pA).map(_.toOption.get)
        aFlags <- DataQuality.stream(xa, pA).map(_.toOption.get)
        bFlags <- DataQuality.stream(xa, pB).map(_.toOption.get)
        bResolvesAFlag <- DataQuality.resolve(xa, pB, aFlags.head.id, "resolved")
      } yield expect(bChecksACompleteness.left.exists(_._1.code == 404)) and
        expect.eql(1L, aHealth.total) and
        expect.eql(0L, bHealth.total) and
        expect(scanA.flagsRaised > 0) and
        expect(aFlags.nonEmpty) and
        expect(bFlags.isEmpty) and
        expect(bResolvesAFlag.left.exists(_._1.code == 404))
  }

  test("15. search & NL/RAG index: FTS, IndexReconcile job, EntityDocRepo, and NlQuery never leak across tenants") {
    xa =>
      val uniqueToken = s"TourbillonX${UUID.randomUUID().toString.filter(_.isLetterOrDigit).take(8)}"
      for {
        pA <- newPrincipal(xa, "nlA")
        pB <- newPrincipal(xa, "nlB")
        catA <- AssetRepo.createCategory("Horology", None, pA.tenantId).transact(xa)
        aAsset <- Assets.create(xa, pA, req(s"Breguet $uniqueToken", catA, Some(18000000L))).map(_.toOption.get)

        // Full-text search index
        _ <- SearchRepo.index("asset", aAsset.id, s"Breguet $uniqueToken", Some("Geneva"), pA.tenantId).transact(xa)
        aSearch <- Search.search(xa, pA, uniqueToken).map(_.toOption.get)
        bSearch <- Search.search(xa, pB, uniqueToken).map(_.toOption.get)

        // Reconcile RAG entity_documents across all tenants and verify real tenant_id is preserved
        _ <- IndexReconcile.run(xa)
        docTenant <-
          sql"select tenant_id from entity_documents where entity_type = 'asset' and entity_id = ${aAsset.id}"
            .query[UUID]
            .unique
            .transact(xa)
        aRag <- EntityDocRepo.search(uniqueToken, 5, pA.tenantId).transact(xa)
        bRag <- EntityDocRepo.search(uniqueToken, 5, pB.tenantId).transact(xa)

        // NL Query: count + RAG fallback
        aCount <- NlQuery.query(xa, pA, "how many assets").map(_.toOption.get)
        bCount <- NlQuery.query(xa, pB, "how many assets").map(_.toOption.get)
        aRagNl <- NlQuery.query(xa, pA, uniqueToken)
        bRagNl <- NlQuery.query(xa, pB, uniqueToken)
      } yield expect.eql(1, aSearch.hits.size) and
        expect(bSearch.hits.isEmpty) and
        expect.eql(pA.tenantId, docTenant) and
        expect.eql(1, aRag.size) and
        expect(bRag.isEmpty) and
        expect.eql(Some(1L), aCount.count) and
        expect.eql(Some(0L), bCount.count) and
        expect(aRagNl.exists(r => !r.abstained && r.answer.contains(uniqueToken))) and
        expect(bRagNl.exists(r => r.abstained && r.citations.isEmpty && !r.answer.contains(uniqueToken)))
  }

  test("16. audit, notifications/devices, outbox/realtime & RBAC: zero cross-tenant visibility or mutation") { xa =>
    for {
      pA <- newPrincipal(xa, "secA")
      pB <- newPrincipal(xa, "secB")

      // Trigger audited mutations + subscriptions + devices in Tenant A
      subA <- Notifications.createSub(xa, pA, Notifications.CreateSubReq("task.*", List("in_app"))).map(_.toOption.get)
      _ <- Notifications
        .registerDevice(xa, pA, Notifications.DeviceReq("apns", s"tok-${pA.tenantId}"))
        .map(_.toOption.get)
      bDeletesASub <- Notifications.deleteSub(xa, pB, subA.id)
      bDevices <- DeviceRepo.forUser(pA.userId, pB.tenantId).transact(xa)

      // Audit log isolation (list, distinctActions, activity)
      aAudit <- Audit.list(xa, pA, Some(50), None, None, None, None).map(_.toOption.get)
      bAudit <- Audit.list(xa, pB, Some(50), None, None, None, None).map(_.toOption.get)
      bActivityOnASub <- Audit.activity(xa, pB, "asset", subA.id).map(_.toOption.get)

      // Event outbox + RealtimeFilter tenant gate
      evtId <- EventRepo
        .emit(
          Envelope(
            "asset.created",
            Actor.user(pA.userId),
            Subject("asset", UUID.randomUUID()),
            pA.userId,
            None,
            Json.obj("secret" -> "A-only".asJson),
            tenantId = pA.tenantId
          )
        )
        .transact(xa)
      aOutboxRows <- EventRepo.rowsSince(0L, 500, pA.tenantId).transact(xa)
      bOutboxRows <- EventRepo.rowsSince(0L, 500, pB.tenantId).transact(xa)
      rtEvent = RtEvent.fromRow(aOutboxRows.find(_.id == evtId).get)
      authzA <- Authz.forUser(pA.userId, pA.role, pA.tenantId).transact(xa)
      authzB <- Authz.forUser(pB.userId, pB.role, pB.tenantId).transact(xa)
      visibleToA <- RealtimeFilter.visible(rtEvent, pA, authzA, None, xa)
      visibleToB <- RealtimeFilter.visible(rtEvent, pB, authzB, None, xa)

      // RBAC custom roles, permission sets & teams isolation
      roleName = s"curator_${UUID.randomUUID().toString.take(6)}"
      _ <- Roles.createRole(xa, pA, Roles.CreateRoleReq(roleName, Some("A art curator"))).map(_.toOption.get)
      bRoles <- Roles.listRoles(xa, pB).map(_.toOption.get)
      bDeletesARole <- Roles.deleteRole(xa, pB, roleName)
      bDeletesSystemRole <- Roles.deleteRole(xa, pB, "staff")

      setA <- RbacAdmin.createSet(xa, pA, RbacAdmin.SetReq("A Custom Set", None)).map(_.toOption.get)
      teamA <- RbacAdmin.createTeam(xa, pA, RbacAdmin.TeamReq("A Security Team", None, None)).map(_.toOption.get)
      bSets <- RbacAdmin.listSets(xa, pB).map(_.toOption.get)
      bTeams <- RbacAdmin.listTeams(xa, pB).map(_.toOption.get)
      bUpdatesASet <- RbacAdmin.updateSet(xa, pB, setA.id, RbacAdmin.SetReq("Hijack", None))
      bDeletesATeam <- RbacAdmin.deleteTeam(xa, pB, teamA.id)
      bAddsAUserToTeam <- RbacAdmin.addUserRole(xa, pB, pA.userId, RbacAdmin.RoleNameReq("staff"))
    } yield expect(bDeletesASub.left.exists(_._1.code == 404)) and
      expect(bDevices.isEmpty) and
      expect(aAudit.nonEmpty) and
      expect(!bAudit.exists(e => aAudit.map(_.id).contains(e.id))) and
      expect(bActivityOnASub.isEmpty) and
      expect(visibleToA) and
      expect(!visibleToB) and
      expect(!bRoles.exists(_.name == roleName)) and
      expect(bDeletesARole.left.exists(_._1.code == 404)) and
      expect(bDeletesSystemRole.left.exists(_._1.code == 409)) and
      expect(!bSets.exists(_.id == setA.id)) and
      expect(!bTeams.exists(_.id == teamA.id)) and
      expect(bUpdatesASet.left.exists(_._1.code == 404)) and
      expect(bDeletesATeam.left.exists(_._1.code == 404)) and
      expect(bAddsAUserToTeam.left.exists(_._1.code == 404))
  }
}
