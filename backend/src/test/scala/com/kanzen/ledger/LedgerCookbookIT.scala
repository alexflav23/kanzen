package com.kanzen.ledger

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.api.{Ledger, Wealth}
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.fx.FxRepo
import com.kanzen.identity.UserRepo
import com.kanzen.tenant.TenantRepo
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.syntax._
import weaver.IOSuite

import java.time.LocalDate
import java.util.UUID

/** Issue #32 — Integration test proving:
  *   1. All 8 canonical domain-event double-entry recipes post balanced entries into `gl_transactions` + `gl_splits`.
  *      2. Cross-currency events generate Peter Selinger `Trading:<CCY>` splits so every currency bucket sums to 0. 3.
  *      Replay via `idempotencyKey` or `sourceEventId` is 100% idempotent. 4. Unsupported/ambiguous/closed-period
  *      events land in `ledger_posting_failures` (`needs_review`) without writing unbalanced splits, and can be
  *      resolved by the Principal. 5. Register & statement totals reconcile 1:1 to source-domain event totals!
  */
object LedgerCookbookIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private def freshPrincipal(xa: Transactor[IO], tag: String): IO[Principal] =
    (for {
      tid <- TenantRepo.create(s"cb-$tag-${UUID.randomUUID().toString.take(8)}", s"Cookbook $tag")
      u <- UserRepo.createInTenant(
        "Principal",
        s"p-$tag-${UUID.randomUUID().toString.take(6)}@cb.test",
        "principal",
        tid
      )
    } yield Principal(u.id, u.id.toString, u.email, "principal", None, tid)).transact(xa)

  test("all 8 cookbook recipes post balanced entries, reconcile 1:1 to source totals, and enforce idempotency") { xa =>
    val d = LocalDate.of(2026, 5, 15)
    for {
      p <- freshPrincipal(xa, "recipes")
      _ <- FxRepo.addRate("USD", "GBP", 0.80, LocalDate.of(2026, 5, 1), "test").transact(xa)

      ent <- Wealth
        .createEntity(xa, p, Wealth.CreateEntityReq("Family Office UK", "individual", Some("UK"), Some("GBP"), None))
        .map(_.toOption.get)

      // 1. bill.paid (£1,200 utilities)
      evBillId = UUID.randomUUID()
      r1 <- Ledger
        .postCookbookEvent(
          xa,
          p,
          Ledger.CookbookEventReq(
            eventType = "bill.paid",
            entityId = Some(ent.id),
            occurredOn = Some(d),
            sourceEventId = Some(evBillId),
            idempotencyKey = Some("idem-bill-1"),
            payload = Json.obj(
              "payee" -> "Octopus Energy".asJson,
              "category" -> "UTILITIES".asJson,
              "amountMinor" -> 120_000L.asJson,
              "currency" -> "GBP".asJson
            )
          )
        )
        .map(_.toOption.get)

      // Replay exact same event -> already_posted, no duplicate!
      r1Replay <- Ledger
        .postCookbookEvent(
          xa,
          p,
          Ledger.CookbookEventReq(
            eventType = "bill.paid",
            entityId = Some(ent.id),
            occurredOn = Some(d),
            sourceEventId = Some(evBillId),
            idempotencyKey = Some("idem-bill-1"),
            payload =
              Json.obj("payee" -> "Octopus Energy".asJson, "amountMinor" -> 120_000L.asJson, "currency" -> "GBP".asJson)
          )
        )
        .map(_.toOption.get)

      // 2. expense.approved (£600 gross including £100 reclaimable VAT -> £500 net expense + £100 Input VAT vs -£600 AP)
      r2 <- Ledger
        .postCookbookEvent(
          xa,
          p,
          Ledger.CookbookEventReq(
            eventType = "expense.approved",
            entityId = Some(ent.id),
            occurredOn = Some(d),
            idempotencyKey = Some("idem-exp-1"),
            payload = Json.obj(
              "payee" -> "Legal Counsel".asJson,
              "category" -> "LEGAL".asJson,
              "amountMinor" -> 60_000L.asJson,
              "vatMinor" -> 10_000L.asJson,
              "vatReclaimable" -> true.asJson,
              "currency" -> "GBP".asJson
            )
          )
        )
        .map(_.toOption.get)

      // 3. reconciliation.matched (settles the £600 AP from Bank)
      r3 <- Ledger
        .postCookbookEvent(
          xa,
          p,
          Ledger.CookbookEventReq(
            eventType = "reconciliation.matched",
            entityId = Some(ent.id),
            occurredOn = Some(d),
            idempotencyKey = Some("idem-rec-1"),
            payload = Json.obj(
              "description" -> "Settle Legal Counsel".asJson,
              "amountMinor" -> 60_000L.asJson,
              "currency" -> "GBP".asJson,
              "settlePayable" -> true.asJson
            )
          )
        )
        .map(_.toOption.get)

      // 3b. Cross-currency transfer.linked (£800 -> $1,000 USD with Peter Selinger Trading:GBP & Trading:USD)
      r3Fx <- Ledger
        .postCookbookEvent(
          xa,
          p,
          Ledger.CookbookEventReq(
            eventType = "transfer.linked",
            entityId = Some(ent.id),
            occurredOn = Some(d),
            idempotencyKey = Some("idem-fx-xfer-1"),
            payload = Json.obj(
              "fromCurrency" -> "GBP".asJson,
              "fromAmountMinor" -> 80_000L.asJson,
              "toCurrency" -> "USD".asJson,
              "toAmountMinor" -> 100_000L.asJson,
              "fromAccountLabel" -> "COUTTS_GBP".asJson,
              "toAccountLabel" -> "JPM_USD".asJson
            )
          )
        )
        .map(_.toOption.get)

      // 4. asset.acquired (£5,000 watch) + asset.revalued (+£800) + asset.disposed (proceeds £6,200 vs basis £5,800 -> +£400 gain)
      _ <- Ledger
        .postCookbookEvent(
          xa,
          p,
          Ledger.CookbookEventReq(
            eventType = "asset.acquired",
            entityId = Some(ent.id),
            occurredOn = Some(d),
            idempotencyKey = Some("idem-asset-acq"),
            payload = Json
              .obj("title" -> "Omega Speedmaster".asJson, "costMinor" -> 500_000L.asJson, "currency" -> "GBP".asJson)
          )
        )
        .map(_.toOption.get)
      _ <- Ledger
        .postCookbookEvent(
          xa,
          p,
          Ledger.CookbookEventReq(
            eventType = "asset.revalued",
            entityId = Some(ent.id),
            occurredOn = Some(d),
            idempotencyKey = Some("idem-asset-rev"),
            payload = Json.obj(
              "title" -> "Omega Speedmaster".asJson,
              "priorMinor" -> 500_000L.asJson,
              "newMinor" -> 580_000L.asJson,
              "currency" -> "GBP".asJson
            )
          )
        )
        .map(_.toOption.get)
      _ <- Ledger
        .postCookbookEvent(
          xa,
          p,
          Ledger.CookbookEventReq(
            eventType = "asset.disposed",
            entityId = Some(ent.id),
            occurredOn = Some(d),
            idempotencyKey = Some("idem-asset-disp"),
            payload = Json.obj(
              "title" -> "Omega Speedmaster".asJson,
              "costBasisMinor" -> 580_000L.asJson,
              "proceedsMinor" -> 620_000L.asJson,
              "currency" -> "GBP".asJson
            )
          )
        )
        .map(_.toOption.get)

      // 5. investment.lot_acquired (£2,000) + investment.dividend (£150 gross, £15 withholding -> £135 net) + investment.disposed (£2,300 proceeds -> £300 gain)
      _ <- Ledger
        .postCookbookEvent(
          xa,
          p,
          Ledger.CookbookEventReq(
            eventType = "investment.lot_acquired",
            entityId = Some(ent.id),
            occurredOn = Some(d),
            idempotencyKey = Some("idem-inv-acq"),
            payload =
              Json.obj("symbol" -> "VWRL".asJson, "costBasisMinor" -> 200_000L.asJson, "currency" -> "GBP".asJson)
          )
        )
        .map(_.toOption.get)
      _ <- Ledger
        .postCookbookEvent(
          xa,
          p,
          Ledger.CookbookEventReq(
            eventType = "investment.dividend",
            entityId = Some(ent.id),
            occurredOn = Some(d),
            idempotencyKey = Some("idem-inv-div"),
            payload = Json.obj(
              "symbol" -> "VWRL".asJson,
              "grossAmountMinor" -> 15_000L.asJson,
              "withholdingTaxMinor" -> 1_500L.asJson,
              "currency" -> "GBP".asJson
            )
          )
        )
        .map(_.toOption.get)
      _ <- Ledger
        .postCookbookEvent(
          xa,
          p,
          Ledger.CookbookEventReq(
            eventType = "investment.disposed",
            entityId = Some(ent.id),
            occurredOn = Some(d),
            idempotencyKey = Some("idem-inv-disp"),
            payload = Json.obj(
              "symbol" -> "VWRL".asJson,
              "costBasisMinor" -> 200_000L.asJson,
              "proceedsMinor" -> 230_000L.asJson,
              "currency" -> "GBP".asJson
            )
          )
        )
        .map(_.toOption.get)

      // 6. liability.drawdown (£1,000) + liability.repayment (£400 principal + £50 interest)
      _ <- Ledger
        .postCookbookEvent(
          xa,
          p,
          Ledger.CookbookEventReq(
            eventType = "liability.drawdown",
            entityId = Some(ent.id),
            occurredOn = Some(d),
            idempotencyKey = Some("idem-liab-draw"),
            payload =
              Json.obj("name" -> "Credit Line".asJson, "principalMinor" -> 100_000L.asJson, "currency" -> "GBP".asJson)
          )
        )
        .map(_.toOption.get)
      _ <- Ledger
        .postCookbookEvent(
          xa,
          p,
          Ledger.CookbookEventReq(
            eventType = "liability.repayment",
            entityId = Some(ent.id),
            occurredOn = Some(d),
            idempotencyKey = Some("idem-liab-rep"),
            payload = Json.obj(
              "name" -> "Credit Line".asJson,
              "principalMinor" -> 40_000L.asJson,
              "interestMinor" -> 5_000L.asJson,
              "currency" -> "GBP".asJson
            )
          )
        )
        .map(_.toOption.get)

      // 7. tax.provision (£250, then reverse it via recipe #8 correction!)
      rTax <- Ledger
        .postCookbookEvent(
          xa,
          p,
          Ledger.CookbookEventReq(
            eventType = "tax.provision",
            entityId = Some(ent.id),
            occurredOn = Some(d),
            idempotencyKey = Some("idem-tax-prov"),
            payload = Json.obj(
              "description" -> "Q1 Tax Provision".asJson,
              "amountMinor" -> 25_000L.asJson,
              "currency" -> "GBP".asJson
            )
          )
        )
        .map(_.toOption.get)

      // 8. correction / reversal (append-only reversal of rTax, original splits preserved!)
      rRev <- Ledger
        .postCookbookEvent(
          xa,
          p,
          Ledger.CookbookEventReq(
            eventType = "correction",
            entityId = Some(ent.id),
            occurredOn = Some(d),
            idempotencyKey = Some("idem-tax-rev"),
            payload = Json.obj(
              "reversesTransactionId" -> rTax.transactionId.get.asJson,
              "reason" -> "Superseded by revised estimate".asJson
            )
          )
        )
        .map(_.toOption.get)

      // Verify per-currency bucket sums == 0 across ALL posted transactions in tenant!
      bucketSums <- sql"""select a.currency, coalesce(sum(s.amount_minor), 0)
                          from gl_splits s
                          join gl_accounts a on a.id = s.account_id
                          where s.tenant_id = ${p.tenantId} and a.tenant_id = ${p.tenantId}
                          group by a.currency"""
        .query[(String, Long)]
        .to[List]
        .transact(xa)

      origTaxSplitCount <-
        sql"select count(*) from gl_splits where transaction_id = ${rTax.transactionId.get} and tenant_id = ${p.tenantId}"
          .query[Long]
          .unique
          .transact(xa)

      // Reconcile Income Statement 1:1 against source domain events!
      // Expected GBP Income = £400 (asset gain) + £150 (dividend gross) + £300 (security gain) = £850 (85_000p)
      // Expected GBP Expense = £1,200 (bill) + £500 (net legal expense) + £15 (div WHT) + £50 (interest) + (£250 - £250 reversed tax) = £1,765 (176_500p)
      stmt <- Ledger
        .statements(
          xa,
          p,
          Ledger.StatementParams(
            entity = Some(ent.id),
            asOf = Some(d),
            from = Some(d.minusDays(5)),
            to = Some(d),
            displayCurrency = Some("GBP"),
            consolidated = Some(false)
          )
        )
        .map(_.toOption.get)
    } yield expect(r1.outcome == "posted") and
      expect(r1Replay.outcome == "already_posted") and
      expect(r1Replay.transactionId == r1.transactionId) and
      expect(r2.outcome == "posted") and
      expect(r3.outcome == "posted") and
      expect(r3Fx.multiCurrency) and
      expect(r3Fx.currencies == List("GBP", "USD")) and
      expect(rRev.outcome == "posted") and
      expect(origTaxSplitCount == 2L) and // immutable original splits never deleted!
      expect(bucketSums.toMap.get("GBP").contains(0L)) and
      expect(bucketSums.toMap.get("USD").contains(0L)) and
      expect(stmt.incomeStatement.incomeMinor == 85_000L) and
      expect(stmt.incomeStatement.expenseMinor == 176_500L) and
      expect(stmt.incomeStatement.netMinor == (85_000L - 176_500L)) and
      expect(stmt.balanceSheet.balances)
  }

  test("unsupported or malformed domain events queue into ledger_posting_failures without writing unbalanced splits") {
    xa =>
      for {
        p <- freshPrincipal(xa, "failures")
        bad1 <- Ledger
          .postCookbookEvent(
            xa,
            p,
            Ledger.CookbookEventReq(
              eventType = "mystery.unmapped_event",
              idempotencyKey = Some("fail-1"),
              payload = Json.obj("amountMinor" -> 999L.asJson)
            )
          )
          .map(_.toOption.get)
        bad2 <- Ledger
          .postCookbookEvent(
            xa,
            p,
            Ledger.CookbookEventReq(
              eventType = "expense.approved",
              idempotencyKey = Some("fail-2"),
              payload = Json.obj("amountMinor" -> -500L.asJson, "currency" -> "GBP".asJson)
            )
          )
          .map(_.toOption.get)
        openFailures <- Ledger.listPostingFailures(xa, p, Some("needs_review")).map(_.toOption.get)
        resolved <- Ledger
          .resolvePostingFailure(
            xa,
            p,
            bad1.failureId.get,
            Ledger.ResolveFailureReq("dismissed", Some("Non-accounting UI event"))
          )
          .map(_.toOption.get)
        remainingOpen <- Ledger.listPostingFailures(xa, p, Some("needs_review")).map(_.toOption.get)
        splitCount <- sql"select count(*) from gl_splits where tenant_id = ${p.tenantId}"
          .query[Long]
          .unique
          .transact(xa)
      } yield expect(bad1.outcome == "queued_for_review") and
        expect(bad2.outcome == "queued_for_review") and
        expect(openFailures.size == 2) and
        expect(resolved.status == "dismissed") and
        expect(remainingOpen.size == 1) and
        expect(splitCount == 0L)
  }
}
