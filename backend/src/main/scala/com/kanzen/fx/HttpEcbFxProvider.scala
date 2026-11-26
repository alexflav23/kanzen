package com.kanzen.fx

import cats.effect.IO
import cats.syntax.all._
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json

import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.time.{Duration, Instant, LocalDate, ZoneOffset}
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import scala.concurrent.duration._
import scala.util.Try

/** Issue #16 — Live European Central Bank (ECB) reference-rate provider (`eurofxref-daily.xml` +
  * `eurofxref-hist-90d.xml`, plus JSON feed support) with accurate EUR cross-rate triangulation, bounded TTL caching,
  * rate-limit/5xx retries, and 90-day historical backfill.
  */
sealed trait FxProviderError extends Exception {
  def message: String
  override def getMessage: String = message
}
object FxProviderError {
  final case class RateLimited(message: String) extends FxProviderError
  final case class ProviderUnavailable(message: String) extends FxProviderError
  final case class MalformedFeed(message: String) extends FxProviderError
}

/** One ECB daily cube: 1 EUR = `eurRates(ccy)` units of `ccy` (with `"EUR" -> 1.0`). */
final case class EcbDailyCube(effectiveDate: LocalDate, eurRates: Map[String, Double]) {
  def triangulate(base: String, quote: String): Option[Double] = {
    val b = base.trim.toUpperCase
    val q = quote.trim.toUpperCase
    if (b == q) Some(1.0)
    else
      for {
        eurToBase <- eurRates.get(b) if eurToBase > 0.0
        eurToQuote <- eurRates.get(q) if eurToQuote > 0.0
      } yield eurToQuote / eurToBase
  }
}

final case class FxRefreshSummary(
    updated: Int,
    daysBackfilled: Int,
    provider: String,
    observedAt: Instant
)

trait LiveFxProvider {
  def providerName: String
  def fetchCubes(backfillDays: Int): IO[Either[FxProviderError, List[EcbDailyCube]]]
}

final class HttpEcbFxProvider(
    baseUrlOpt: Option[String],
    cacheTtlMs: Long = 15L * 60L * 1000L,
    maxRetries: Int = 2,
    retryBackoff: FiniteDuration = 40.millis,
    requestTimeout: Duration = Duration.ofSeconds(12)
) extends LiveFxProvider
    with FxRateSource {

  override val providerName: String = "ecb"

  private final case class CacheEntry(key: String, expiresAtEpochMs: Long, cubes: List[EcbDailyCube])
  private val cacheRef = new AtomicReference[Map[String, CacheEntry]](Map.empty)

  private lazy val httpClient: HttpClient =
    HttpClient.newBuilder().connectTimeout(requestTimeout).build()

  def clearCache(): Unit = cacheRef.set(Map.empty)

  private def sendWithRetry(req: HttpRequest, attempt: Int = 0): IO[Either[FxProviderError, HttpResponse[String]]] =
    IO.blocking(httpClient.send(req, HttpResponse.BodyHandlers.ofString())).attempt.flatMap {
      case Left(ex) =>
        if (attempt < maxRetries)
          IO.sleep(retryBackoff * (attempt + 1).toLong) *> sendWithRetry(req, attempt + 1)
        else
          IO.pure(Left(FxProviderError.ProviderUnavailable(s"ECB feed unreachable: ${ex.getMessage}")))
      case Right(resp) =>
        val code = resp.statusCode()
        if (code == 429) {
          if (attempt < maxRetries) {
            val retryAfterMs = resp
              .headers()
              .firstValue("Retry-After")
              .toScala
              .flatMap(s => Try(s.trim.toLong * 1000L).toOption)
              .map(ms => math.min(ms, 250L))
              .getOrElse(retryBackoff.toMillis * (attempt + 1).toLong)
            IO.sleep(retryAfterMs.millis) *> sendWithRetry(req, attempt + 1)
          } else IO.pure(Left(FxProviderError.RateLimited("ECB feed rate-limited (HTTP 429)")))
        } else if (code >= 500) {
          if (attempt < maxRetries)
            IO.sleep(retryBackoff * (attempt + 1).toLong) *> sendWithRetry(req, attempt + 1)
          else IO.pure(Left(FxProviderError.ProviderUnavailable(s"ECB feed HTTP $code")))
        } else if (code >= 400) {
          IO.pure(Left(FxProviderError.ProviderUnavailable(s"ECB feed HTTP $code")))
        } else {
          IO.pure(Right(resp))
        }
    }

  override def fetchCubes(backfillDays: Int): IO[Either[FxProviderError, List[EcbDailyCube]]] = {
    val clampedDays = math.max(1, math.min(backfillDays, 365))
    baseUrlOpt.map(_.trim).filter(_.nonEmpty) match {
      case None =>
        IO.realTimeInstant.map { now =>
          val today = now.atZone(ZoneOffset.UTC).toLocalDate
          val dates = (0 until clampedDays)
            .map(i => today.minusDays(i.toLong))
            .filter(MarketCalendar.isMarketBusinessDay)
            .toList
          val effectiveDates =
            if (dates.nonEmpty) dates else List(MarketCalendar.latestMarketBusinessDayOnOrBefore(today))
          val supported = List("GBP", "USD", "SGD", "CHF", "JPY", "AUD")
          val cubes = effectiveDates.map { d =>
            val rates = supported.map(ccy => ccy -> StubFxRates.rateFor("EUR", ccy, d)).toMap + ("EUR" -> 1.0)
            EcbDailyCube(d, rates)
          }
          Right(cubes)
        }
      case Some(rawBase) =>
        val feedFile = if (clampedDays > 1) "eurofxref-hist-90d.xml" else "eurofxref-daily.xml"
        val cacheKey = if (clampedDays > 1) "hist90d" else "daily"
        IO.realTimeInstant.flatMap { now =>
          val nowMs = now.toEpochMilli
          cacheRef.get().get(cacheKey).filter(_.expiresAtEpochMs > nowMs) match {
            case Some(hit) =>
              val cutoff = now.atZone(ZoneOffset.UTC).toLocalDate.minusDays(clampedDays.toLong)
              val filtered = if (clampedDays > 1) hit.cubes.filter(!_.effectiveDate.isBefore(cutoff)) else hit.cubes
              IO.pure(Right(if (filtered.nonEmpty) filtered else hit.cubes))
            case None =>
              val url = s"${rawBase.stripSuffix("/")}/$feedFile"
              val req = HttpRequest
                .newBuilder()
                .uri(URI.create(url))
                .timeout(requestTimeout)
                .header("Accept", "application/xml, text/xml, application/json")
                .GET()
                .build()
              sendWithRetry(req).map(_.flatMap { resp =>
                HttpEcbFxProvider.parseFeed(resp.body()).map { parsed =>
                  if (cacheTtlMs > 0L) {
                    cacheRef.updateAndGet(m => m.updated(cacheKey, CacheEntry(cacheKey, nowMs + cacheTtlMs, parsed)))
                  }
                  val cutoff = now.atZone(ZoneOffset.UTC).toLocalDate.minusDays(clampedDays.toLong)
                  val filtered = if (clampedDays > 1) parsed.filter(!_.effectiveDate.isBefore(cutoff)) else parsed
                  if (filtered.nonEmpty) filtered else parsed
                }
              })
          }
        }
    }
  }

  override def rate(base: String, quote: String): IO[Option[Double]] =
    fetchCubes(1).map {
      case Right(cubes) =>
        cubes.sortBy(_.effectiveDate)(Ordering[LocalDate].reverse).headOption.flatMap(_.triangulate(base, quote))
      case Left(_) => None
    }

  private implicit class OptionalOps[A](private val opt: java.util.Optional[A]) {
    def toScala: Option[A] = if (opt.isPresent) Some(opt.get()) else None
  }
}

object HttpEcbFxProvider {

  def fromEnv(): HttpEcbFxProvider = {
    val base = sys.env
      .get("KANZEN_ECB_BASE_URL")
      .orElse(sys.props.get("kanzen.ecb.base-url"))
      .map(_.trim)
      .filter(_.nonEmpty)
    new HttpEcbFxProvider(base)
  }

  /** Parse either official ECB `gesmes:Envelope` XML (`<Cube time="..."><Cube currency="..." rate="..."/></Cube>`) or
    * JSON (`{"rates": {"2026-11-26": {"GBP": 0.85, "USD": 1.06}}}` / `{"date": "2026-11-26", "rates": {...}}`).
    */
  def parseFeed(raw: String): Either[FxProviderError, List[EcbDailyCube]] = {
    val trimmed = raw.trim
    if (trimmed.isEmpty) Left(FxProviderError.MalformedFeed("Empty ECB feed payload"))
    else if (trimmed.startsWith("{")) parseJsonFeed(trimmed)
    else parseXmlFeed(trimmed)
  }

  def parseJsonFeed(raw: String): Either[FxProviderError, List[EcbDailyCube]] =
    io.circe.parser.parse(raw) match {
      case Left(err) => Left(FxProviderError.MalformedFeed(s"Malformed FX JSON: ${err.message}"))
      case Right(json) =>
        val hc = json.hcursor
        val singleDateOpt = hc.get[String]("date").toOption.flatMap(s => Try(LocalDate.parse(s.trim)).toOption)
        singleDateOpt match {
          case Some(day) =>
            hc.downField("rates").as[Map[String, Double]] match {
              case Left(e) => Left(FxProviderError.MalformedFeed(s"Invalid rates map: ${e.message}"))
              case Right(m) =>
                val norm = m.map { case (k, v) => k.trim.toUpperCase -> v }.filter(_._2 > 0.0) + ("EUR" -> 1.0)
                Right(List(EcbDailyCube(day, norm)))
            }
          case None =>
            hc.downField("rates").as[Map[String, Map[String, Double]]] match {
              case Left(e) => Left(FxProviderError.MalformedFeed(s"Invalid historical rates JSON: ${e.message}"))
              case Right(byDate) =>
                val cubes = byDate.toList.flatMap { case (dStr, m) =>
                  Try(LocalDate.parse(dStr.trim)).toOption.map { d =>
                    val norm = m.map { case (k, v) => k.trim.toUpperCase -> v }.filter(_._2 > 0.0) + ("EUR" -> 1.0)
                    EcbDailyCube(d, norm)
                  }
                }
                if (cubes.isEmpty) Left(FxProviderError.MalformedFeed("No dated FX cubes in JSON"))
                else Right(cubes.sortBy(_.effectiveDate)(Ordering[LocalDate].reverse))
            }
        }
    }

  def parseXmlFeed(raw: String): Either[FxProviderError, List[EcbDailyCube]] =
    Try {
      val dbf = DocumentBuilderFactory.newInstance()
      dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
      dbf.setFeature("http://xml.org/sax/features/external-general-entities", false)
      dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
      dbf.setXIncludeAware(false)
      dbf.setExpandEntityReferences(false)
      dbf.setNamespaceAware(true)

      val doc = dbf.newDocumentBuilder().parse(new ByteArrayInputStream(raw.getBytes(StandardCharsets.UTF_8)))
      val nodes = doc.getElementsByTagNameNS("*", "Cube")
      val usedNodes = if (nodes.getLength > 0) nodes else doc.getElementsByTagName("Cube")

      val cubes = scala.collection.mutable.ListBuffer.empty[EcbDailyCube]
      var i = 0
      while (i < usedNodes.getLength) {
        usedNodes.item(i) match {
          case el: Element if el.hasAttribute("time") =>
            val timeStr = el.getAttribute("time").trim
            Try(LocalDate.parse(timeStr)).toOption.foreach { day =>
              val children = el.getChildNodes
              val mapBuilder = scala.collection.mutable.Map[String, Double]("EUR" -> 1.0)
              var j = 0
              while (j < children.getLength) {
                children.item(j) match {
                  case child: Element if child.hasAttribute("currency") && child.hasAttribute("rate") =>
                    val ccy = child.getAttribute("currency").trim.toUpperCase
                    Try(child.getAttribute("rate").trim.toDouble).toOption.filter(_ > 0.0).foreach { r =>
                      if (ccy.length == 3) mapBuilder.put(ccy, r)
                    }
                  case _ => ()
                }
                j += 1
              }
              if (mapBuilder.size > 1) {
                cubes += EcbDailyCube(day, mapBuilder.toMap)
              }
            }
          case _ => ()
        }
        i += 1
      }
      cubes.toList.sortBy(_.effectiveDate)(Ordering[LocalDate].reverse)
    }.toEither.left
      .map(ex => FxProviderError.MalformedFeed(s"Malformed ECB XML: ${ex.getMessage}"))
      .flatMap { cs =>
        if (cs.isEmpty) Left(FxProviderError.MalformedFeed("No dated <Cube time='...'> entries found in ECB XML"))
        else Right(cs)
      }

  /** Persist daily or historical cubes across all active currencies in `currencies` against reporting base (`GBP`),
    * storing both `(ccy, GBP)` and `(GBP, ccy)` with `provider`, `observed_at`, and `effective_date`.
    */
  def refreshAndBackfill(
      xa: Transactor[IO],
      provider: LiveFxProvider,
      backfillDays: Int = 1
  ): IO[Either[FxProviderError, FxRefreshSummary]] =
    for {
      now <- IO.realTimeInstant
      ccys <- FxRepo.currencies.transact(xa)
      cubesEither <- provider.fetchCubes(backfillDays)
      res <- cubesEither match {
        case Left(err) => IO.pure(Left(err))
        case Right(cubes) =>
          val base = FxService.Base
          val nonBase = ccys.map(_.code).filter(_ != base)
          val writes = for {
            cube <- cubes
            ccy <- nonBase
            ccyToBase <- cube.triangulate(ccy, base).toList
            baseToCcy <- cube.triangulate(base, ccy).toList
          } yield for {
            _ <- FxRepo.upsertObservation(ccy, base, ccyToBase, cube.effectiveDate, now, provider.providerName)
            _ <- FxRepo.upsertObservation(base, ccy, baseToCcy, cube.effectiveDate, now, provider.providerName)
          } yield 1
          writes.sequence.transact(xa).map { updatedCounts =>
            Right(
              FxRefreshSummary(
                updated = updatedCounts.sum,
                daysBackfilled = cubes.map(_.effectiveDate).distinct.size,
                provider = provider.providerName,
                observedAt = now
              )
            )
          }
      }
    } yield res
}
