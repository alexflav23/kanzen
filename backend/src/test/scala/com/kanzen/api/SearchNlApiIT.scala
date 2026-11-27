package com.kanzen.api

import cats.effect.IO
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.search.SearchRepo
import doobie.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.util.UUID

/** F28 / F32 / Issue #17 — Permission- and privacy-filtered hybrid search + citation-aware NL query with transparent
  * abstention and scoped Manager/Staff access.
  */
object SearchNlApiIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private val toby =
    Principal(UUID.fromString("10000000-0000-0000-0000-000000000001"), "t", "flavian@kanzen.local", "principal")
  private val lorna =
    Principal(UUID.fromString("10000000-0000-0000-0000-000000000002"), "l", "lorna@kanzen.local", "manager")
  private val marcia =
    Principal(UUID.fromString("10000000-0000-0000-0000-000000000003"), "m", "marcia@kanzen.local", "staff")

  test("F28 — search finds an indexed asset for the Principal but is stripped for Staff (no leak)") { xa =>
    for {
      _ <- SearchRepo.index("asset", UUID.randomUUID(), "Les Paul Standard", Some("Gibson guitar")).transact(xa)
      asPrin <- Search.search(xa, toby, "guitar").map(_.toOption.get)
      asStaff <- Search.search(xa, marcia, "guitar").map(_.toOption.get)
    } yield expect(asPrin.hits.exists(_.title == "Les Paul Standard")) and
      expect(!asStaff.hits.exists(_.entityType == "asset"))
  }

  test("F32/Bedrock — the intent parser is a swappable seam: a custom parser drives the (scope-filtered) exec") { xa =>
    val forced = new com.kanzen.nl.NlQueryService.IntentParser {
      def parse(prompt: String): IO[com.kanzen.nl.NlQueryService.Intent] =
        IO.pure(com.kanzen.nl.NlQueryService.CountIntent("asset", None))
    }
    for {
      res <- NlQuery.query(xa, toby, "literally any prompt at all", forced).map(_.toOption.get)
      // Staff lack asset:view -> 403 even when forced to CountIntent("asset")
      denied <- NlQuery.query(xa, marcia, "how many assets", forced)
    } yield expect(res.intent == "count:asset") and expect(res.count.exists(_ >= 0L)) and
      expect(denied.left.exists(_._1.code == 403))
  }

  test(
    "F32/#17 — NL count + last-purchase intents resolve read-only with citations; ungrounded gibberish abstains transparently"
  ) { xa =>
    for {
      count <- NlQuery.query(xa, toby, "how many assets do I have").map(_.toOption.get)
      last <- NlQuery.query(xa, toby, "when did I last buy a watch").map(_.toOption.get)
      huh <- NlQuery.query(xa, toby, "make me a sandwich").map(_.toOption.get)
    } yield expect(count.intent.startsWith("count")) and expect(count.count.exists(_ >= 0L)) and
      expect(!count.abstained) and
      expect(last.intent == "last_purchase") and
      expect(huh.abstained) and
      expect(huh.citations.isEmpty) and
      expect(huh.answer.contains("couldn't find grounded household records"))
  }

  test("F32 — broadened intents: spend (finance), due-soon (household), where-is + value (registry depth)") { xa =>
    for {
      spend <- NlQuery.query(xa, toby, "how much did I spend on maintenance this year").map(_.toOption.get)
      due <- NlQuery.query(xa, toby, "what's due this week").map(_.toOption.get)
      worth <- NlQuery.query(xa, toby, "what's my registry worth").map(_.toOption.get)
      watches <- NlQuery.query(xa, toby, "how much are my watches worth").map(_.toOption.get)
      where <- NlQuery.query(xa, toby, "where is my Royal Oak").map(_.toOption.get)
    } yield expect(spend.intent == "spend") and expect(spend.answer.contains("£")) and
      expect(due.intent == "due_soon") and expect(due.count.exists(_ >= 0L)) and
      expect(worth.intent == "value_by_category") and
      expect(watches.intent == "category_value") and expect(watches.answer.toLowerCase.contains("watch")) and
      expect(where.intent == "where_is") and expect(where.answer.contains("Royal Oak")) and
      expect(where.citations.exists(_.title.contains("Royal Oak")))
  }

  test("F32 NL-2b — crisp single-fact intents resolve against the seed (service · insurance cover · last-in)") { xa =>
    for {
      service <- NlQuery.query(xa, toby, "when is my car next due a service").map(_.toOption.get)
      insure <- NlQuery.query(xa, toby, "how much is my car insurance").map(_.toOption.get)
      lastIn <- NlQuery.query(xa, toby, "when was the housekeeper last in").map(_.toOption.get)
    } yield expect(service.intent == "service_due") and expect(service.answer.toLowerCase.contains("service")) and
      expect(service.answer.contains("Range Rover")) and
      expect(insure.intent == "insurance") and expect(insure.answer.contains("Hiscox")) and
      expect(insure.answer.contains("£")) and
      expect(lastIn.intent == "last_activity") and expect(lastIn.answer.contains("Housekeeping"))
  }

  test("F32 — 'what vehicles do I own' returns a formatted list (items) + asset citations") { xa =>
    NlQuery.query(xa, toby, "what vehicles do I own").map(_.toOption.get).map { r =>
      expect(r.intent == "list") and expect(r.items.nonEmpty) and
        expect(r.items.exists(_.title.contains("Range Rover"))) and
        expect(r.citations.exists(_.title.contains("Range Rover"))) and
        expect(r.answer.toLowerCase.contains("you own"))
    }
  }

  test(
    "#17 — Scoped Manager can query operational spend/assets, but valuation & insurance cover remain Principal-only (403)"
  ) { xa =>
    for {
      mgrSpend <- NlQuery.query(xa, lorna, "how much did I spend on maintenance this year")
      mgrWorthDenied <- NlQuery.query(xa, lorna, "what's my registry worth")
      mgrInsDenied <- NlQuery.query(xa, lorna, "how much is my car insurance")
    } yield expect(mgrSpend.exists(_.intent == "spend")) and
      expect(mgrWorthDenied.left.exists(_._1.code == 403)) and
      expect(mgrInsDenied.left.exists(_._1.code == 403))
  }

  test("#17 — Staff can run scoped operational due-soon queries, while asset registry & finance stay 403") { xa =>
    for {
      staffDue <- NlQuery.query(xa, marcia, "what's due this week")
      staffAssetsDenied <- NlQuery.query(xa, marcia, "how many assets")
      staffSpendDenied <- NlQuery.query(xa, marcia, "how much did I spend")
    } yield expect(staffDue.exists(_.intent == "due_soon")) and
      expect(staffAssetsDenied.left.exists(_._1.code == 403)) and
      expect(staffSpendDenied.left.exists(_._1.code == 403))
  }
}
