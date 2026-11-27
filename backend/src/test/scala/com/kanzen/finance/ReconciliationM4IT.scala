package com.kanzen.finance

import cats.effect.IO
import com.kanzen.api.{Expenses, Reconciliation}
import com.kanzen.auth.Principal
import com.kanzen.bank.{BankRepo, TxIn}
import com.kanzen.db.TestDb
import com.kanzen.fx.FxRepo
import com.kanzen.receipt.{ReceiptRepo => CoreReceiptRepo}
import com.kanzen.tenant.TenantRepo
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.time.LocalDate
import java.util.UUID

/** Issue #19 integration tests — splits & safe recombination, explicit refund/reversal links, cross-account internal
  * transfers (same & cross-currency with zero double-counting in cashflow & budget actuals), partial & many-to-one
  * matches, and strictly tenant-isolated explainable categorization learning.
  */
object ReconciliationM4IT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private def createTenantPrincipals(xa: Transactor[IO], prefix: String): IO[(UUID, Principal, Principal)] = {
    val slug = s"$prefix-${UUID.randomUUID().toString.take(8)}"
    (for {
      tid <- TenantRepo.create(slug, s"Estate $slug")
      mgrId <-
        sql"""insert into users (display_name, email, role, status, tenant_id)
              values ('Manager', ${s"mgr@$slug.test"}, 'manager', 'active', $tid)
              returning id""".query[UUID].unique
      staffId <-
        sql"""insert into users (display_name, email, role, status, tenant_id)
              values ('Staff', ${s"staff@$slug.test"}, 'staff', 'active', $tid)
              returning id""".query[UUID].unique
    } yield (
      tid,
      Principal(mgrId, s"sub-m-$slug", s"mgr@$slug.test", "manager", None, tid),
      Principal(staffId, s"sub-s-$slug", s"staff@$slug.test", "staff", None, tid)
    )).transact(xa)
  }

  test("#19 AC1 — split conservation invariant is enforced, audited, and safely recombined") { xa =>
    for {
      ctx <- createTenantPrincipals(xa, "recon-split")
      (tid, mgr, staff) = ctx
      acct <- BankRepo.createAccount("Coutts Current", "GBP", Some("current"), tid).transact(xa)
      _ <- BankRepo
        .ingest(acct.id, List(TxIn("sp-1", LocalDate.of(2026, 11, 20), 12000L, "GBP", "debit", "Fortnum & Mason")), tid)
        .transact(xa)
      tx <- BankRepo.list(acct.id, tid).transact(xa).map(_.head)

      staffDenied <- Reconciliation.splitTransaction(
        xa,
        staff,
        tx.id,
        Reconciliation.SplitReq(List(SplitLineIn(6000L), SplitLineIn(6000L)))
      )

      badSum <- Reconciliation.splitTransaction(
        xa,
        mgr,
        tx.id,
        Reconciliation.SplitReq(List(SplitLineIn(7000L), SplitLineIn(4000L)))
      )

      goodSplit <- Reconciliation
        .splitTransaction(
          xa,
          mgr,
          tx.id,
          Reconciliation.SplitReq(
            List(
              SplitLineIn(7500L, categoryLabel = Some("Groceries"), description = Some("Hamper food")),
              SplitLineIn(4500L, categoryLabel = Some("Gifts"), description = Some("Wine gift"))
            )
          )
        )
        .map(_.toOption.get)

      overviewAfterSplit <- Reconciliation.accountOverview(xa, mgr, acct.id).map(_.toOption.get)

      recombined <- Reconciliation.recombineTransaction(xa, mgr, tx.id).map(_.toOption.get)
      splitsAfterRecombine <- ReconciliationRepo.listSplits(tx.id, tid).transact(xa)
      auditActions <-
        sql"""select action, outcome from audit_log_entries
              where tenant_id = $tid and target_id = ${tx.id}
              order by at asc"""
          .query[(String, String)]
          .to[List]
          .transact(xa)
    } yield expect(staffDenied.left.exists(_._1.code == 403)) and
      expect(badSum.left.exists(_._1.code == 400)) and
      expect(goodSplit.splits.size == 2) and
      expect(goodSplit.splits.map(_.amountMinor).sum == 12000L) and
      expect(overviewAfterSplit.transactions.exists(t => t.id == tx.id && t.classification == "split")) and
      expect(recombined.classification == "standard") and
      expect(recombined.reconciliationState == "unmatched") and
      expect(splitsAfterRecombine.isEmpty) and
      expect(auditActions.contains(("reconciliation.split", "denied"))) and
      expect(auditActions.contains(("reconciliation.split", "allow"))) and
      expect(auditActions.contains(("reconciliation.recombine", "allow")))
  }

  test(
    "#19 AC2/AC3 — refund links offset spend & budget actuals, and internal transfers (incl. cross-currency) never double-count"
  ) { xa =>
    val today = LocalDate.now()
    for {
      ctx <- createTenantPrincipals(xa, "recon-xfer-ref")
      (tid, mgr, _) = ctx
      acctGbpA <- BankRepo.createAccount("Coutts GBP", "GBP", Some("current"), tid).transact(xa)
      acctGbpB <- BankRepo.createAccount("Barclays Reserve GBP", "GBP", Some("savings"), tid).transact(xa)
      acctSgd <- BankRepo.createAccount("DBS Private SGD", "SGD", Some("current"), tid).transact(xa)

      _ <- FxRepo.addRate("SGD", "GBP", 0.5882, today, "ecb").transact(xa)

      _ <- BankRepo
        .ingest(
          acctGbpA.id,
          List(
            TxIn("inc-1", today, 500000L, "GBP", "credit", "Consulting dividend"),
            TxIn("spend-1", today.minusDays(2), 40000L, "GBP", "debit", "Selfridges Home"),
            TxIn("ref-1", today, 10000L, "GBP", "credit", "Selfridges Home Refund"),
            TxIn("xfer-gbp-out", today, 100000L, "GBP", "debit", "Transfer to Barclays Reserve"),
            TxIn("xfer-fx-out", today, 50000L, "GBP", "debit", "FX Transfer to DBS SGD")
          ),
          tid
        )
        .transact(xa)
      _ <- BankRepo
        .ingest(
          acctGbpB.id,
          List(TxIn("xfer-gbp-in", today, 100000L, "GBP", "credit", "Transfer from Coutts")),
          tid
        )
        .transact(xa)
      _ <- BankRepo
        .ingest(
          acctSgd.id,
          List(TxIn("xfer-fx-in", today, 85000L, "SGD", "credit", "FX Transfer from Coutts GBP")),
          tid
        )
        .transact(xa)

      txsA <- BankRepo.list(acctGbpA.id, tid).transact(xa)
      txsB <- BankRepo.list(acctGbpB.id, tid).transact(xa)
      txsSgd <- BankRepo.list(acctSgd.id, tid).transact(xa)

      spendTx = txsA.find(_.providerTxId.contains("spend-1")).get
      refundTx = txsA.find(_.providerTxId.contains("ref-1")).get
      xferOutGbp = txsA.find(_.providerTxId.contains("xfer-gbp-out")).get
      xferInGbp = txsB.find(_.providerTxId.contains("xfer-gbp-in")).get
      xferOutFx = txsA.find(_.providerTxId.contains("xfer-fx-out")).get
      xferInFx = txsSgd.find(_.providerTxId.contains("xfer-fx-in")).get

      // Submit an approved £400 expense and monthly £2,000 budget in this tenant
      exp <- Expenses
        .submit(
          xa,
          mgr,
          Expenses.SubmitReq(Some("Selfridges Home"), Some("Linen"), 40000L, "GBP", None, None, None, None, None)
        )
        .map(_.toOption.get)
      budget <- Expenses
        .createBudget(xa, mgr, Expenses.CreateBudgetReq(None, None, "monthly", 200000L, "GBP"))
        .map(_.toOption.get)
      budgetBeforeRefund <- Expenses.listBudgets(xa, mgr).map(_.toOption.get.find(_.id == budget.id).get)

      // Check suggestions surface both transfer & refund explanations
      sugsBefore <- Reconciliation.suggestions(xa, mgr, acctGbpA.id).map(_.toOption.get)
      xferSug = sugsBefore.find(_.txn.id == xferOutGbp.id).get
      refSug = sugsBefore.find(_.txn.id == refundTx.id).get

      // Link GBP transfer, cross-currency FX transfer, and refund (against both spendTx and approved expense)
      gbpLink <- Reconciliation
        .createTransferLink(xa, mgr, Reconciliation.TransferLinkReq(xferOutGbp.id, xferInGbp.id, Some("Sweep")))
        .map(_.toOption.get)
      fxLink <- Reconciliation
        .createTransferLink(xa, mgr, Reconciliation.TransferLinkReq(xferOutFx.id, xferInFx.id, Some("GBP->SGD")))
        .map(_.toOption.get)
      refundLink <- Reconciliation
        .createRefundLink(
          xa,
          mgr,
          Reconciliation.RefundLinkReq(
            refundTxId = refundTx.id,
            counterpartyTxId = Some(spendTx.id),
            expenseId = Some(exp.id),
            amountMinor = Some(10000L),
            notes = Some("Returned cushion")
          )
        )
        .map(_.toOption.get)

      rollups <- Reconciliation.rollup(xa, mgr, None).map(_.toOption.get)
      gbpRollup = rollups.find(_.currency == "GBP").get
      sgdRollup = rollups.find(_.currency == "SGD").get
      budgetAfterRefund <- Expenses.listBudgets(xa, mgr).map(_.toOption.get.find(_.id == budget.id).get)
    } yield expect(xferSug.transferCandidates.exists(_.explanation.contains("Internal transfer"))) and
      expect(refSug.refundCandidates.exists(_.explanation.contains("Refund / reversal"))) and
      expect(gbpLink.impliedFxRate.contains(1.0)) and
      expect(fxLink.impliedFxRate.exists(r => math.abs(r - 1.70) < 0.01)) and
      expect(fxLink.observedFxRate.isDefined) and
      expect(refundLink.linkKind == "refund_reversal") and
      // GBP cashflow: +500000 dividend ONLY in netIncome; transfers (100000 + 50000) excluded; spend = 40000 - 10000 = 30000!
      expect.eql(500000L, gbpRollup.netIncomeMinor) and
      expect.eql(30000L, gbpRollup.netSpendMinor) and
      expect.eql(150000L, gbpRollup.internalTransferOutMinor) and
      expect.eql(10000L, gbpRollup.refundOffsetMinor) and
      // SGD cashflow: +85000 is an internal transfer inflow so netIncome == 0!
      expect.eql(0L, sgdRollup.netIncomeMinor) and
      expect.eql(85000L, sgdRollup.internalTransferInMinor) and
      // Budget actuals: £400 approved expense reduced to £300 net after £100 refund!
      expect.eql(40000L, budgetBeforeRefund.actualMinor) and
      expect.eql(30000L, budgetAfterRefund.actualMinor)
  }

  test("#19 AC4 — partial instalments and many-to-one allocations track remaining_minor accurately") { xa =>
    val today = LocalDate.now()
    for {
      ctx <- createTenantPrincipals(xa, "recon-partial")
      (tid, mgr, _) = ctx
      acct <- BankRepo.createAccount("Coutts Ops", "GBP", Some("current"), tid).transact(xa)
      _ <- BankRepo
        .ingest(
          acct.id,
          List(
            TxIn("inst-1", today.minusDays(5), 40000L, "GBP", "debit", "Contractor Deposit 40%"),
            TxIn("inst-2", today, 60000L, "GBP", "debit", "Contractor Balance 60%"),
            TxIn("combo-1", today, 30000L, "GBP", "debit", "Combined Supplier Settlement")
          ),
          tid
        )
        .transact(xa)
      txs <- BankRepo.list(acct.id, tid).transact(xa)
      inst1 = txs.find(_.providerTxId.contains("inst-1")).get
      inst2 = txs.find(_.providerTxId.contains("inst-2")).get
      combo = txs.find(_.providerTxId.contains("combo-1")).get

      bigExp <- ExpenseRepo.create(Some("Bespoke Joinery"), 100000L, "GBP", Some(mgr.userId), tid).transact(xa)
      rec1 <- CoreReceiptRepo
        .create(mgr.userId, "receipt", Some("Supplier A"), Some(18000L), Some("GBP"), tid)
        .transact(xa)
      rec2 <- CoreReceiptRepo
        .create(mgr.userId, "receipt", Some("Supplier B"), Some(12000L), Some("GBP"), tid)
        .transact(xa)

      // Partial instalment 1 (£400 of £1,000) -> expense becomes partially_reconciled
      part1 <- Reconciliation
        .allocateMatch(
          xa,
          mgr,
          Reconciliation.AllocateReq(
            inst1.id,
            List(AllocationTargetIn("expense", bigExp.id, 40000L)),
            Some("40% deposit")
          )
        )
        .map(_.toOption.get)

      // Over-allocation attempt (£700 when only £600 remains on bigExp) -> 409 conflict
      overAttempt <- Reconciliation.allocateMatch(
        xa,
        mgr,
        Reconciliation.AllocateReq(inst2.id, List(AllocationTargetIn("expense", bigExp.id, 70000L)))
      )

      // Partial instalment 2 (£600 of £1,000) -> expense transitions to reconciled!
      part2 <- Reconciliation
        .allocateMatch(
          xa,
          mgr,
          Reconciliation.AllocateReq(
            inst2.id,
            List(AllocationTargetIn("expense", bigExp.id, 60000L)),
            Some("60% balance")
          )
        )
        .map(_.toOption.get)

      // Many-to-one: single £300 bank debit matched across Receipt 1 (£180) + Receipt 2 (£120)
      many <- Reconciliation
        .allocateMatch(
          xa,
          mgr,
          Reconciliation.AllocateReq(
            combo.id,
            List(
              AllocationTargetIn("receipt", rec1.id, 18000L),
              AllocationTargetIn("receipt", rec2.id, 12000L)
            )
          )
        )
        .map(_.toOption.get)
    } yield expect.eql("partial", part1.matchKind) and
      expect.eql("reconciled", part1.txnState) and
      expect.eql("partially_reconciled", part1.targets.head.reconciliationState) and
      expect.eql(60000L, part1.targets.head.remainingMinor) and
      expect(overAttempt.left.exists(_._1.code == 409)) and
      expect.eql("reconciled", part2.targets.head.reconciliationState) and
      expect.eql(0L, part2.targets.head.remainingMinor) and
      expect.eql("many_to_one", many.matchKind) and
      expect.eql("reconciled", many.txnState) and
      expect(many.targets.forall(_.reconciliationState == "reconciled"))
  }

  test("#19 AC5/AC6 — explainable categorization learning & corrections are audited and NEVER leak across tenants") {
    xa =>
      val today = LocalDate.now()
      for {
        ctxA <- createTenantPrincipals(xa, "learn-tenant-a")
        ctxB <- createTenantPrincipals(xa, "learn-tenant-b")
        (tidA, mgrA, _) = ctxA
        (tidB, mgrB, _) = ctxB

        acctA <- BankRepo.createAccount("Tenant A Coutts", "GBP", Some("current"), tidA).transact(xa)
        acctB <- BankRepo.createAccount("Tenant B Coutts", "GBP", Some("current"), tidB).transact(xa)

        _ <- BankRepo
          .ingest(
            acctA.id,
            List(
              TxIn("w-a-1", today.minusDays(3), 5400L, "GBP", "debit", "WAITROSE CANARY WHARF"),
              TxIn("w-a-2", today.minusDays(2), 6200L, "GBP", "debit", "WAITROSE KNIGHTSBRIDGE"),
              TxIn("w-a-3", today, 4800L, "GBP", "debit", "WAITROSE BELGRAVIA"),
              TxIn("h-a-1", today, 19500L, "GBP", "debit", "HARRODS LONDON")
            ),
            tidA
          )
          .transact(xa)

        _ <- BankRepo
          .ingest(
            acctB.id,
            List(TxIn("w-b-1", today, 5400L, "GBP", "debit", "WAITROSE CANARY WHARF")),
            tidB
          )
          .transact(xa)

        txsA <- BankRepo.list(acctA.id, tidA).transact(xa)
        txsB <- BankRepo.list(acctB.id, tidB).transact(xa)
        wa1 = txsA.find(_.providerTxId.contains("w-a-1")).get
        wa2 = txsA.find(_.providerTxId.contains("w-a-2")).get
        wa3 = txsA.find(_.providerTxId.contains("w-a-3")).get
        ha1 = txsA.find(_.providerTxId.contains("h-a-1")).get
        wb1 = txsB.head

        // Tenant A confirms WAITROSE -> Groceries twice
        c1 <- Reconciliation
          .categorize(xa, mgrA, Reconciliation.CategorizeReq(wa1.id, "Groceries"))
          .map(_.toOption.get)
        c2 <- Reconciliation
          .categorize(xa, mgrA, Reconciliation.CategorizeReq(wa2.id, "Groceries"))
          .map(_.toOption.get)

        // Tenant A initially categorizes HARRODS -> Shopping, then corrects it to Gifts
        _ <- Reconciliation
          .categorize(xa, mgrA, Reconciliation.CategorizeReq(ha1.id, "Shopping"))
          .map(_.toOption.get)
        corrected <- Reconciliation
          .categorize(xa, mgrA, Reconciliation.CategorizeReq(ha1.id, "Gifts"))
          .map(_.toOption.get)

        // Tenant A gets an explainable suggestion on wa3 citing 2 prior confirmations
        sugsA <- Reconciliation.suggestions(xa, mgrA, acctA.id).map(_.toOption.get)
        wa3Sug = sugsA.find(_.txn.id == wa3.id).flatMap(_.categorySuggestion)

        // Tenant B gets ZERO learned suggestion from Tenant A's Waitrose rules!
        sugsB <- Reconciliation.suggestions(xa, mgrB, acctB.id).map(_.toOption.get)
        wb1Sug = sugsB.find(_.txn.id == wb1.id).flatMap(_.categorySuggestion)
        rulesB <- Reconciliation.listRules(xa, mgrB).map(_.toOption.get)

        // Cross-tenant categorize attempt returns 404
        crossAttempt <- Reconciliation.categorize(xa, mgrB, Reconciliation.CategorizeReq(wa3.id, "Hacked"))

        auditActionsA <-
          sql"""select action from audit_log_entries
                where tenant_id = $tidA and target_type = 'category_rule'"""
            .query[String]
            .to[List]
            .transact(xa)
      } yield expect(!c1.wasCorrection) and
        expect.eql(2, c2.rule.confirmationCount) and
        expect(corrected.wasCorrection) and
        expect.eql(Some("Shopping"), corrected.previousCategory) and
        expect.eql(1, corrected.rule.correctionCount) and
        expect(
          wa3Sug.exists(s =>
            s.categoryLabel == "Groceries" &&
              s.explanation.contains("Matched 2 prior confirmed categorizations") &&
              s.explanation.contains("in this workspace")
          )
        ) and
        expect(wb1Sug.isEmpty) and
        expect(rulesB.isEmpty) and
        expect(crossAttempt.left.exists(_._1.code == 404)) and
        expect(auditActionsA.contains("reconciliation.categorize_confirm")) and
        expect(auditActionsA.contains("reconciliation.categorize_correct"))
  }
}
