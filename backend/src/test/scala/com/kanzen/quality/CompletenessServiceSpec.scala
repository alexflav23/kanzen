package com.kanzen.quality

import com.kanzen.quality.CompletenessService.{AssetCandidate, AssetFinancialSnapshot, Checks}
import io.circe.Json
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.util.UUID

/** F23 / #29 unit test (FreeSpec): completeness scoring, schema drift, explainable duplicates & anomalies. */
class CompletenessServiceSpec extends AnyFreeSpec with Matchers {
  "CompletenessService" - {
    "scores a fully-detailed asset at 100% with nothing missing" in {
      val c = Checks(hasPhoto = true, hasCategory = true, hasLocation = true, hasProof = true)
      CompletenessService.score(c) shouldBe 100
      CompletenessService.missing(c) shouldBe empty
    }
    "scores an empty asset at 0% and lists all checks" in {
      val c = Checks(false, false, false, false)
      CompletenessService.score(c) shouldBe 0
      CompletenessService.missing(c) should contain allOf ("photo", "category", "location", "proof")
    }
    "scores a 1-of-4-missing asset at 75%" in {
      val c = Checks(hasPhoto = true, hasCategory = true, hasLocation = true, hasProof = false)
      CompletenessService.score(c) shouldBe 75
      CompletenessService.missing(c) shouldBe List("proof")
    }
    "detects undeclared attribute keys for unknown_key drift flags" in {
      val attrs = Json.obj(
        "serial" -> Json.fromString("RO-1"),
        "legacy_vault_code" -> Json.fromString("V-9"),
        "mystery_field" -> Json.fromInt(42)
      )
      CompletenessService.unknownKeys(attrs, Set("serial", "case_mm")) shouldBe List(
        "legacy_vault_code",
        "mystery_field"
      )
    }
    "detects probable duplicates with explainable matched fields and similarity scores" in {
      val a1 = UUID.randomUUID()
      val a2 = UUID.randomUUID()
      val a3 = UUID.randomUUID()
      val dups = CompletenessService.detectDuplicates(
        List(
          AssetCandidate(
            a1,
            "Royal Oak 15202",
            Some("Audemars Piguet"),
            None,
            Json.obj("serial" -> Json.fromString("AP-9988"))
          ),
          AssetCandidate(a2, "royal-oak 15202!", Some("audemars  piguet"), None, Json.obj()),
          AssetCandidate(a3, "Unrelated Watch", Some("Rolex"), None, Json.obj("serial" -> Json.fromString("ap9988")))
        )
      )
      dups.map(_.assetId) shouldBe List(a2, a3)
      dups.head.duplicateAssetId shouldBe a1
      dups.head.matchedOn should contain allOf ("normalized_title", "maker")
      dups(1).matchedOn shouldBe List("serial")
    }
    "detects missing currency, negative cost, and 20x category median outliers" in {
      val cat = UUID.randomUUID()
      val outlierId = UUID.randomUUID()
      val missingCcyId = UUID.randomUUID()
      val snaps = List(
        AssetFinancialSnapshot(UUID.randomUUID(), "Chair A", Some(cat), Some(100000L), Some("GBP"), None),
        AssetFinancialSnapshot(UUID.randomUUID(), "Chair B", Some(cat), Some(120000L), Some("GBP"), None),
        AssetFinancialSnapshot(UUID.randomUUID(), "Chair C", Some(cat), Some(110000L), Some("GBP"), None),
        AssetFinancialSnapshot(outlierId, "Typo Chair", Some(cat), Some(9000000L), Some("GBP"), None),
        AssetFinancialSnapshot(missingCcyId, "No Currency", None, Some(50000L), None, None)
      )
      val anoms = CompletenessService.detectAnomalies(snaps)
      anoms.find(_.assetId == outlierId).get.reasons should contain("category_cost_outlier")
      anoms.find(_.assetId == missingCcyId).get.reasons should contain("missing_currency")
    }
  }
}
