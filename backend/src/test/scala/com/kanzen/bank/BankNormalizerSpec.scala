package com.kanzen.bank

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDate
import java.util.UUID

class BankNormalizerSpec extends AnyFreeSpec with Matchers {
  private val acctId = UUID.fromString("80000000-0000-0000-0000-000000000001")

  "BankNormalizer" - {
    "parses decimal major amounts to exact integer minor units without floating-point drift" in {
      BankNormalizer.parseDecimalToMinor("-42.50") shouldBe Right(-4250L)
      BankNormalizer.parseDecimalToMinor("£1,234.56") shouldBe Right(123456L)
      BankNormalizer.parseDecimalToMinor("(99.95)") shouldBe Right(-9995L)
      BankNormalizer.parseDecimalToMinor("19.99") shouldBe Right(1999L)
      BankNormalizer.parseDecimalToMinor("abc").isLeft shouldBe true
    }

    "produces identical content fingerprints for equivalent AIS and CSV descriptions" in {
      val ais = BankNormalizer
        .normalize(
          accountId = acctId,
          postedOn = LocalDate.of(2026, 11, 20),
          signedAmountMinor = -4250L,
          currency = "gbp",
          description = "  Waitrose,   Canary Wharf  ",
          providerTxId = Some("gc-tx-1")
        )
        .toOption
        .get

      val csv = BankNormalizer
        .normalize(
          accountId = acctId,
          postedOn = LocalDate.of(2026, 11, 20),
          signedAmountMinor = -4250L,
          currency = "GBP",
          description = "Waitrose Canary Wharf",
          providerTxId = None
        )
        .toOption
        .get

      ais.amountMinor shouldBe 4250L
      ais.direction shouldBe "debit"
      ais.contentFingerprint shouldBe csv.contentFingerprint
      // Different providerTxId presence keeps distinct dedupFingerprint while sharing contentFingerprint
      ais.dedupFingerprint should not equal csv.dedupFingerprint
    }

    "previews mapped CSV with quoted commas, debit/credit split columns, intra-file & DB duplicates, and row errors" in {
      val existingContentFp = BankNormalizer.computeContentFingerprint(
        acctId,
        LocalDate.of(2026, 11, 18),
        -12000L,
        "GBP",
        BankNormalizer.normalizeDescription("Thames Water DD")
      )

      val csv =
        """Booked Date,Narrative,Money Out,Money In,CCY
          |18/11/2026,"Thames Water, DD",120.00,,GBP
          |19/11/2026,"Waitrose, Canary Wharf",42.50,,GBP
          |19/11/2026,"Waitrose Canary Wharf",42.50,,GBP
          |20/11/2026,Salary Credit,,5400.00,GBP
          |bad-date,Broken Row,not-a-num,,GBP""".stripMargin

      val mapping = BankNormalizer.CsvColumnMapping(
        dateCol = "Booked Date",
        descriptionCol = "Narrative",
        debitCol = Some("Money Out"),
        creditCol = Some("Money In"),
        currencyCol = Some("CCY"),
        dateFormat = Some("dd/MM/yyyy")
      )

      val rows = BankNormalizer
        .previewMappedCsv(acctId, "GBP", csv, mapping, Set.empty, Set(existingContentFp))
        .toOption
        .get

      rows should have size 5
      rows(0).duplicateInDb shouldBe true
      rows(0).status shouldBe "duplicate"

      rows(1).status shouldBe "ready"
      rows(1).signedAmountMinor shouldBe Some(-4250L)
      rows(1).direction shouldBe Some("debit")

      rows(2).duplicateInFile shouldBe true
      rows(2).status shouldBe "duplicate"

      rows(3).status shouldBe "ready"
      rows(3).signedAmountMinor shouldBe Some(540000L)
      rows(3).direction shouldBe Some("credit")

      rows(4).status shouldBe "invalid"
      rows(4).errors should not be empty
    }
  }
}
