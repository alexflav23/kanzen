package com.kanzen.mail

import cats.effect.IO
import com.typesafe.config.{Config, ConfigFactory}
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax._

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.format.DateTimeFormatter
import java.time.{Duration, Instant, ZoneOffset}
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

final case class EmailTransportException(statusCode: Int, detail: String, retryable: Boolean)
    extends RuntimeException(s"SES transport failed ($statusCode): $detail")

final case class SesConfig(
    endpoint: String,
    region: String,
    fromEmail: String,
    verifiedIdentities: Set[String],
    accessKey: String,
    secretKey: String,
    sessionToken: Option[String] = None
)

object SesConfig {
  def fromConfig(cfg: Config = ConfigFactory.load(), env: Map[String, String] = sys.env): Option[SesConfig] = {
    def get(cfgPath: String, envKey: String, default: String = ""): String =
      env.get(envKey).filter(_.nonEmpty).getOrElse(if (cfg.hasPath(cfgPath)) cfg.getString(cfgPath).trim else default)

    val from = get("kanzen.ses.from-email", "KANZEN_SES_FROM_EMAIL")
    val accessKey = get("kanzen.ses.access-key", "KANZEN_SES_ACCESS_KEY")
    val secretKey = get("kanzen.ses.secret-key", "KANZEN_SES_SECRET_KEY")
    if (from.isEmpty || accessKey.isEmpty || secretKey.isEmpty) None
    else {
      val region = get("kanzen.ses.region", "KANZEN_SES_REGION", "eu-west-1")
      val endpoint = get("kanzen.ses.endpoint", "KANZEN_SES_ENDPOINT", s"https://email.$region.amazonaws.com")
      val rawVerified = get("kanzen.ses.verified-identities", "KANZEN_SES_VERIFIED_IDENTITIES")
      val verified =
        if (rawVerified.isEmpty) Set(from.toLowerCase)
        else rawVerified.split(',').map(_.trim.toLowerCase).filter(_.nonEmpty).toSet
      val sessionToken = Some(get("kanzen.ses.session-token", "KANZEN_SES_SESSION_TOKEN")).filter(_.nonEmpty)
      Some(SesConfig(endpoint.stripSuffix("/"), region, from, verified, accessKey, secretKey, sessionToken))
    }
  }
}

/** Pure-JDK AWS Signature Version 4 (`AWS4-HMAC-SHA256`) request signer for SESv2 and Bedrock HTTP calls. */
object AwsSigV4 {
  private val AmzDateFmt = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
  private val DateStampFmt = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC)

  def sha256Hex(bytes: Array[Byte]): String = {
    val md = MessageDigest.getInstance("SHA-256")
    md.digest(bytes).map("%02x".format(_)).mkString
  }

  private def hmacSha256(key: Array[Byte], data: String): Array[Byte] = {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(key, "HmacSHA256"))
    mac.doFinal(data.getBytes(StandardCharsets.UTF_8))
  }

  private def signingKey(secretKey: String, dateStamp: String, region: String, service: String): Array[Byte] = {
    val kDate = hmacSha256(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), dateStamp)
    val kRegion = hmacSha256(kDate, region)
    val kService = hmacSha256(kRegion, service)
    hmacSha256(kService, "aws4_request")
  }

  final case class SignedHeaders(headers: Map[String, String], payloadHash: String, amzDate: String)

  def sign(
      method: String,
      uri: URI,
      body: Array[Byte],
      contentType: String,
      region: String,
      service: String,
      accessKey: String,
      secretKey: String,
      sessionToken: Option[String] = None,
      extraHeaders: Map[String, String] = Map.empty,
      now: Instant = Instant.now()
  ): SignedHeaders = {
    val amzDate = AmzDateFmt.format(now)
    val dateStamp = DateStampFmt.format(now)
    val payloadHash = sha256Hex(body)
    val host =
      if (uri.getPort > 0 && uri.getPort != 80 && uri.getPort != 443) s"${uri.getHost}:${uri.getPort}"
      else uri.getHost

    val baseHeaders: Map[String, String] = Map(
      "content-type" -> contentType,
      "host" -> host,
      "x-amz-content-sha256" -> payloadHash,
      "x-amz-date" -> amzDate
    ) ++ sessionToken.map("x-amz-security-token" -> _) ++
      extraHeaders.map { case (k, v) => k.toLowerCase -> v.trim }

    val sortedKeys = baseHeaders.keys.toList.sorted
    val canonicalHeaders = sortedKeys.map(k => s"$k:${baseHeaders(k)}\n").mkString
    val signedHeadersStr = sortedKeys.mkString(";")
    val canonicalPath = if (uri.getRawPath == null || uri.getRawPath.isEmpty) "/" else uri.getRawPath
    val canonicalQuery = Option(uri.getRawQuery).getOrElse("")

    val canonicalRequest =
      List(method.toUpperCase, canonicalPath, canonicalQuery, canonicalHeaders, signedHeadersStr, payloadHash)
        .mkString("\n")

    val credentialScope = s"$dateStamp/$region/$service/aws4_request"
    val stringToSign = List(
      "AWS4-HMAC-SHA256",
      amzDate,
      credentialScope,
      sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8))
    ).mkString("\n")

    val sigBytes = hmacSha256(signingKey(secretKey, dateStamp, region, service), stringToSign)
    val signature = sigBytes.map("%02x".format(_)).mkString
    val authHeader =
      s"AWS4-HMAC-SHA256 Credential=$accessKey/$credentialScope, SignedHeaders=$signedHeadersStr, Signature=$signature"

    val httpHeaders = (baseHeaders - "host") + ("authorization" -> authHeader)
    SignedHeaders(httpHeaders, payloadHash, amzDate)
  }
}

/** Issue #15 — Production AWS SESv2 outbound email transport (`/v2/email/outbound-emails`) with SigV4 signing,
  * verified-identity enforcement, and idempotency keys.
  */
final class SesEmailTransport(
    cfg: SesConfig,
    client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
    clock: () => Instant = () => Instant.now()
) extends EmailTransport {

  def isIdentityVerified(emailAddress: String): Boolean = {
    val norm = emailAddress.trim.toLowerCase
    val domainOpt = norm.split('@').lastOption.map(d => s"@$d")
    cfg.verifiedIdentities.contains(norm) ||
    domainOpt.exists(d => cfg.verifiedIdentities.contains(d) || cfg.verifiedIdentities.contains(d.stripPrefix("@")))
  }

  override def deliverWithReceipt(email: OutboundEmail): IO[Option[String]] =
    if (!isIdentityVerified(cfg.fromEmail))
      IO.raiseError(
        EmailTransportException(
          400,
          s"Configured SES sender '${cfg.fromEmail}' is not in verified identities",
          retryable = false
        )
      )
    else {
      val targetUri = URI.create(s"${cfg.endpoint}/v2/email/outbound-emails")
      val idempKey = email.idempotencyKey.getOrElse(email.id.toString)
      val payload = Json
        .obj(
          "FromEmailAddress" -> cfg.fromEmail.asJson,
          "Destination" -> Json.obj(
            "ToAddresses" -> List(email.toEmail).asJson
          ),
          "Content" -> Json.obj(
            "Simple" -> Json.obj(
              "Subject" -> Json.obj("Data" -> email.subject.asJson, "Charset" -> "UTF-8".asJson),
              "Body" -> Json.obj(
                "Text" -> Json.obj("Data" -> email.body.asJson, "Charset" -> "UTF-8".asJson)
              )
            )
          )
        )
        .noSpaces
      val bodyBytes = payload.getBytes(StandardCharsets.UTF_8)
      val contentType = "application/json"
      val signed = AwsSigV4.sign(
        method = "POST",
        uri = targetUri,
        body = bodyBytes,
        contentType = contentType,
        region = cfg.region,
        service = "ses",
        accessKey = cfg.accessKey,
        secretKey = cfg.secretKey,
        sessionToken = cfg.sessionToken,
        extraHeaders = Map("x-kanzen-idempotency-key" -> idempKey),
        now = clock()
      )

      IO.blocking {
        val b = HttpRequest
          .newBuilder(targetUri)
          .timeout(Duration.ofSeconds(15))
          .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes))
        signed.headers.foreach { case (k, v) => b.header(k, v) }
        client.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
      }.flatMap { resp =>
        val code = resp.statusCode()
        val respBody = Option(resp.body()).getOrElse("")
        if (code >= 200 && code < 300) {
          val msgId = parse(respBody).toOption.flatMap(_.hcursor.get[String]("MessageId").toOption)
          IO.pure(msgId)
        } else {
          val retryable = code == 429 || code == 408 || code >= 500
          IO.raiseError(EmailTransportException(code, respBody.take(500), retryable))
        }
      }
    }

  override def deliver(email: OutboundEmail): IO[Unit] = deliverWithReceipt(email).void
}

object SesEmailTransport {
  def fromEnvOrStub: EmailTransport =
    SesConfig.fromConfig().map(new SesEmailTransport(_)).getOrElse(StubEmailTransport)
}
