package com.kanzen.nl

import com.kanzen.index.DocumentBodyExtractor
import com.kanzen.nl.NlQueryService._
import com.kanzen.search.{EmbeddingProvider, HashedSemanticEmbeddingProvider}
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.time.LocalDate

/** F32 / Issue #17 unit test (FreeSpec): NL translation, guarded action intents, body extraction, and offline semantic
  * embeddings.
  */
class NlQueryServiceSpec extends AnyFreeSpec with Matchers {
  "isReadOnly" - {
    "allows a SELECT" in { NlQueryService.isReadOnly("select count(*) from assets") shouldBe true }
    "rejects a mutation" in { NlQueryService.isReadOnly("delete from assets") shouldBe false }
  }
  "translate" - {
    "'how many guitars do I have?' -> count assets filtered to guitar" in {
      NlQueryService.translate("How many guitars do I have?") shouldBe CountIntent("asset", Some("guitar"))
    }
    "'when did I last buy shoes?' -> last-purchase intent" in {
      NlQueryService.translate("When did I last buy shoes?") shouldBe LastPurchaseIntent("shoe")
    }
    "'how much did I spend on maintenance?' -> spend intent (maintenance, 12mo)" in {
      NlQueryService.translate("How much did I spend on maintenance?") shouldBe SpendIntent(Some("maintenance"), 12)
    }
    "'what's due this week?' -> due-soon intent (7 days)" in {
      NlQueryService.translate("What's due this week?") shouldBe DueSoonIntent(7)
    }
    "'where is my royal oak?' -> where-is intent" in {
      NlQueryService.translate("Where is my Royal Oak?") shouldBe WhereIsIntent("royal oak")
    }
    "'how much are my watches worth?' -> category-value (watches, not the whole portfolio)" in {
      NlQueryService.translate("How much are my watches worth?") shouldBe CategoryValueIntent("watch")
    }
    "'what's my registry worth?' (no category named) -> value-by-category breakdown" in {
      NlQueryService.translate("What's my registry worth?") shouldBe ValueByCategoryIntent()
    }
    "'what vehicles do I own?' -> list(vehicle)" in {
      NlQueryService.translate("What vehicles do I own?") shouldBe ListIntent(Some("vehicle"))
    }
    "'list my watches' -> list(watch)" in {
      NlQueryService.translate("list my watches") shouldBe ListIntent(Some("watch"))
    }
    "an unrecognised prompt is Unknown" in {
      NlQueryService.translate("tell me a joke") shouldBe Unknown("tell me a joke")
    }
    "'when is my car next due a service?' -> service-due(car), NOT due-soon" in {
      NlQueryService.translate("When is my car next due a service?") shouldBe ServiceDueIntent("car")
    }
    "'how much is my car insurance for my Mercedes?' -> insurance(mercedes), NOT spend" in {
      NlQueryService.translate("How much is my car insurance for my Mercedes?") shouldBe InsuranceAmountIntent(
        "mercedes"
      )
    }
    "'how much did I spend on insurance?' stays a spend intent (premium spend, not asset cover)" in {
      NlQueryService.translate("How much did I spend on insurance?") shouldBe SpendIntent(Some("insurance"), 12)
    }
    "'when was the housekeeper last in?' -> last-activity(housekeeper)" in {
      NlQueryService.translate("When was the housekeeper last in?") shouldBe LastActivityIntent("housekeeper")
    }
    "guarded task action intent extracts title, due date, and high priority for boiler" in {
      NlQueryService.translate("Create a task to service the Wardian boiler next Friday") match {
        case ProposeTaskIntent(title, dueOn, priority) =>
          title.toLowerCase should include("service the wardian boiler")
          dueOn shouldBe defined
          dueOn.get.isAfter(LocalDate.now().minusDays(1)) shouldBe true
          priority shouldBe "high"
        case other => fail(s"Expected ProposeTaskIntent, got $other")
      }
    }
    "guarded list-item action intent extracts item, quantity, and list hint" in {
      NlQueryService.translate("Add sparkling water to the Waitrose list") shouldBe
        ProposeListItemIntent("sparkling water", 1, "Waitrose")
      NlQueryService.translate("Add 3 cases of San Pellegrino to the Harrods shopping list") shouldBe
        ProposeListItemIntent("San Pellegrino", 3, "Harrods")
    }
    "forbidden money-movement prompt is classified as ForbiddenMutationIntent" in {
      NlQueryService.translate("Transfer £10,000 to Coutts") shouldBe a[ForbiddenMutationIntent]
    }
  }
  "subject" - {
    "takes the noun after the last my/the marker, up to a stopword" in {
      NlQueryService.subject("when is my car next due a service") shouldBe "car"
      NlQueryService.subject("how much is my car insurance for my mercedes") shouldBe "mercedes"
      NlQueryService.subject("when was the housekeeper last in") shouldBe "housekeeper"
    }
  }
  "stem" - {
    "loosens a role-noun to match its activity title" in {
      NlQueryService.stem("housekeeper") shouldBe "housekeep"
      NlQueryService.stem("gardener") shouldBe "garden"
      NlQueryService.stem("personal trainer") shouldBe "train"
    }
  }
  "HashedSemanticEmbeddingProvider" - {
    "produces L2-normalized 128-dim vectors with strong cosine similarity on domain paraphrases" in {
      val vBoiler = HashedSemanticEmbeddingProvider.embedSync("boiler heating check")
      val vFurnace = HashedSemanticEmbeddingProvider.embedSync("gas furnace radiator inspection")
      val vWine = HashedSemanticEmbeddingProvider.embedSync("burgundy cellar vintage bottle")

      vBoiler should have size 128
      val norm = math.sqrt(vBoiler.map(x => x * x).sum)
      norm shouldBe (1.0 +- 1e-6)

      val relatedSim = EmbeddingProvider.cosineSimilarity(vBoiler, vFurnace)
      val unrelatedSim = EmbeddingProvider.cosineSimilarity(vBoiler, vWine)
      relatedSim should be > 0.45
      relatedSim should be > (unrelatedSim + 0.30)
    }
  }
  "DocumentBodyExtractor" - {
    "strips HTML scripts/styles/tags and decodes entities" in {
      val html =
        "<html><script>bad()</script><body><h2>Lease</h2><p>Rent &pound;4,200 &amp; service charge</p></body></html>"
      val out = DocumentBodyExtractor.extract("lease.html", Some("text/html"), html.getBytes(StandardCharsets.UTF_8))
      out shouldBe Some("Lease Rent £4,200 & service charge")
    }
    "extracts text from uncompressed PDF BT...ET operators" in {
      val pdf =
        "%PDF-1.4\n1 0 obj << /Length 44 >>\nstream\nBT /F1 12 Tf (Wardian Boiler Manual) Tj ET\nendstream\n%%EOF"
      val out =
        DocumentBodyExtractor.extract("manual.pdf", Some("application/pdf"), pdf.getBytes(StandardCharsets.ISO_8859_1))
      out shouldBe Some("Wardian Boiler Manual")
    }
  }
}
