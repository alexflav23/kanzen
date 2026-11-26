package com.kanzen.bank

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.backup.BackupCrypto
import com.kanzen.backup.BackupCrypto.SealedPayload
import io.circe.{Decoder, Encoder, Json}
import io.circe.generic.semiauto._
import io.circe.parser.decode
import io.circe.syntax._

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.{Duration, Instant, LocalDate, ZoneOffset}
import java.util.UUID
import scala.concurrent.duration._

/** Issue #13 — GoCardless Bank Account Data v2 AIS provider (strictly read-only AIS; Kanzen NEVER initiates payments).
  *
  * Talks via `java.net.http.HttpClient` to a configurable GoCardless v2 base URL so tests exercise real HTTP against an
  * embedded `HttpServer` sandbox (consent creation, incremental sync, replay dedup, 401/EX consent expiry, 429/5xx
  * retries & outages, disconnect), while local/unconfigured dev falls back deterministically without network access.
  */
sealed trait BankProviderError extends Exception {
  def message: String
  override def getMessage: String = message
}
object BankProviderError {
  final case class ConsentExpired(message: String) extends BankProviderError
  final case class ProviderUnavailable(message: String) extends BankProviderError
  final case class InvalidPayload(message: String) extends BankProviderError
}

final case class GoCardlessCredentials(
    accessToken: String,
    refreshToken: Option[String],
    providerAccountId: String
)

object GoCardlessCredentials {
  implicit val encoder: Encoder[GoCardlessCredentials] = deriveEncoder
  implicit val decoder: Decoder[GoCardlessCredentials] = deriveDecoder
  implicit val sealedEncoder: Encoder[SealedPayload] = deriveEncoder
  implicit val sealedDecoder: Decoder[SealedPayload] = deriveDecoder

  def aadFor(tenantId: UUID, accountId: UUID): String =
    s"bank-connection:$tenantId:$accountId"

  def seal(creds: GoCardlessCredentials, secret: String, tenantId: UUID, accountId: UUID): Json =
    BackupCrypto.encrypt(creds.asJson.noSpaces, secret, aadFor(tenantId, accountId)).asJson

  def open(
      sealedJson: Json,
      secret: String,
      tenantId: UUID,
      accountId: UUID
  ): Either[String, GoCardlessCredentials] =
    sealedJson.as[SealedPayload].left.map(_.message).flatMap { sp =>
      BackupCrypto
        .decrypt(sp, secret, aadFor(tenantId, accountId))
        .flatMap(raw => decode[GoCardlessCredentials](raw).left.map(_.getMessage))
    }
}

final case class RequisitionConsent(
    requisitionId: String,
    institutionId: String,
    institutionName: String,
    consentUrl: String,
    consentExpiresAt: Instant,
    credentials: GoCardlessCredentials
)

trait BankAisProvider {
  def providerName: String

  def createRequisition(
      accountId: UUID,
      institutionId: String,
      redirectUrl: String
  ): IO[Either[BankProviderError, RequisitionConsent]]

  def fetchTransactions(
      accountId: UUID,
      requisitionId: String,
      creds: GoCardlessCredentials,
      since: LocalDate
  ): IO[Either[BankProviderError, List[BankNormalizer.NormalizedTx]]]

  def revokeRequisition(
      requisitionId: String,
      creds: GoCardlessCredentials
  ): IO[Either[BankProviderError, Unit]]
}

final class GoCardlessBankProvider(
    baseUrlOpt: Option[String],
    secretId: String,
    secretKey: String,
    maxRetries: Int = 2,
    retryBackoff: FiniteDuration = 40.millis,
    requestTimeout: Duration = Duration.ofSeconds(10),
    consentDays: Long = 90L
) extends BankAisProvider {

  override val providerName: String = "gocardless"

  private lazy val httpClient: HttpClient =
    HttpClient.newBuilder().connectTimeout(requestTimeout).build()

  private def cleanBase(u: String): String = u.stripSuffix("/")

  private def institutionDisplayName(institutionId: String): String =
    institutionId.split('_').headOption.map(_.toLowerCase.capitalize).getOrElse(institutionId)

  private def executeWithRetry(
      req: HttpRequest,
      attempt: Int = 0
  ): IO[Either[BankProviderError, HttpResponse[String]]] =
    IO.blocking(httpClient.send(req, HttpResponse.BodyHandlers.ofString())).attempt.flatMap {
      case Left(ex) =>
        if (attempt < maxRetries)
          IO.sleep(retryBackoff * (attempt + 1).toLong) *> executeWithRetry(req, attempt + 1)
        else
          IO.pure(Left(BankProviderError.ProviderUnavailable(s"GoCardless connection error: ${ex.getMessage}")))
      case Right(resp) =>
        val code = resp.statusCode()
        if ((code == 429 || code >= 500) && attempt < maxRetries)
          IO.sleep(retryBackoff * (attempt + 1).toLong) *> executeWithRetry(req, attempt + 1)
        else if (code == 429 || code >= 500)
          IO.pure(Left(BankProviderError.ProviderUnavailable(s"GoCardless HTTP $code")))
        else if (code == 401 || code == 403)
          IO.pure(Left(BankProviderError.ConsentExpired(s"GoCardless AIS token/consent expired (HTTP $code)")))
        else if (code >= 400)
          IO.pure(Left(BankProviderError.InvalidPayload(s"GoCardless rejected request (HTTP $code)")))
        else
          IO.pure(Right(resp))
    }

  private def obtainAccessToken(base: String): IO[Either[BankProviderError, (String, Option[String])]] = {
    val body = Json.obj("secret_id" -> secretId.asJson, "secret_key" -> secretKey.asJson).noSpaces
    val req = HttpRequest
      .newBuilder()
      .uri(URI.create(s"$base/api/v2/token/new/"))
      .timeout(requestTimeout)
      .header("Content-Type", "application/json")
      .header("Accept", "application/json")
      .POST(HttpRequest.BodyPublishers.ofString(body))
      .build()
    executeWithRetry(req).map(_.flatMap { resp =>
      io.circe.parser.parse(resp.body()) match {
        case Left(err) => Left(BankProviderError.InvalidPayload(s"Invalid token JSON: ${err.message}"))
        case Right(json) =>
          val hc = json.hcursor
          hc.get[String]("access") match {
            case Left(_) => Left(BankProviderError.InvalidPayload("Missing 'access' token in GoCardless response"))
            case Right(acc) => Right((acc, hc.get[String]("refresh").toOption))
          }
      }
    })
  }

  override def createRequisition(
      accountId: UUID,
      institutionId: String,
      redirectUrl: String
  ): IO[Either[BankProviderError, RequisitionConsent]] =
    baseUrlOpt.map(_.trim).filter(_.nonEmpty) match {
      case None =>
        IO.realTimeInstant.map { now =>
          val reqId = s"req-local-$accountId"
          Right(
            RequisitionConsent(
              requisitionId = reqId,
              institutionId = institutionId,
              institutionName = institutionDisplayName(institutionId),
              consentUrl = s"https://ob.gocardless.local/psd2/start/$reqId",
              consentExpiresAt = now.plusSeconds(consentDays * 86400L),
              credentials = GoCardlessCredentials(
                accessToken = s"gc-local-access-$accountId",
                refreshToken = Some(s"gc-local-refresh-$accountId"),
                providerAccountId = s"gc-acct-$accountId"
              )
            )
          )
        }
      case Some(rawBase) =>
        val base = cleanBase(rawBase)
        obtainAccessToken(base).flatMap {
          case Left(err) => IO.pure(Left(err))
          case Right((accessTok, refreshTok)) =>
            val body = Json
              .obj(
                "redirect" -> redirectUrl.asJson,
                "institution_id" -> institutionId.asJson,
                "reference" -> accountId.toString.asJson,
                "user_language" -> "EN".asJson
              )
              .noSpaces
            val req = HttpRequest
              .newBuilder()
              .uri(URI.create(s"$base/api/v2/requisitions/"))
              .timeout(requestTimeout)
              .header("Authorization", s"Bearer $accessTok")
              .header("Content-Type", "application/json")
              .header("Accept", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(body))
              .build()
            IO.realTimeInstant.flatMap { now =>
              executeWithRetry(req).map(_.flatMap { resp =>
                io.circe.parser.parse(resp.body()) match {
                  case Left(err) => Left(BankProviderError.InvalidPayload(s"Invalid requisition JSON: ${err.message}"))
                  case Right(json) =>
                    val hc = json.hcursor
                    for {
                      reqId <- hc
                        .get[String]("id")
                        .left
                        .map(_ => BankProviderError.InvalidPayload("Missing requisition id"))
                      link = hc.get[String]("link").getOrElse(s"$base/psd2/start/$reqId")
                      accts = hc.get[List[String]]("accounts").getOrElse(Nil)
                      provAcct = accts.headOption.getOrElse(s"gc-acct-$accountId")
                      instName = hc.get[String]("institution_name").getOrElse(institutionDisplayName(institutionId))
                      expiresAt = hc
                        .get[Long]("consent_expires_epoch")
                        .toOption
                        .map(Instant.ofEpochSecond)
                        .getOrElse(now.plusSeconds(consentDays * 86400L))
                    } yield RequisitionConsent(
                      requisitionId = reqId,
                      institutionId = institutionId,
                      institutionName = instName,
                      consentUrl = link,
                      consentExpiresAt = expiresAt,
                      credentials = GoCardlessCredentials(accessTok, refreshTok, provAcct)
                    )
                }
              })
            }
        }
    }

  override def fetchTransactions(
      accountId: UUID,
      requisitionId: String,
      creds: GoCardlessCredentials,
      since: LocalDate
  ): IO[Either[BankProviderError, List[BankNormalizer.NormalizedTx]]] =
    baseUrlOpt.map(_.trim).filter(_.nonEmpty) match {
      case None =>
        StubBankFeed.fetch(accountId, since).map { txs =>
          Right(txs.map(t => BankNormalizer.fromTxIn(accountId, t)))
        }
      case Some(rawBase) =>
        val base = cleanBase(rawBase)
        val reqCheck = HttpRequest
          .newBuilder()
          .uri(URI.create(s"$base/api/v2/requisitions/$requisitionId/"))
          .timeout(requestTimeout)
          .header("Authorization", s"Bearer ${creds.accessToken}")
          .header("Accept", "application/json")
          .GET()
          .build()
        executeWithRetry(reqCheck).flatMap {
          case Left(err) => IO.pure(Left(err))
          case Right(reqResp) =>
            val reqStatusEither: Either[BankProviderError, String] =
              io.circe.parser.parse(reqResp.body()) match {
                case Left(e) => Left(BankProviderError.InvalidPayload(s"Malformed requisition status: ${e.message}"))
                case Right(j) =>
                  val st = j.hcursor.get[String]("status").getOrElse("LN")
                  if (st == "EX" || st == "RJ" || st == "SU")
                    Left(BankProviderError.ConsentExpired(s"GoCardless requisition $requisitionId status is $st"))
                  else {
                    val acctFromReq =
                      j.hcursor.get[List[String]]("accounts").toOption.flatMap(_.headOption)
                    Right(acctFromReq.getOrElse(creds.providerAccountId))
                  }
              }
            reqStatusEither match {
              case Left(err) => IO.pure(Left(err))
              case Right(providerAcctId) =>
                val txReq = HttpRequest
                  .newBuilder()
                  .uri(URI.create(s"$base/api/v2/accounts/$providerAcctId/transactions/?date_from=$since"))
                  .timeout(requestTimeout)
                  .header("Authorization", s"Bearer ${creds.accessToken}")
                  .header("Accept", "application/json")
                  .GET()
                  .build()
                executeWithRetry(txReq).map(_.flatMap { txResp =>
                  parseGoCardlessTransactions(accountId, txResp.body(), since)
                })
            }
        }
    }

  private def parseGoCardlessTransactions(
      accountId: UUID,
      body: String,
      since: LocalDate
  ): Either[BankProviderError, List[BankNormalizer.NormalizedTx]] =
    io.circe.parser.parse(body) match {
      case Left(err) =>
        Left(BankProviderError.InvalidPayload(s"Malformed GoCardless transactions JSON: ${err.message}"))
      case Right(json) =>
        val bookedJson = json.hcursor
          .downField("transactions")
          .downField("booked")
          .as[List[Json]]
          .orElse(json.hcursor.get[List[Json]]("booked"))
          .getOrElse(Nil)

        bookedJson
          .traverse { item =>
            val hc = item.hcursor
            val txIdOpt = hc
              .get[String]("transactionId")
              .orElse(hc.get[String]("internalTransactionId"))
              .toOption
              .map(_.trim)
              .filter(_.nonEmpty)
            val dateStrOpt = hc.get[String]("bookingDate").orElse(hc.get[String]("valueDate")).toOption
            val amtCursor = hc.downField("transactionAmount")
            val amtStrOpt = amtCursor.get[String]("amount").toOption
            val ccyOpt = amtCursor.get[String]("currency").toOption
            val creditor = hc.get[String]("creditorName").toOption.filter(_.trim.nonEmpty)
            val debtor = hc.get[String]("debtorName").toOption.filter(_.trim.nonEmpty)
            val remUnstructured = hc
              .get[String]("remittanceInformationUnstructured")
              .toOption
              .orElse(
                hc.get[List[String]]("remittanceInformationUnstructuredArray").toOption.map(_.mkString(" "))
              )
              .filter(_.trim.nonEmpty)

            val merchantOpt = creditor.orElse(debtor)
            val desc = remUnstructured.orElse(merchantOpt).getOrElse("Bank transaction")

            for {
              dStr <- dateStrOpt.toRight(BankProviderError.InvalidPayload("Missing bookingDate"))
              postedOn <- BankNormalizer
                .parseDate(dStr, None)
                .left
                .map(BankProviderError.InvalidPayload.apply)
              amtStr <- amtStrOpt.toRight(BankProviderError.InvalidPayload("Missing transactionAmount.amount"))
              signedMinor <- BankNormalizer
                .parseDecimalToMinor(amtStr)
                .left
                .map(BankProviderError.InvalidPayload.apply)
              ccy <- ccyOpt.toRight(BankProviderError.InvalidPayload("Missing transactionAmount.currency"))
              ntx <- BankNormalizer
                .normalize(accountId, postedOn, signedMinor, ccy, desc, merchantOpt, txIdOpt)
                .left
                .map(BankProviderError.InvalidPayload.apply)
            } yield ntx
          }
          .map(_.filter(!_.postedOn.isBefore(since)))
    }

  override def revokeRequisition(
      requisitionId: String,
      creds: GoCardlessCredentials
  ): IO[Either[BankProviderError, Unit]] =
    baseUrlOpt.map(_.trim).filter(_.nonEmpty) match {
      case None => IO.pure(Right(()))
      case Some(rawBase) =>
        val base = cleanBase(rawBase)
        val req = HttpRequest
          .newBuilder()
          .uri(URI.create(s"$base/api/v2/requisitions/$requisitionId/"))
          .timeout(requestTimeout)
          .header("Authorization", s"Bearer ${creds.accessToken}")
          .header("Accept", "application/json")
          .DELETE()
          .build()
        executeWithRetry(req).map {
          case Right(_) => Right(())
          case Left(BankProviderError.ConsentExpired(_)) => Right(()) // already expired/revoked upstream
          case Left(other) => Left(other)
        }
    }
}

object GoCardlessBankProvider {
  def encryptionSecretFromEnv: String =
    sys.env
      .get("KANZEN_BANK_TOKEN_SECRET")
      .orElse(sys.props.get("kanzen.bank.token-secret"))
      .filter(_.nonEmpty)
      .getOrElse("kanzen-dev-bank-ais-secret-key")

  def fromEnv(): GoCardlessBankProvider = {
    val base = sys.env
      .get("KANZEN_GOCARDLESS_BASE_URL")
      .orElse(sys.props.get("kanzen.gocardless.base-url"))
      .map(_.trim)
      .filter(_.nonEmpty)
    val sid = sys.env
      .get("KANZEN_GOCARDLESS_SECRET_ID")
      .orElse(sys.props.get("kanzen.gocardless.secret-id"))
      .getOrElse("local-secret-id")
    val skey = sys.env
      .get("KANZEN_GOCARDLESS_SECRET_KEY")
      .orElse(sys.props.get("kanzen.gocardless.secret-key"))
      .getOrElse("local-secret-key")
    new GoCardlessBankProvider(base, sid, skey)
  }
}
