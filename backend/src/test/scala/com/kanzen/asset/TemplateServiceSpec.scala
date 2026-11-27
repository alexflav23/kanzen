package com.kanzen.asset

import io.circe.Json
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

/** F22 / #29 unit test (FreeSpec): attribute validation against typed templates including enum/select & display labels.
  */
class TemplateServiceSpec extends AnyFreeSpec with Matchers {
  val conditionOpts = List(
    TemplateEnumOption("opt-mint", "mint", "Mint", 0, deprecated = false),
    TemplateEnumOption("opt-good", "good", "Good", 1, deprecated = false),
    TemplateEnumOption("opt-worn", "worn", "Worn (legacy)", 2, deprecated = true)
  )

  val guitar = List(
    FieldDef("maker", "string", required = true, displayLabel = Some("Luthiery / Maker")),
    FieldDef("year", "number", required = false),
    FieldDef("condition_grade", "select", required = false, Some("Condition grade"), conditionOpts)
  )

  "TemplateService.validate" - {
    "passes a complete, well-typed asset including active select option" in {
      TemplateService.validate(
        Json.obj(
          "maker" -> Json.fromString("Gibson"),
          "year" -> Json.fromInt(1959),
          "condition_grade" -> Json.fromString("mint")
        ),
        guitar
      ) shouldBe empty
    }
    "flags a missing required field" in {
      TemplateService.validate(Json.obj("year" -> Json.fromInt(1959)), guitar) should contain("missing required: maker")
    }
    "flags a wrong type" in {
      TemplateService
        .validate(Json.obj("maker" -> Json.fromInt(1)), guitar)
        .exists(_.contains("wrong type for maker")) shouldBe true
    }
    "rejects unknown and deprecated enum/select options" in {
      val badUnknown = TemplateService.validate(
        Json.obj("maker" -> Json.fromString("Gibson"), "condition_grade" -> Json.fromString("broken")),
        guitar
      )
      badUnknown.exists(_.contains("invalid option 'broken'")) shouldBe true

      val badDeprecated = TemplateService.validate(
        Json.obj("maker" -> Json.fromString("Gibson"), "condition_grade" -> Json.fromString("worn")),
        guitar
      )
      badDeprecated.exists(_.contains("deprecated option 'worn'")) shouldBe true
    }
    "round-trips displayLabel and normalized stable option IDs through JSON" in {
      val json = TemplateService.toJson(guitar)
      val parsed = TemplateService.parseSchema(json)
      parsed.find(_.key == "maker").flatMap(_.displayLabel) shouldBe Some("Luthiery / Maker")
      parsed.find(_.key == "condition_grade").map(_.options.map(_.id)) shouldBe Some(
        List("opt-mint", "opt-good", "opt-worn")
      )
    }
    "allows unknown (freehand) keys on create validation (caught separately by data-quality unknown_key scan)" in {
      TemplateService.validate(
        Json.obj("maker" -> Json.fromString("Gibson"), "nickname" -> Json.fromString("Lucille")),
        guitar
      ) shouldBe empty
    }
  }
}
