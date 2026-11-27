package com.kanzen.wealth

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.api.{Investments, Ledger, SystemStatus, Tax, Wealth}
import com.kanzen.asset.{AssetRepo, ValuationRepo}
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.fx.FxRepo
import com.kanzen.identity.UserRepo
import com.kanzen.property.PropertyRepo
import com.kanzen.tenant.TenantRepo
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import weaver.IOSuite

import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.util.UUID

/** End-to-end PostgreSQL Testcontainers integration suite for Milestone 4 Issues `#21`, `#33`, and `#37`. */
object WealthDepthTaxAndStatementsIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private def freshPrincipal(xa: Transactor[IO], tag: String): IO[Principal] =
    (for {
      tid <- TenantRepo.create(s"w5b-$tag-${UUID.randomUUID().toString.take(8)}", s"Wealth $tag")
      u <- UserRepo.createInTenant(
        "Principal",
        s"p-$tag-${UUID.randomUUID().toString.take(6)}@w5b.test",
        "principal",
        tid
      )
    } yield Principal(u.id, u.id.toString, u.email, "principal", None, tid)).transact(xa)

  test("#21 — Dividends, DRIP, stock split, spin-off, TWR performance, liabilities/LTV warnings & period lock") { xa =>
    for {
      p <- freshPrincipal(xa, "inv-twr")
      ent <- Wealth
        .createEntity(xa, p, Wealth.CreateEntityReq("Main Portfolio", "individual", Some("UK"), Some("GBP"), None))
        .map(_.toOption.get)
      sec <- Investments
        .createSecurity(
          xa,
          p,
          Investments
            .CreateSecurityReq(s"TWR${UUID.randomUUID().toString.take(4)}", "Growth ETF", Some("GBP"), Some("equity"))
        )
        .map(_.toOption.get)
      spinSec <- Investments
        .createSecurity(
          xa,
          p,
          Investments
            .CreateSecurityReq(s"SPN${UUID.randomUUID().toString.take(4)}", "SpinCo", Some("GBP"), Some("equity"))
        )
        .map(_.toOption.get)

      // T0 (2026-01-01): Price = £100 (10_000p); buy 10 shares for £1,000 (100_000p)
      d0 = LocalDate.of(2026, 1, 1)
      dMid = LocalDate.of(2026, 4, 1)
      dEnd = LocalDate.of(2026, 7, 1)
      _ <- Investments.setPrice(xa, p, sec.id, Investments.PriceReq(10_000L, Some(d0)))
      _ <- Investments.buy(xa, p, Investments.BuyReq(ent.id, sec.id, 10.0, 100_000L, Some(d0)))

      // T1 (2026-04-01): Price rises +10% to £110 (11_000p); large external injection of 100 shares @ £110 = £11,000
      _ <- Investments.setPrice(xa, p, sec.id, Investments.PriceReq(11_000L, Some(dMid)))
      _ <- Investments.buy(xa, p, Investments.BuyReq(ent.id, sec.id, 100.0, 1_100_000L, Some(dMid)))

      // T2 (2026-07-01): Price rises another +10% to £121 (12_100p) -> TWR must be (1.10 * 1.10 - 1) = +21.0%, unaffected by 10x capital injection!
      _ <- Investments.setPrice(xa, p, sec.id, Investments.PriceReq(12_100L, Some(dEnd)))
      perf <- Wealth
        .performance(xa, p, Some(ent.id), Some(d0), Some(dEnd), Some("GBP"), Some(sec.symbol))
        .map(_.toOption.get)

      // Corporate action: 2:1 stock split on 2026-07-15 -> 110 shares become 220 shares, basis stays £12,000 (1_200_000p)
      dSplit = LocalDate.of(2026, 7, 15)
      splitRec <- Investments
        .applyCorporateAction(
          xa,
          p,
          Investments.ApplyCorporateActionReq(
            entityId = ent.id,
            securityId = sec.id,
            actionType = "stock_split",
            effectiveDate = Some(dSplit),
            ratioNumerator = Some(2.0),
            ratioDenominator = Some(1.0)
          )
        )
        .map(_.toOption.get)
      _ <- Investments.setPrice(xa, p, sec.id, Investments.PriceReq(6_050L, Some(dSplit)))
      holdingsAfterSplit <- Investments.holdings(xa, p, Some(ent.id), Some(dSplit)).map(_.toOption.get)

      // Spin-off: allocate 20% of cost basis to SpinCo (1:10 share ratio)
      _ <- Investments
        .applyCorporateAction(
          xa,
          p,
          Investments.ApplyCorporateActionReq(
            entityId = ent.id,
            securityId = sec.id,
            targetSecurityId = Some(spinSec.id),
            actionType = "spin_off",
            effectiveDate = Some(dSplit),
            ratioNumerator = Some(1.0),
            ratioDenominator = Some(10.0),
            basisAllocationPct = Some(20.0)
          )
        )
        .map(_.toOption.get)
      holdingsAfterSpin <- Investments.holdings(xa, p, Some(ent.id), Some(dSplit)).map(_.toOption.get)

      // Margin loan facility approaching LTV threshold (collateral ~£13,310; loan £7,500 => ~56.35% LTV vs 60% limit -> warning!)
      liab <- Wealth
        .createLiability(
          xa,
          p,
          Wealth.CreateLiabilityReq(
            entityId = ent.id,
            name = "Lombard Margin Facility",
            kind = "margin_loan",
            currency = Some("GBP"),
            principalOutstandingMinor = 750_000L,
            creditLimitMinor = Some(1_000_000L),
            collateralValueMinor = Some(1_331_000L),
            ltvLimitPct = Some(60.0),
            ltvWarningPct = Some(50.0),
            interestRateBps = Some(475)
          )
        )
        .map(_.toOption.get)
      repRes <- Wealth
        .recordLiabilityRepayment(
          xa,
          p,
          liab.id,
          Wealth.RecordLiabilityRepaymentReq(
            eventKind = Some("repayment"),
            principalMinor = 250_000L,
            interestMinor = Some(12_000L),
            occurredOn = Some(dSplit),
            postToLedger = Some(true),
            memo = Some("Q3 margin paydown")
          )
        )
        .map(_.toOption.get)

      // Accounting Period Close / Lock: lock through 2026-06-30 -> posting on 2026-06-15 is rejected (409), unlock allows it!
      cashAcc <- Wealth
        .createAccount(xa, p, Wealth.CreateAccountReq(ent.id, "1010", "Cash", "asset", Some("GBP"), None))
        .map(_.toOption.get)
      eqAcc <- Wealth
        .createAccount(xa, p, Wealth.CreateAccountReq(ent.id, "3010", "Equity", "equity", Some("GBP"), None))
        .map(_.toOption.get)
      lock <- Wealth
        .lockPeriod(xa, p, Wealth.CreatePeriodLockReq(Some(ent.id), LocalDate.of(2026, 6, 30), Some("H1 close")))
        .map(_.toOption.get)
      blockedPost <- Wealth.post(
        xa,
        p,
        Wealth.PostReq(
          Some(ent.id),
          "opening_balance",
          Some("Late H1 entry"),
          Some(LocalDate.of(2026, 6, 15)),
          List(Wealth.SplitReq(cashAcc.id, 10_000L, None), Wealth.SplitReq(eqAcc.id, -10_000L, None))
        )
      )
      _ <- Wealth
        .unlockPeriod(xa, p, lock.id, Wealth.UnlockPeriodReq("Adjusting entry approved by Principal"))
        .map(_.toOption.get)
      allowedPost <- Wealth.post(
        xa,
        p,
        Wealth.PostReq(
          Some(ent.id),
          "opening_balance",
          Some("Late H1 entry"),
          Some(LocalDate.of(2026, 6, 15)),
          List(Wealth.SplitReq(cashAcc.id, 10_000L, None), Wealth.SplitReq(eqAcc.id, -10_000L, None))
        )
      )
    } yield {
      val mainH = holdingsAfterSplit.find(_.securityId == sec.id).get
      val mainAfterSpin = holdingsAfterSpin.find(_.securityId == sec.id).get
      val spinH = holdingsAfterSpin.find(_.securityId == spinSec.id).get
      expect(math.abs(perf.twrPct - 21.0) < 0.01) and
        expect(perf.benchmark.exists(b => math.abs(b.benchmarkReturnPct - 21.0) < 0.01)) and
        expect(splitRec.lotAdjustments.asArray.exists(_.size == 2)) and
        expect(mainH.quantity == 220.0) and
        expect(mainH.costBasisMinor == 1_200_000L) and
        expect(mainAfterSpin.costBasisMinor == 960_000L) and
        expect(spinH.quantity == 22.0) and
        expect(spinH.costBasisMinor == 240_000L) and
        expect(liab.ltvWarning) and
        expect(liab.marginStatus == "approaching_limit") and
        expect(liab.creditUtilizationPct.contains(75.0)) and
        expect(!repRes.liability.ltvWarning) and
        expect(repRes.liability.principalOutstandingMinor == 500_000L) and
        expect(blockedPost.left.exists(_._1.code == 409)) and
        expect(allowedPost.isRight)
    }
  }

  test(
    "#21 — Deep circular ownership guard (A -> B -> C -> A => 422), <=100% cap, beneficial ownership & inter-entity eliminations"
  ) { xa =>
    val asOf = LocalDate.of(2026, 6, 30)
    for {
      p <- freshPrincipal(xa, "consol")
      entA <- Wealth
        .createEntity(
          xa,
          p,
          Wealth.CreateEntityReq("Entity A (Principal)", "individual", Some("UK"), Some("GBP"), None)
        )
        .map(_.toOption.get)
      entB <- Wealth
        .createEntity(xa, p, Wealth.CreateEntityReq("Entity B (HoldCo)", "company", Some("UK"), Some("GBP"), None))
        .map(_.toOption.get)
      entC <- Wealth
        .createEntity(xa, p, Wealth.CreateEntityReq("Entity C (PropSPV)", "company", Some("UK"), Some("GBP"), None))
        .map(_.toOption.get)

      // A owns 100% of B; B owns 60% of C (effective beneficial ownership A -> C = 60%)
      _ <- Wealth.upsertOwnershipEdge(xa, p, Wealth.UpsertOwnershipEdgeReq(entA.id, entB.id, 100.0)).map(_.toOption.get)
      _ <- Wealth.upsertOwnershipEdge(xa, p, Wealth.UpsertOwnershipEdgeReq(entB.id, entC.id, 60.0)).map(_.toOption.get)

      // Deep cycle C -> A (forming A -> B -> C -> A) MUST be rejected with 422 circular_ownership!
      cycleAttempt <- Wealth.upsertOwnershipEdge(xa, p, Wealth.UpsertOwnershipEdgeReq(entC.id, entA.id, 10.0))

      // Adding another 50% owner on C (60% + 50% = 110% > 100%) MUST be rejected with 422 ownership_exceeds_100!
      over100Attempt <- Wealth.upsertOwnershipEdge(xa, p, Wealth.UpsertOwnershipEdgeReq(entA.id, entC.id, 50.0))

      bo <- Wealth.beneficialOwnership(xa, p).map(_.toOption.get)

      // Post books:
      // Entity B: Cash £500k + Inter-Entity Loan Receivable from C £100k = Equity £600k
      bCash <- Wealth
        .createAccount(xa, p, Wealth.CreateAccountReq(entB.id, "B-1010", "B Cash", "asset", Some("GBP"), None))
        .map(_.toOption.get)
      bIeRecv <- Wealth
        .createAccount(xa, p, Wealth.CreateAccountReq(entB.id, "B-1300", "Loan to C", "asset", Some("GBP"), None))
        .map(_.toOption.get)
      bEq <- Wealth
        .createAccount(xa, p, Wealth.CreateAccountReq(entB.id, "B-3000", "B Equity", "equity", Some("GBP"), None))
        .map(_.toOption.get)
      _ <- Wealth.post(
        xa,
        p,
        Wealth.PostReq(
          Some(entB.id),
          "opening_balance",
          None,
          Some(asOf),
          List(
            Wealth.SplitReq(bCash.id, 50_000_000L, None),
            Wealth.SplitReq(bIeRecv.id, 10_000_000L, None, interEntityCounterpartyId = Some(entC.id)),
            Wealth.SplitReq(bEq.id, -60_000_000L, None)
          )
        )
      )

      // Entity C (60% owned): Property £1,000k, Inter-Entity Loan Payable to B -£100k, Equity -£900k
      // Consolidated (60% of C external + 100% of B external, with inter-entity £100k eliminated):
      //   External Assets = £500k (B) + 60% * £1,000k (C) = £1,100k (110_000_000p), External Liabilities = £0!
      cProp <- Wealth
        .createAccount(xa, p, Wealth.CreateAccountReq(entC.id, "C-1400", "C Property", "asset", Some("GBP"), None))
        .map(_.toOption.get)
      cIePay <- Wealth
        .createAccount(xa, p, Wealth.CreateAccountReq(entC.id, "C-2300", "Loan from B", "liability", Some("GBP"), None))
        .map(_.toOption.get)
      cEq <- Wealth
        .createAccount(xa, p, Wealth.CreateAccountReq(entC.id, "C-3000", "C Equity", "equity", Some("GBP"), None))
        .map(_.toOption.get)
      _ <- Wealth.post(
        xa,
        p,
        Wealth.PostReq(
          Some(entC.id),
          "opening_balance",
          None,
          Some(asOf),
          List(
            Wealth.SplitReq(cProp.id, 100_000_000L, None),
            Wealth.SplitReq(cIePay.id, -10_000_000L, None, interEntityCounterpartyId = Some(entB.id)),
            Wealth.SplitReq(cEq.id, -90_000_000L, None)
          )
        )
      )

      consBs <- Wealth
        .balanceSheet(xa, p, None, consolidated = Some(true), displayCurrency = Some("GBP"), asOf = Some(asOf))
        .map(_.toOption.get)
    } yield expect(cycleAttempt.left.exists(e => e._1.code == 422 && e._2.code == "circular_ownership")) and
      expect(over100Attempt.left.exists(e => e._1.code == 422 && e._2.code == "ownership_exceeds_100")) and
      expect(bo.exists(x => x.targetEntityId == entC.id && math.abs(x.effectiveOwnershipPct - 60.0) < 0.001)) and
      expect(consBs.assetsMinor == 110_000_000L) and
      expect(consBs.liabilitiesMinor == 0L) and
      expect(consBs.eliminatedAssetsMinor == 10_000_000L) and
      expect(consBs.eliminatedLiabilitiesMinor == 10_000_000L) and
      expect(consBs.balances)
  }

  test(
    "#33 — Comprehensive UK Tax API integrates portfolio distributions, FIFO CGT disposals & corporate SPV profits"
  ) { xa =>
    for {
      p <- freshPrincipal(xa, "uk-tax")
      ind <- Wealth
        .createEntity(xa, p, Wealth.CreateEntityReq("UK Individual", "individual", Some("UK"), Some("GBP"), None))
        .map(_.toOption.get)
      spv <- Wealth
        .createEntity(xa, p, Wealth.CreateEntityReq("Mayfair SPV Ltd", "spv", Some("UK"), Some("GBP"), None))
        .map(_.toOption.get)
      sec <- Investments
        .createSecurity(
          xa,
          p,
          Investments
            .CreateSecurityReq(s"UKD${UUID.randomUUID().toString.take(4)}", "UK Equity", Some("GBP"), Some("equity"))
        )
        .map(_.toOption.get)

      // Inside 2025-26 UK tax year (2025-04-06 .. 2026-04-05):
      // 1) £10,000 dividend paid on 2025-10-15 (plus an out-of-year £5,000 dividend on 2026-04-10 that MUST NOT be counted in 2025-26!)
      _ <- Investments.recordDistribution(
        xa,
        p,
        Investments.RecordDistributionReq(
          entityId = ind.id,
          securityId = sec.id,
          kind = Some("cash_dividend"),
          grossAmountMinor = 1_000_000L,
          paidOn = Some(LocalDate.of(2025, 10, 15))
        )
      )
      _ <- Investments.recordDistribution(
        xa,
        p,
        Investments.RecordDistributionReq(
          entityId = ind.id,
          securityId = sec.id,
          kind = Some("cash_dividend"),
          grossAmountMinor = 500_000L,
          paidOn = Some(LocalDate.of(2026, 4, 10)) // falls in 2026-27!
        )
      )

      // 2) Buy 100 shares @ £200 (£20,000), sell 50 shares @ £360 (£18,000 vs £10,000 basis => £8,000 realized gain in 2025-26)
      _ <- Investments.buy(xa, p, Investments.BuyReq(ind.id, sec.id, 100.0, 2_000_000L, Some(LocalDate.of(2025, 5, 1))))
      _ <- Investments.sell(
        xa,
        p,
        Investments.SellReq(ind.id, sec.id, 50.0, 1_800_000L, Some(LocalDate.of(2026, 2, 10)))
      )

      est <- Tax
        .comprehensiveEstimate(
          xa,
          p,
          Tax.ComprehensiveQuery(
            taxYear = Some("2025-26"),
            jurisdiction = Some("uk"),
            entityId = Some(ind.id),
            employmentIncomeMinor = Some(6_000_000L) // £60,000 salary (already in higher rate)
          )
        )
        .map(_.toOption.get)

      // 3) SPV Ltd GL profits = £100,000 in 2025-26 -> Corporation Tax with marginal relief = £22,750 (2_275_000p)
      spvCash <- Wealth
        .createAccount(xa, p, Wealth.CreateAccountReq(spv.id, "SPV-1010", "SPV Bank", "asset", Some("GBP"), None))
        .map(_.toOption.get)
      spvRev <- Wealth
        .createAccount(xa, p, Wealth.CreateAccountReq(spv.id, "SPV-4000", "Rental Income", "income", Some("GBP"), None))
        .map(_.toOption.get)
      _ <- Wealth.post(
        xa,
        p,
        Wealth.PostReq(
          Some(spv.id),
          "income",
          Some("FY25 Rental"),
          Some(LocalDate.of(2025, 11, 1)),
          List(Wealth.SplitReq(spvCash.id, 10_000_000L, None), Wealth.SplitReq(spvRev.id, -10_000_000L, None))
        )
      )
      spvEst <- Tax
        .comprehensiveEstimate(xa, p, Tax.ComprehensiveQuery(taxYear = Some("2025-26"), entityId = Some(spv.id)))
        .map(_.toOption.get)

      // 4) Unsupported jurisdiction -> incomplete_or_unsupported
      sgEst <- Tax
        .comprehensiveEstimate(xa, p, Tax.ComprehensiveQuery(taxYear = Some("2025-26"), jurisdiction = Some("sg")))
        .map(_.toOption.get)
    } yield expect(est.status == "complete") and
      expect(
        est.dividendTax.get.fromPortfolioDistributionsMinor == 1_000_000L
      ) and // £10k only, no double-count or out-of-year leak
      expect(est.capitalGainsTax.get.realizedGainsMinor == 800_000L) and // £8,000 gain
      expect(est.capitalGainsTax.get.taxableGainsMinor == 500_000L) and // £8,000 - £3,000 AEA = £5,000 @ 24% = £1,200
      expect(est.capitalGainsTax.get.totalCgtMinor == 120_000L) and
      expect(spvEst.corporationTax.get.totalCorporationTaxMinor == 2_275_000L) and
      expect(sgEst.status == "incomplete_or_unsupported")
  }

  test(
    "#37 & #21 — Display-currency preference, illiquid staleness, historical FX translation (CTA), and Kanzen PDF/CSV 1:1 reconciliation"
  ) { xa =>
    val dOpen = LocalDate.of(2026, 1, 1) // seeded USD/GBP = 0.79
    val dFlow = LocalDate.of(2026, 1, 15) // historical USD/GBP <= 2026-01-15 is 0.79
    val dClose = LocalDate.of(2026, 5, 10) // seeded USD/GBP on 2026-05-01 = 0.80!
    for {
      p <- freshPrincipal(xa, "fx-pdf")
      _ <- FxRepo.addRate("USD", "GBP", 0.79, dOpen, "ecb").transact(xa)
      _ <- FxRepo.addRate("USD", "GBP", 0.80, LocalDate.of(2026, 5, 1), "ecb").transact(xa)

      // Persist Principal display-currency preference to GBP via SystemStatus
      _ <- SystemStatus
        .updatePreferences(xa, p, SystemStatus.PreferencesPatchReq(150000L, 250000L, "GBP", 15, 5, Nil))
        .map(_.toOption.get)

      entUsd <- Wealth
        .createEntity(xa, p, Wealth.CreateEntityReq("US HoldCo", "company", Some("US"), Some("USD"), None))
        .map(_.toOption.get)
      usdCash <- Wealth
        .createAccount(xa, p, Wealth.CreateAccountReq(entUsd.id, "US-1010", "JPM USD Cash", "asset", Some("USD"), None))
        .map(_.toOption.get)
      usdEq <- Wealth
        .createAccount(
          xa,
          p,
          Wealth.CreateAccountReq(entUsd.id, "US-3000", "Contributed USD Capital", "equity", Some("USD"), None)
        )
        .map(_.toOption.get)
      usdInc <- Wealth
        .createAccount(
          xa,
          p,
          Wealth.CreateAccountReq(entUsd.id, "US-4000", "US Advisory Revenue", "income", Some("USD"), None)
        )
        .map(_.toOption.get)

      // Opening $1,000.00 on 2026-01-01 (hist FX 0.79 -> £790.00 equity)
      _ <- Wealth.post(
        xa,
        p,
        Wealth.PostReq(
          Some(entUsd.id),
          "opening_balance",
          Some("Opening USD"),
          Some(dOpen),
          List(Wealth.SplitReq(usdCash.id, 100_000L, None), Wealth.SplitReq(usdEq.id, -100_000L, None))
        )
      )
      // Revenue $500.00 on 2026-01-15 (hist FX 0.79 -> £395.00 income)
      _ <- Wealth.post(
        xa,
        p,
        Wealth.PostReq(
          Some(entUsd.id),
          "income",
          Some("US Retainer"),
          Some(dFlow),
          List(Wealth.SplitReq(usdCash.id, 50_000L, None), Wealth.SplitReq(usdInc.id, -50_000L, None))
        )
      )

      // Seed an F04/F20 illiquid registry asset valued >365 days ago -> flagged `illiquid_stale` in Net Worth!
      _ <- (for {
        prop <- PropertyRepo.insert(
          p.userId,
          p.tenantId,
          "London Vault",
          None,
          Some("uk"),
          Some("house"),
          Some("owned"),
          "GBP"
        )
        loc <- PropertyRepo.insertLocation(p.userId, p.tenantId, prop.id, None, "room", "Safe", None, None, None)
        cat <- AssetRepo.createCategory("Fine Art", None, p.tenantId)
        art <- AssetRepo.insert(
          p.userId,
          p.tenantId,
          "Hockney Print",
          Some("David Hockney"),
          cat,
          Some("art"),
          "unique",
          1,
          None,
          Some(2_000_000L),
          Some("GBP"),
          Some(LocalDate.of(2024, 1, 10)),
          Some(loc.id),
          Json.obj()
        )
        _ <-
          sql"""insert into asset_valuation_snapshots (tenant_id, owner_id, asset_id, kind, amount_minor, currency, valued_at, source)
                   values (${p.tenantId}, ${p.userId}, ${art.id}, 'appraisal', 2500000, 'GBP', ${LocalDate.of(
              2024,
              6,
              1
            )}, 'Sothebys')""".update.run
      } yield ()).transact(xa)

      // Query consolidated Net Worth & Statement Pack as of 2026-05-10 (closing spot USD/GBP = 0.80):
      //   USD Cash $1,500.00 @ closing 0.80 = £1,200.00 (120_000p)
      //   Historical Equity + Income = ($1,000 + $500) @ hist 0.79 = £1,185.00 (118_500p)
      //   CTA Translation Reserve = £1,200 - £1,185 = +£15.00 (1_500p) -> Assets (£1,200) == Equity (£1,200)!
      //   Income Statement Income = $500 @ hist 0.79 = £395.00 (39_500p)!
      //   Net Worth = £1,200 GL Cash + £25,000 Illiquid Art = £26,200 (2_620_000p), with illiquidStaleCount = 1!
      nw <- Wealth.netWorth(xa, p, None, asOf = Some(dClose)).map(_.toOption.get)
      qParams = Ledger.StatementParams(
        entity = None,
        asOf = Some(dClose),
        from = Some(dOpen),
        to = Some(dClose),
        displayCurrency = None, // uses persisted preference GBP!
        consolidated = Some(true)
      )
      pack <- Ledger.statements(xa, p, qParams).map(_.toOption.get)
      pdfOut <- Ledger.exportStatementsPdf(xa, p, qParams).map(_.toOption.get)
      csvOut <- Ledger.exportStatementsCsv(xa, p, qParams).map(_.toOption.get)
    } yield {
      val (pdfCt, _, pdfBytes) = pdfOut
      val pdfText = new String(pdfBytes, StandardCharsets.ISO_8859_1)
      val csvText = new String(csvOut._3, StandardCharsets.UTF_8)
      val checksum = KanzenStatementPdf.reconciliationChecksum(pack)

      expect(nw.displayCurrency == "GBP") and
        expect(nw.illiquidAssetsMinor == 2_500_000L) and
        expect(nw.illiquidStaleCount == 1) and
        expect(nw.netMinor == 2_620_000L) and
        expect(nw.nativeBreakdown.map(_.currency).toSet == Set("GBP", "USD")) and
        expect(pack.balanceSheet.assetsMinor == 120_000L) and
        expect(pack.balanceSheet.historicalEquityMinor == 118_500L) and
        expect(pack.balanceSheet.ctaTranslationReserveMinor == 1_500L) and
        expect(pack.balanceSheet.equityMinor == 120_000L) and
        expect(pack.balanceSheet.balances) and
        expect(pack.incomeStatement.incomeMinor == 39_500L) and
        expect(pdfCt == "application/pdf") and
        expect(pdfText.startsWith("%PDF-1.4")) and
        expect(pdfText.trim.endsWith("%%EOF")) and
        expect(pdfText.contains("KANZEN PRIVATE OFFICE - FINANCIAL STATEMENT PACK")) and
        expect(pdfText.contains("GBP 1,200.00")) and // translated Balance Sheet Assets
        expect(pdfText.contains("GBP 395.00")) and // historical-FX Income Statement Revenue
        expect(pdfText.contains("GBP 26,200.00")) and // Consolidated Net Worth
        expect(pdfText.contains(checksum)) and
        expect(csvText.contains("1200.00")) and
        expect(csvText.contains("395.00")) and
        expect(csvText.contains("26200.00")) and
        expect(csvText.contains(checksum))
    }
  }
}
