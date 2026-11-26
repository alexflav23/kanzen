package com.kanzen.wealth

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.bank.BankNormalizer
import com.kanzen.fx.MarketCalendar
import doobie.implicits._
import doobie.util.transactor.Transactor

import java.net.{URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.time.{Duration, Instant, LocalDate, ZoneOffset}
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration._
import scala.util.Try

/** F40 / #16 — Market quote seam + HTTP provider (`HttpMarketQuoteProvider`) with TTL caching, rate-limit/5xx retry,
  * effective-date metadata, and deterministic sandbox fallback (`StubQuoteSource`).
  */
sealed trait QuoteProviderError extends Exception {
  def message: String
  override def getMessage: String = message
}
object QuoteProviderError {
  final case class RateLimited(message: String) extends QuoteProviderError
  final case class ProviderUnavailable(message: String) extends QuoteProviderError
  final case class MalformedQuote(message: String) extends QuoteProviderError
}

final case class MarketQuoteObservation(
    symbol: String,
    priceMinor: Long,
    currency: Option[String],
    effectiveDate: LocalDate,
    observedAt: Instant,
    provider: String
)

trait QuoteSource {
  def providerName: String = "market"
  def quote(symbol: String): IO[Option[Long]]
  def quoteDetailed(symbol: String): IO[Either[QuoteProviderError, Option[MarketQuoteObservation]]] =
    IO.realTimeInstant.flatMap { now =>
      val today = now.atZone(ZoneOffset.UTC).toLocalDate
      val eff = MarketCalendar.latestMarketBusinessDayOnOrBefore(today)
      quote(symbol).map(opt => Right(opt.map(p => MarketQuoteObservation(symbol, p, None, eff, now, providerName))))
    }
}

/** Deterministic stand-in: a stable base per symbol nudged by the day-of-year, so prices look like they move day to day
  * but every run is reproducible (the tests pin the formula).
  */
object StubQuoteSource extends QuoteSource {
  override val providerName: String = "market"

  def priceFor(symbol: String, day: LocalDate): Long = {
    val base = 10_000L + (math.abs(symbol.hashCode.toLong) % 90_000L) // £100.00 … £999.99 (pence)
    val jitter = (day.getDayOfYear % 11) * 17L
    base + jitter
  }

  def quote(symbol: String): IO[Option[Long]] =
    IO.realTimeInstant.map(now => Some(priceFor(symbol, now.atZone(ZoneOffset.UTC).toLocalDate)))
}

/** Live HTTP market-quote client talking to a configurable JSON quotes endpoint (`GET {baseUrl}/v1/quotes/{symbol}`).
  * Falls back to [[StubQuoteSource]] when `baseUrlOpt` is unconfigured in local dev.
  */
final class HttpMarketQuoteProvider(
    baseUrlOpt: Option[String],
    apiKeyOpt: Option[String] = None,
    cacheTtlMs: Long = 10L * 60L * 1000L,
    maxRetries: Int = 2,
    retryBackoff: FiniteDuration = 40.millis,
    requestTimeout: Duration = Duration.ofSeconds(10)
) extends QuoteSource {

  override val providerName: String = "market_http"

  private final case class CacheItem(expiresAtMs: Long, obs: Option[MarketQuoteObservation])
  private val cacheRef = new AtomicReference[Map[String, CacheItem]](Map.empty)

  private lazy val httpClient: HttpClient =
    HttpClient.newBuilder().connectTimeout(requestTimeout).build()

  def clearCache(): Unit = cacheRef.set(Map.empty)

  private def sendWithRetry(req: HttpRequest, attempt: Int = 0): IO[Either[QuoteProviderError, HttpResponse[String]]] =
    IO.blocking(httpClient.send(req, HttpResponse.BodyHandlers.ofString())).attempt.flatMap {
      case Left(ex) =>
        if (attempt < maxRetries)
          IO.sleep(retryBackoff * (attempt + 1).toLong) *> sendWithRetry(req, attempt + 1)
        else
          IO.pure(Left(QuoteProviderError.ProviderUnavailable(s"Market quote feed unreachable: ${ex.getMessage}")))
      case Right(resp) =>
        val code = resp.statusCode()
        if (code == 429) {
          if (attempt < maxRetries)
            IO.sleep(retryBackoff * (attempt + 1).toLong) *> sendWithRetry(req, attempt + 1)
          else IO.pure(Left(QuoteProviderError.RateLimited("Market quote feed rate-limited (HTTP 429)")))
        } else if (code >= 500) {
          if (attempt < maxRetries)
            IO.sleep(retryBackoff * (attempt + 1).toLong) *> sendWithRetry(req, attempt + 1)
          else IO.pure(Left(QuoteProviderError.ProviderUnavailable(s"Market quote feed HTTP $code")))
        } else {
          IO.pure(Right(resp))
        }
    }

  override def quoteDetailed(symbol: String): IO[Either[QuoteProviderError, Option[MarketQuoteObservation]]] = {
    val cleanSym = symbol.trim.toUpperCase
    baseUrlOpt.map(_.trim).filter(_.nonEmpty) match {
      case None =>
        IO.realTimeInstant.map { now =>
          val today = now.atZone(ZoneOffset.UTC).toLocalDate
          val p = StubQuoteSource.priceFor(symbol, today)
          Right(Some(MarketQuoteObservation(cleanSym, p, None, today, now, "market")))
        }
      case Some(rawBase) =>
        IO.realTimeInstant.flatMap { now =>
          val nowMs = now.toEpochMilli
          cacheRef.get().get(cleanSym).filter(_.expiresAtMs > nowMs) match {
            case Some(hit) => IO.pure(Right(hit.obs))
            case None =>
              val encoded = URLEncoder.encode(cleanSym, StandardCharsets.UTF_8.name())
              val url = s"${rawBase.stripSuffix("/")}/v1/quotes/$encoded"
              val builder = HttpRequest
                .newBuilder()
                .uri(URI.create(url))
                .timeout(requestTimeout)
                .header("Accept", "application/json")
                .GET()
              val req =
                apiKeyOpt.filter(_.nonEmpty).fold(builder)(k => builder.header("Authorization", s"Bearer $k")).build()
              sendWithRetry(req).map(_.flatMap { resp =>
                if (resp.statusCode() == 404) {
                  if (cacheTtlMs > 0L) cacheRef.updateAndGet(_.updated(cleanSym, CacheItem(nowMs + cacheTtlMs, None)))
                  Right(None)
                } else if (resp.statusCode() >= 400) {
                  Left(QuoteProviderError.ProviderUnavailable(s"Market quote HTTP ${resp.statusCode()}"))
                } else {
                  parseQuoteJson(cleanSym, resp.body(), now).map { obsOpt =>
                    if (cacheTtlMs > 0L)
                      cacheRef.updateAndGet(_.updated(cleanSym, CacheItem(nowMs + cacheTtlMs, obsOpt)))
                    obsOpt
                  }
                }
              })
          }
        }
    }
  }

  private def parseQuoteJson(
      symbol: String,
      body: String,
      observedAt: Instant
  ): Either[QuoteProviderError, Option[MarketQuoteObservation]] =
    io.circe.parser.parse(body) match {
      case Left(err) => Left(QuoteProviderError.MalformedQuote(s"Malformed quote JSON: ${err.message}"))
      case Right(json) =>
        val hc = json.hcursor
        if (hc.get[Boolean]("unavailable").getOrElse(false)) Right(None)
        else {
          val minorOpt = hc
            .get[Long]("priceMinor")
            .toOption
            .orElse(hc.get[String]("price").toOption.flatMap(s => BankNormalizer.parseDecimalToMinor(s).toOption))
          minorOpt match {
            case None => Left(QuoteProviderError.MalformedQuote(s"Quote for $symbol missing priceMinor / price"))
            case Some(pm) if pm < 0L => Left(QuoteProviderError.MalformedQuote(s"Negative quote for $symbol"))
            case Some(pm) =>
              val today = observedAt.atZone(ZoneOffset.UTC).toLocalDate
              val eff = hc
                .get[String]("effectiveDate")
                .orElse(hc.get[String]("asOf"))
                .toOption
                .flatMap(s => Try(LocalDate.parse(s.trim)).toOption)
                .getOrElse(MarketCalendar.latestMarketBusinessDayOnOrBefore(today))
              val ccy = hc.get[String]("currency").toOption.map(_.trim.toUpperCase).filter(_.length == 3)
              val prov = hc.get[String]("provider").toOption.filter(_.nonEmpty).getOrElse(providerName)
              Right(Some(MarketQuoteObservation(symbol, pm, ccy, eff, observedAt, prov)))
          }
        }
    }

  override def quote(symbol: String): IO[Option[Long]] =
    quoteDetailed(symbol).map(_.toOption.flatten.map(_.priceMinor))
}

object HttpMarketQuoteProvider {
  def fromEnv(): HttpMarketQuoteProvider = {
    val base = sys.env
      .get("KANZEN_MARKET_QUOTE_BASE_URL")
      .orElse(sys.props.get("kanzen.quotes.base-url"))
      .map(_.trim)
      .filter(_.nonEmpty)
    val key = sys.env
      .get("KANZEN_MARKET_QUOTE_API_KEY")
      .orElse(sys.props.get("kanzen.quotes.api-key"))
      .map(_.trim)
      .filter(_.nonEmpty)
    new HttpMarketQuoteProvider(base, key)
  }
}

/** Refresh every security's price through the [[QuoteSource]] seam, recording provenance metadata (`provider`,
  * `observed_at`, `effective_date`).
  */
object QuoteRefresher {
  def refreshAll(xa: Transactor[IO], src: QuoteSource): IO[Int] =
    if (src eq StubQuoteSource) {
      InvestmentRepo.securities.transact(xa).flatMap { secs =>
        val today = LocalDate.now()
        secs
          .traverse { s =>
            src.quote(s.symbol).flatMap {
              case Some(price) => InvestmentRepo.setPrice(s.id, price, today, "market").transact(xa).as(1)
              case None => IO.pure(0)
            }
          }
          .map(_.sum)
      }
    } else {
      refreshAllDetailed(xa, src).map(_.getOrElse(0))
    }

  def refreshAllDetailed(xa: Transactor[IO], src: QuoteSource): IO[Either[QuoteProviderError, Int]] =
    InvestmentRepo.securities.transact(xa).flatMap { secs =>
      secs
        .traverse { s =>
          src.quoteDetailed(s.symbol).flatMap {
            case Left(err) => IO.pure(Left(err): Either[QuoteProviderError, Int])
            case Right(Some(obs)) =>
              InvestmentRepo
                .upsertPriceObservation(s.id, obs.priceMinor, obs.effectiveDate, obs.observedAt, obs.provider, "market")
                .transact(xa)
                .as(Right(1): Either[QuoteProviderError, Int])
            case Right(None) =>
              IO.pure(Right(0): Either[QuoteProviderError, Int])
          }
        }
        .map(_.sequence.map(_.sum))
    }
}
