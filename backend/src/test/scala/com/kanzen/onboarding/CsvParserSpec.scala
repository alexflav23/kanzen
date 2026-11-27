package com.kanzen.onboarding

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

/** Issue #30 unit test: RFC-4180 CSV/TSV parsing + exact BigDecimal minor-unit conversion. */
class CsvParserSpec extends AnyFreeSpec with Matchers {
  "CsvParser.parse" - {
    "parses quoted commas, escaped quotes, and strips UTF-8 BOM" in {
      val csv = "\uFEFFtitle,maker,notes\n\"Royal Oak, Jumbo\",\"Audemars \"\"AP\"\" Piguet\",\"Vault 1\"\n"
      val parsed = CsvParser.parse(csv).toOption.get
      parsed.headers shouldBe List("title", "maker", "notes")
      parsed.rows should have size 1
      parsed.rows.head._2("title") shouldBe "Royal Oak, Jumbo"
      parsed.rows.head._2("maker") shouldBe "Audemars \"AP\" Piguet"
    }

    "auto-detects tab-separated TSV inputs" in {
      val tsv = "name\ttrade\trating\nPimlico Plumbers\tPlumbing\t5"
      val parsed = CsvParser.parse(tsv).toOption.get
      parsed.headers shouldBe List("name", "trade", "rating")
      parsed.rows.head._2("name") shouldBe "Pimlico Plumbers"
    }

    "rejects duplicate column headers and empty bodies" in {
      CsvParser.parse("title,title\na,b").isLeft shouldBe true
      CsvParser.parse("title,maker\n").isLeft shouldBe true
    }
  }

  "CsvParser money helpers" - {
    "converts major currency strings to exact integer minor units without float drift" in {
      CsvParser.parseMajorToMinorUnits("£1,250.55") shouldBe Right(125055L)
      CsvParser.parseMajorToMinorUnits("19.99") shouldBe Right(1999L)
      CsvParser.parseMajorToMinorUnits("10.999").isLeft shouldBe true
      CsvParser.parseMajorToMinorUnits("-5.00").isLeft shouldBe true
    }

    "parses integer minor units directly" in {
      CsvParser.parseMinorUnits("4200000") shouldBe Right(4200000L)
      CsvParser.parseMinorUnits("12.50").isLeft shouldBe true
    }
  }
}
