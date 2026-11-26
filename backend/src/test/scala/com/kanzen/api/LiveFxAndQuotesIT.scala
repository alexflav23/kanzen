package com.kanzen.api

import cats.effect.{IO, Resource}
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.fx.{HttpEcbFxProvider, MarketCalendar}
import com.kanzen.identity.UserRepo
import com.kanzen.tenant.TenantRepo
import com.kanzen.wealth.HttpMarketQuoteProvider
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import doobie.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._

/** Issue #16 — Live ECB XML/JSON FX backfill, cross-rate triangulation, TTL caching, 429 retry, UK/EU/US calendar-aware
  * freshness (`fresh | weekend_carry | stale | unavailable`), historical reproducibility, live HTTP market quotes, and
  * Principal-only tenant-isolated FX & security price overrides.
  */
object LiveFxAndQuotesIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor
  override def maxParallelism = 1

  private val ecbHistXml: String =
    """<?xml version="1.0" encoding="UTF-8"?>
      |<gesmes:Envelope xmlns:gesmes="http://www.gesmes.org/xml/2002-08-01" xmlns="http://www.ecb.int/vocabulary/2002-08-01/eurofxref">
      |  <Cube>
      |    <Cube time="2026-11-27">
      |      <Cube currency="GBP" rate="0.8400"/>
      |      <Cube currency="USD" rate="1.0500"/>
      |      <Cube currency="SGD" rate="1.4000"/>
      |      <Cube currency="CHF" rate="0.9240"/>
      |    </Cube>
      |    <Cube time="2026-10-15">
      |      <Cube currency="GBP" rate="0.8600"/>
      |      <Cube currency="USD" rate="1.0750"/>
      |      <Cube currency="SGD" rate="1.4300"/>
      |      <Cube currency="CHF" rate="0.9460"/>
      |    </Cube>
      |  </Cube>
      |</gesmes:Envelope>""".stripMargin

  private def withFeedsServer[A](run: (String, AtomicInteger, AtomicInteger) => IO[A]): IO[A] = {
    val ecbHits = new AtomicInteger(0)
    val quoteHits = new AtomicInteger(0)
    val rateLimitFirst = new AtomicInteger(1)
    val acquire = IO.blocking {
      val srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      srv.createContext(
        "/eurofxref-hist-90d.xml",
        (ex: HttpExchange) => {
          ecbHits.incrementAndGet()
          if (rateLimitFirst.getAndDecrement() > 0) {
            val msg = "rate limited".getBytes(StandardCharsets.UTF_8)
            ex.getResponseHeaders.set("Retry-After", "0")
            ex.sendResponseHeaders(429, msg.length.toLong)
            ex.getResponseBody.write(msg)
            ex.getResponseBody.close()
          } else {
            val bytes = ecbHistXml.getBytes(StandardCharsets.UTF_8)
            ex.getResponseHeaders.set("Content-Type", "application/xml")
            ex.sendResponseHeaders(200, bytes.length.toLong)
            ex.getResponseBody.write(bytes)
            ex.getResponseBody.close()
          }
        }
      )
      srv.createContext(
        "/v1/quotes/",
        (ex: HttpExchange) => {
          quoteHits.incrementAndGet()
          val sym = ex.getRequestURI.getPath.stripPrefix("/v1/quotes/")
          if (sym.startsWith("UNLISTED")) {
            ex.sendResponseHeaders(404, -1L)
            ex.getResponseBody.close()
          } else {
            val json =
              s"""{"symbol":"$sym","price":"102.50","currency":"GBP","effectiveDate":"2026-11-27","provider":"lse_delayed"}"""
            val bytes = json.getBytes(StandardCharsets.UTF_8)
            ex.getResponseHeaders.set("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.length.toLong)
            ex.getResponseBody.write(bytes)
            ex.getResponseBody.close()
          }
        }
      )
      srv.start()
      srv
    }
    Resource
      .make(acquire)(srv => IO.blocking(srv.stop(0)))
      .use(srv => run(s"http://127.0.0.1:${srv.getAddress.getPort}", ecbHits, quoteHits))
  }

  private def mkActor(xa: Transactor[IO], role: String, prefix: String): IO[Principal] =
    for {
      tid <- TenantRepo.create(s"$prefix-${UUID.randomUUID().toString.take(8)}", s"Tenant $prefix").transact(xa)
      u <- UserRepo.createInTenant(s"Actor $prefix", s"$prefix-${tid.toString.take(6)}@fx.test", role, tid).transact(xa)
    } yield Principal(u.id, u.id.toString, u.email, role, None, tid)

  test("MarketCalendar classifies weekday fresh, weekend/Good Friday carry, stale, and unavailable accurately") { _ =>
    val fri = LocalDate.of(2026, 11, 27)
    val sat = LocalDate.of(2026, 11, 28)
    val sun = LocalDate.of(2026, 11, 29)
    val wedNext = LocalDate.of(2026, 12, 2)
    val goodFriday2026 = LocalDate.of(2026, 4, 3)
    val maundyThursday2026 = LocalDate.of(2026, 4, 2)

    IO.pure(
      expect.eql(MarketCalendar.Fresh, MarketCalendar.freshness(Some(fri), fri)) and
        expect.eql(MarketCalendar.WeekendCarry, MarketCalendar.freshness(Some(fri), sat)) and
        expect.eql(MarketCalendar.WeekendCarry, MarketCalendar.freshness(Some(fri), sun)) and
        expect.eql(MarketCalendar.WeekendCarry, MarketCalendar.freshness(Some(maundyThursday2026), goodFriday2026)) and
        expect.eql(MarketCalendar.Stale, MarketCalendar.freshness(Some(fri), wedNext)) and
        expect.eql(MarketCalendar.Unavailable, MarketCalendar.freshness(None, fri))
    )
  }

  test(
    "ECB 90d backfill, 429 retry + TTL cache, historical reproducibility, live quotes, and Principal-only tenant-isolated overrides"
  ) { xa =>
    withFeedsServer { (baseUrl, ecbHits, quoteHits) =>
      val ecb = new HttpEcbFxProvider(Some(baseUrl), cacheTtlMs = 60_000L, maxRetries = 2, retryBackoff = 10.millis)
      val quotesProvider =
        new HttpMarketQuoteProvider(Some(baseUrl), cacheTtlMs = 60_000L, maxRetries = 2, retryBackoff = 10.millis)

      for {
        pA <- mkActor(xa, "principal", "fxA")
        pB <- mkActor(xa, "principal", "fxB")
        mgrA <- UserRepo
          .createInTenant("Mgr A", s"mgr-${UUID.randomUUID().toString.take(6)}@fx.test", "manager", pA.tenantId)
          .transact(xa)
          .map(u => Principal(u.id, u.id.toString, u.email, "manager", None, pA.tenantId))

        // 1. Backfill 90d: retries initial 429, parses both 2026-10-15 and 2026-11-27 cubes, caches on second call
        ref1 <- Fx.refreshLive(xa, mgrA, Some(90), ecb).map(_.toOption.get)
        hitsAfterFirst = ecbHits.get() // 2 (1st 429 + 2nd 200)
        ref2 <- Fx.refreshLive(xa, pA, Some(90), ecb).map(_.toOption.get)
        hitsAfterCached = ecbHits.get() // unchanged because TTL cache served the cubes!

        // Triangulation check on 2026-11-27: EUR->GBP=0.84, EUR->USD=1.05 => 1 USD = 0.84 / 1.05 = 0.80 GBP
        convFri <- Fx
          .convert(xa, pA, Fx.ConvertReq(100_000L, "USD", "GBP", Some(LocalDate.of(2026, 11, 27))))
          .map(_.toOption.get)
        // Weekend carry check on Sunday 2026-11-29
        statusSun <- Fx.ratesStatus(xa, pA, Some(LocalDate.of(2026, 11, 29))).map(_.toOption.get)
        // Historical reproducibility check on 2026-10-20 (uses 2026-10-15: 0.86 / 1.075 = 0.80, stale because weekday > eff)
        convOct <- Fx
          .convert(xa, pA, Fx.ConvertReq(100_000L, "EUR", "GBP", Some(LocalDate.of(2026, 10, 20))))
          .map(_.toOption.get)
        // Before any seed/observation (2020-01-01) -> unavailable, never fabricated!
        status2020 <- Fx.ratesStatus(xa, pA, Some(LocalDate.of(2020, 1, 1))).map(_.toOption.get)

        // 2. Principal-only FX override: Manager gets 403; Principal A overrides USD->GBP on 2026-11-27; Tenant B unaffected
        mgrDeniedFxOv <- Fx.setOverride(
          xa,
          mgrA,
          Fx.CreateFxOverrideReq("USD", "GBP", 0.85, Some(LocalDate.of(2026, 11, 27)), "Manager attempt")
        )
        ovA <- Fx
          .setOverride(
            xa,
            pA,
            Fx.CreateFxOverrideReq("USD", "GBP", 0.85, Some(LocalDate.of(2026, 11, 27)), "Treasury forward contract")
          )
          .map(_.toOption.get)
        convAfterOvA <- Fx
          .convert(xa, pA, Fx.ConvertReq(100_000L, "USD", "GBP", Some(LocalDate.of(2026, 11, 27))))
          .map(_.toOption.get)
        convTenantB <- Fx
          .convert(xa, pB, Fx.ConvertReq(100_000L, "USD", "GBP", Some(LocalDate.of(2026, 11, 27))))
          .map(_.toOption.get)

        // 3. Live market quotes + unlisted unavailable + Principal-only security price override isolated per tenant
        entA <- Wealth
          .createEntity(xa, pA, Wealth.CreateEntityReq("A Portfolio", "individual", None, Some("GBP"), None))
          .map(_.toOption.get)
        entB <- Wealth
          .createEntity(xa, pB, Wealth.CreateEntityReq("B Portfolio", "individual", None, Some("GBP"), None))
          .map(_.toOption.get)
        unlistedSec <- Investments
          .createSecurity(
            xa,
            pA,
            Investments.CreateSecurityReq(
              s"UNLISTED-${UUID.randomUUID().toString.take(4)}",
              "Private Note",
              Some("GBP"),
              Some("private")
            )
          )
          .map(_.toOption.get)
        vwrlId = UUID.fromString("41000000-0000-0000-0000-000000000001")
        _ <- Investments
          .buy(xa, pA, Investments.BuyReq(entA.id, vwrlId, 10.0, 95_000L, Some(LocalDate.of(2026, 11, 1))))
          .map(_.toOption.get)
        _ <- Investments
          .buy(xa, pB, Investments.BuyReq(entB.id, vwrlId, 10.0, 95_000L, Some(LocalDate.of(2026, 11, 1))))
          .map(_.toOption.get)
        _ <- Investments
          .buy(xa, pA, Investments.BuyReq(entA.id, unlistedSec.id, 5.0, 50_000L, Some(LocalDate.of(2026, 11, 1))))
          .map(_.toOption.get)

        qRef1 <- Investments.refreshQuotes(xa, pA, quotesProvider).map(_.toOption.get)
        qHits1 = quoteHits.get()
        _ <- Investments.refreshQuotes(xa, pA, quotesProvider).map(_.toOption.get)
        qHitsCached = quoteHits.get()

        // Manager denied security price override
        mgrDeniedPriceOv <- Investments.setPriceOverride(
          xa,
          mgrA,
          vwrlId,
          Investments.PriceOverrideReq(11_000L, Some(LocalDate.of(2026, 11, 27)), "Unauthorized")
        )
        // Principal A sets override 11000 (£110.00) on 2026-11-27
        _ <- Investments
          .setPriceOverride(
            xa,
            pA,
            vwrlId,
            Investments.PriceOverrideReq(11_000L, Some(LocalDate.of(2026, 11, 27)), "Audited year-end broker statement")
          )
          .map(_.toOption.get)

        holdingsA <- Investments
          .holdings(xa, pA, Some(entA.id), Some(LocalDate.of(2026, 11, 28)))
          .map(_.toOption.get)
        holdingsB <- Investments
          .holdings(xa, pB, Some(entB.id), Some(LocalDate.of(2026, 11, 28)))
          .map(_.toOption.get)
      } yield {
        val usdSun = statusSun.rates.find(_.baseCurrency == "USD").get
        val vwrlA = holdingsA.find(_.securityId == vwrlId).get
        val unlistedHoldingA = holdingsA.find(_.securityId == unlistedSec.id).get
        val vwrlB = holdingsB.find(_.securityId == vwrlId).get

        expect(ref1.daysBackfilled == 2 && ref1.updated >= 8) and
          expect(hitsAfterFirst == 2 && hitsAfterCached == 2) and
          expect(ref2.daysBackfilled == 2) and
          expect(math.abs(convFri.rate - 0.80) < 1e-6 && convFri.convertedMinor == 80_000L) and
          expect(convFri.freshness == MarketCalendar.Fresh && convFri.provider.contains("ecb")) and
          expect(usdSun.freshness == MarketCalendar.WeekendCarry) and
          expect(math.abs(convOct.rate - 0.86) < 1e-6 && convOct.freshness == MarketCalendar.Stale) and
          expect(status2020.rates.forall(r => r.rate.isEmpty && r.freshness == MarketCalendar.Unavailable)) and
          expect(mgrDeniedFxOv.left.exists(_._1.code == 403)) and
          expect(ovA.rate == 0.85) and
          expect(convAfterOvA.convertedMinor == 85_000L && convAfterOvA.isOverride) and
          expect(convTenantB.convertedMinor == 80_000L && !convTenantB.isOverride) and
          expect(qRef1.updated >= 1 && qHits1 == qHitsCached) and
          expect(mgrDeniedPriceOv.left.exists(_._1.code == 403)) and
          expect(
            vwrlA.marketValueMinor == 110_000L && vwrlA.isOverride && vwrlA.freshness == MarketCalendar.WeekendCarry
          ) and
          expect(unlistedHoldingA.priceMinor.isEmpty && unlistedHoldingA.freshness == MarketCalendar.Unavailable) and
          expect(vwrlB.marketValueMinor == 102_500L && !vwrlB.isOverride)
      }
    }
  }
}
