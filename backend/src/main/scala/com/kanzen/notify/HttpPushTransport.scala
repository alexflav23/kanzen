package com.kanzen.notify

import cats.effect.IO
import cats.syntax.all._
import com.typesafe.config.{Config, ConfigFactory}
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax._

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.security.spec.PKCS8EncodedKeySpec
import java.security.{KeyFactory, PrivateKey, Signature}
import java.time.{Duration, Instant}
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference

final case class ApnsConfig(
    endpoint: String,
    teamId: String,
    keyId: String,
    bundleId: String,
    privateKeyPemOrB64: String
)

final case class FcmConfig(
    endpoint: String,
    projectId: String,
    bearerToken: String
)

final case class PushConfig(apns: Option[ApnsConfig], fcm: Option[FcmConfig])

object PushConfig {
  def fromConfig(cfg: Config = ConfigFactory.load(), env: Map[String, String] = sys.env): Option[PushConfig] = {
    def get(cfgPath: String, envKey: String, default: String = ""): String =
      env.get(envKey).filter(_.nonEmpty).getOrElse(if (cfg.hasPath(cfgPath)) cfg.getString(cfgPath).trim else default)

    val apnsKey = get("kanzen.push.apns.private-key", "KANZEN_APNS_PRIVATE_KEY")
    val apnsTeam = get("kanzen.push.apns.team-id", "KANZEN_APNS_TEAM_ID")
    val apnsKeyId = get("kanzen.push.apns.key-id", "KANZEN_APNS_KEY_ID")
    val apnsBundle = get("kanzen.push.apns.bundle-id", "KANZEN_APNS_BUNDLE_ID", "family.kanzen.app")
    val apnsEndpoint = get("kanzen.push.apns.endpoint", "KANZEN_APNS_ENDPOINT", "https://api.push.apple.com")
    val apnsOpt =
      if (apnsKey.nonEmpty && apnsTeam.nonEmpty && apnsKeyId.nonEmpty)
        Some(ApnsConfig(apnsEndpoint.stripSuffix("/"), apnsTeam, apnsKeyId, apnsBundle, apnsKey))
      else None

    val fcmProject = get("kanzen.push.fcm.project-id", "KANZEN_FCM_PROJECT_ID")
    val fcmToken = get("kanzen.push.fcm.bearer-token", "KANZEN_FCM_BEARER_TOKEN")
    val fcmEndpoint = get("kanzen.push.fcm.endpoint", "KANZEN_FCM_ENDPOINT", "https://fcm.googleapis.com")
    val fcmOpt =
      if (fcmProject.nonEmpty && fcmToken.nonEmpty)
        Some(FcmConfig(fcmEndpoint.stripSuffix("/"), fcmProject, fcmToken))
      else None

    if (apnsOpt.isEmpty && fcmOpt.isEmpty) None else Some(PushConfig(apnsOpt, fcmOpt))
  }
}

/** Pure-JDK ES256 (`SHA256withECDSAinP1363Format`) provider JWT signer for Apple APNs (#15). */
object ApnsJwt {
  private val b64Url = Base64.getUrlEncoder.withoutPadding()

  def parseEcPrivateKey(pemOrBase64: String): PrivateKey = {
    val cleaned = pemOrBase64
      .replace("-----BEGIN PRIVATE KEY-----", "")
      .replace("-----END PRIVATE KEY-----", "")
      .replace("-----BEGIN EC PRIVATE KEY-----", "")
      .replace("-----END EC PRIVATE KEY-----", "")
      .replaceAll("\\s+", "")
    val der = Base64.getDecoder.decode(cleaned)
    KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(der))
  }

  def mint(teamId: String, keyId: String, privateKey: PrivateKey, issuedAtEpochSec: Long): String = {
    val headerJson = Json.obj("alg" -> "ES256".asJson, "kid" -> keyId.asJson).noSpaces
    val claimsJson = Json.obj("iss" -> teamId.asJson, "iat" -> issuedAtEpochSec.asJson).noSpaces
    val signingInput =
      s"${b64Url.encodeToString(headerJson.getBytes(StandardCharsets.UTF_8))}.${b64Url.encodeToString(claimsJson.getBytes(StandardCharsets.UTF_8))}"
    val sig = Signature.getInstance("SHA256withECDSAinP1363Format")
    sig.initSign(privateKey)
    sig.update(signingInput.getBytes(StandardCharsets.UTF_8))
    val encodedSig = b64Url.encodeToString(sig.sign())
    s"$signingInput.$encodedSig"
  }
}

/** Issue #15 — Live HTTP push transport supporting Apple APNs (`/3/device/{token}`) and Firebase FCM HTTP v1
  * (`/v1/projects/{projectId}/messages:send`), with automatic unregistered-device detection (`410 Unregistered` /
  * `UNREGISTERED`).
  */
final class HttpPushTransport(
    xa: Transactor[IO],
    cfg: PushConfig,
    client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
    clock: () => Instant = () => Instant.now()
) extends PushTransport {

  private val apnsKeyOpt: Option[PrivateKey] = cfg.apns.map(a => ApnsJwt.parseEcPrivateKey(a.privateKeyPemOrB64))
  private val cachedApnsToken = new AtomicReference[Option[(String, Long)]](None)

  private def apnsBearer(apns: ApnsConfig): String = {
    val nowSec = clock().getEpochSecond
    cachedApnsToken.get() match {
      case Some((tok, issuedAt)) if nowSec - issuedAt < 3000L => tok
      case _ =>
        val pk = apnsKeyOpt.getOrElse(ApnsJwt.parseEcPrivateKey(apns.privateKeyPemOrB64))
        val minted = ApnsJwt.mint(apns.teamId, apns.keyId, pk, nowSec)
        cachedApnsToken.set(Some((minted, nowSec)))
        minted
    }
  }

  import HttpPushTransport.DeviceOutcome

  private def sendApns(device: Device, p: NotificationRepo.PushPending): IO[DeviceOutcome] =
    cfg.apns match {
      case None =>
        IO.pure(DeviceOutcome(None, None, Some((503, "APNs provider not configured", false))))
      case Some(apns) =>
        val uri = URI.create(s"${apns.endpoint}/3/device/${device.token}")
        val payload = Json
          .obj(
            "aps" -> Json.obj(
              "alert" -> Json.obj(
                "title" -> p.title.asJson,
                "body" -> p.body.getOrElse("").asJson
              ),
              "sound" -> "default".asJson
            ),
            "notificationId" -> p.id.toString.asJson
          )
          .noSpaces
        val bearer = apnsBearer(apns)
        IO.blocking {
          val req = HttpRequest
            .newBuilder(uri)
            .timeout(Duration.ofSeconds(10))
            .header("authorization", s"bearer $bearer")
            .header("apns-topic", apns.bundleId)
            .header("apns-push-type", "alert")
            .header("apns-id", p.id.toString)
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
            .build()
          client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        }.map { resp =>
          val code = resp.statusCode()
          val body = Option(resp.body()).getOrElse("")
          val reason = parse(body).toOption.flatMap(_.hcursor.get[String]("reason").toOption).getOrElse("")
          if (code >= 200 && code < 300) {
            val apnsId = resp.headers().firstValue("apns-id").toScalaOption.orElse(Some(p.id.toString))
            DeviceOutcome(apnsId, None, None)
          } else if (code == 410 || reason == "Unregistered" || reason == "BadDeviceToken") {
            DeviceOutcome(None, Some(device.token), None)
          } else {
            val retryable = code == 429 || code == 408 || code >= 500
            DeviceOutcome(None, None, Some((code, body.take(400), retryable)))
          }
        }
    }

  private def sendFcm(device: Device, p: NotificationRepo.PushPending): IO[DeviceOutcome] =
    cfg.fcm match {
      case None =>
        IO.pure(DeviceOutcome(None, None, Some((503, "FCM provider not configured", false))))
      case Some(fcm) =>
        val uri = URI.create(s"${fcm.endpoint}/v1/projects/${fcm.projectId}/messages:send")
        val payload = Json
          .obj(
            "message" -> Json.obj(
              "token" -> device.token.asJson,
              "notification" -> Json.obj(
                "title" -> p.title.asJson,
                "body" -> p.body.getOrElse("").asJson
              ),
              "data" -> Json.obj("notificationId" -> p.id.toString.asJson)
            )
          )
          .noSpaces
        IO.blocking {
          val req = HttpRequest
            .newBuilder(uri)
            .timeout(Duration.ofSeconds(10))
            .header("authorization", s"Bearer ${fcm.bearerToken}")
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
            .build()
          client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        }.map { resp =>
          val code = resp.statusCode()
          val body = Option(resp.body()).getOrElse("")
          if (code >= 200 && code < 300) {
            val name = parse(body).toOption.flatMap(_.hcursor.get[String]("name").toOption)
            DeviceOutcome(name, None, None)
          } else if ((code == 404 || code == 410 || code == 400) && body.toUpperCase.contains("UNREGISTERED")) {
            DeviceOutcome(None, Some(device.token), None)
          } else {
            val retryable = code == 429 || code == 408 || code >= 500
            DeviceOutcome(None, None, Some((code, body.take(400), retryable)))
          }
        }
    }

  implicit private class OptionalOps[A](private val o: java.util.Optional[A]) {
    def toScalaOption: Option[A] = if (o.isPresent) Some(o.get()) else None
  }

  override def pushWithResult(p: NotificationRepo.PushPending): IO[PushDeliveryResult] =
    DeviceRepo.forUser(p.userId, p.tenantId).transact(xa).flatMap {
      case Nil => IO.pure(PushDeliveryResult(None, Nil))
      case devices =>
        devices
          .traverse { d =>
            d.platform match {
              case "apns" => sendApns(d, p)
              case "fcm" | "webpush" => sendFcm(d, p)
              case _ => IO.pure(DeviceOutcome(None, None, None))
            }
          }
          .flatMap { outcomes =>
            val deadToks = outcomes.flatMap(_.unregisteredToken).distinct
            val errs = outcomes.flatMap(_.error)
            val firstProviderId = outcomes.flatMap(_.providerId).headOption
            errs.headOption match {
              case Some((code, detail, _)) =>
                val anyRetryable = errs.exists(_._3)
                IO.raiseError(PushTransportException(code, detail, anyRetryable, deadToks))
              case None =>
                IO.pure(PushDeliveryResult(firstProviderId, deadToks))
            }
          }
    }

  override def push(p: NotificationRepo.PushPending): IO[Unit] = pushWithResult(p).flatMap { res =>
    if (res.unregisteredTokens.isEmpty) IO.unit
    else res.unregisteredTokens.traverse_(t => DeviceRepo.deactivateUnregistered(p.tenantId, t)).transact(xa)
  }
}

object HttpPushTransport {
  final case class DeviceOutcome(
      providerId: Option[String],
      unregisteredToken: Option[String],
      error: Option[(Int, String, Boolean)]
  )

  def fromEnvOrStub(xa: Transactor[IO]): PushTransport =
    PushConfig.fromConfig().map(new HttpPushTransport(xa, _)).getOrElse(StubPushTransport)
}
