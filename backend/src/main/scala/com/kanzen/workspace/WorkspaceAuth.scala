package com.kanzen.workspace

import cats.effect.{IO, Ref}
import cats.syntax.all._
import com.kanzen.backup.BackupCrypto
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import io.circe.generic.auto._
import io.circe.parser
import io.circe.syntax._

import java.net.{URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.security.{KeyFactory, PrivateKey, Signature}
import java.security.spec.PKCS8EncodedKeySpec
import java.time.{Duration, Instant}
import java.util.{Base64, UUID}
import scala.util.Try

/** F44 / Issue #12 — one row per tenant that has connected a Google Workspace. Raw or encrypted private-key material is
  * NEVER exposed on this view model.
  */
final case class WorkspaceIntegration(
    id: UUID,
    domain: String,
    serviceAccountEmail: String,
    authorizedScopes: List[String],
    validatedAt: Option[Instant],
    validationError: Option[String],
    hasEncryptedCredentials: Boolean = false,
    keyVersion: Int = 1
)

/** Raised when a producer asks for a token but the tenant has no connected Workspace. */
final case class WorkspaceNotConnected(tenantId: UUID)
    extends RuntimeException(s"No Google Workspace connected for tenant $tenantId")

/** Transient upstream/network/rate-limit failure eligible for bounded exponential backoff retry. */
final case class RetryableIntegrationError(
    service: String,
    statusCode: Option[Int],
    detail: String,
    retryAfterSeconds: Option[Long] = None
) extends RuntimeException(s"$service transient error${statusCode.fold("")(c => s" ($c)")}: $detail")

/** Non-retryable upstream failure (e.g. 400 malformed, 401/403 revoked grant, 404 missing destination). */
final case class PermanentIntegrationError(
    service: String,
    statusCode: Int,
    detail: String
) extends RuntimeException(s"$service error ($statusCode): $detail")

/** Shared retry classification & exponential backoff policy for Gmail and Calendar queues (#12). */
object QueueRetryPolicy {
  val DefaultBaseDelaySeconds: Long = 5L
  val MaxDelaySeconds: Long = 300L

  def isRetryable(err: Throwable): Boolean = err match {
    case _: WorkspaceNotConnected => false
    case _: PermanentIntegrationError => false
    case _: RetryableIntegrationError => true
    case _: java.io.IOException => true
    case _: java.util.concurrent.TimeoutException => true
    case _ => true
  }

  def retryAfterOf(err: Throwable): Option[Long] = err match {
    case r: RetryableIntegrationError => r.retryAfterSeconds
    case _ => None
  }

  def backoffSeconds(
      attemptNumber: Int,
      baseSeconds: Long = DefaultBaseDelaySeconds,
      maxSeconds: Long = MaxDelaySeconds,
      retryAfterSeconds: Option[Long] = None
  ): Long =
    retryAfterSeconds.filter(_ > 0).getOrElse {
      val shift = math.max(0, math.min(10, attemptNumber - 1))
      math.min(maxSeconds, baseSeconds * (1L << shift))
    }
}

/** AES-256-GCM envelope encryption for Google Workspace service-account JSON credentials at rest (#12). Delegates
  * directly to [[BackupCrypto]] with `workspace:<tenantId>` bound as GCM Additional Authenticated Data (AAD) so
  * credentials stolen or copied across tenant rows fail authentication immediately.
  */
object WorkspaceCrypto {
  val DefaultDevSecret: String = "kanzen-dev-workspace-master-secret"

  def resolveSecret(explicit: Option[String] = None): String =
    explicit
      .map(_.trim)
      .filter(_.nonEmpty)
      .orElse(sys.env.get("KANZEN_WORKSPACE_KEY").map(_.trim).filter(_.nonEmpty))
      .orElse(sys.env.get("KANZEN_BLOB_SECRET").map(_.trim).filter(_.nonEmpty))
      .getOrElse(DefaultDevSecret)

  private def aadFor(tenantId: UUID): String = s"workspace:$tenantId"

  def encryptCredentials(rawJson: String, tenantId: UUID, secret: String = resolveSecret()): String = {
    val sealedPayload = BackupCrypto.encrypt(rawJson, secret, aadFor(tenantId))
    sealedPayload.asJson.noSpaces
  }

  def decryptCredentials(sealedJson: String, tenantId: UUID, secret: String = resolveSecret()): Either[String, String] =
    for {
      parsed <- parser
        .decode[BackupCrypto.SealedPayload](sealedJson)
        .left
        .map(_ => "corrupted encrypted credential envelope")
      plain <- BackupCrypto.decrypt(parsed, secret, aadFor(tenantId))
    } yield plain
}

/** Parsed Google service-account JSON key + RS256 OAuth2 JWT bearer assertion signer. */
final case class ServiceAccountKey(
    clientEmail: String,
    privateKeyPem: String,
    privateKeyId: Option[String],
    tokenUri: String
) {
  override def toString: String = s"ServiceAccountKey($clientEmail, kid=${privateKeyId.getOrElse("-")}, [REDACTED])"

  def parseRsaPrivateKey: Either[String, PrivateKey] = {
    val stripped = privateKeyPem
      .replace("-----BEGIN PRIVATE KEY-----", "")
      .replace("-----END PRIVATE KEY-----", "")
      .replace("-----BEGIN RSA PRIVATE KEY-----", "")
      .replace("-----END RSA PRIVATE KEY-----", "")
      .replaceAll("\\s+", "")
    Try {
      val der = Base64.getDecoder.decode(stripped)
      KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der))
    }.toEither.left.map(_ => "service-account private_key is not valid PKCS#8 RSA PEM")
  }
}

object ServiceAccountKey {
  val DefaultTokenUri = "https://oauth2.googleapis.com/token"
  val GrantType = "urn:ietf:params:oauth:grant-type:jwt-bearer"

  def parse(rawJson: String): Either[String, ServiceAccountKey] =
    parser.parse(rawJson).left.map(_ => "invalid JSON in service-account credentials").flatMap { doc =>
      val c = doc.hcursor
      for {
        email <- c.get[String]("client_email").left.map(_ => "missing client_email in service-account JSON")
        pk <- c.get[String]("private_key").left.map(_ => "missing private_key in service-account JSON")
        kid = c.get[String]("private_key_id").toOption.filter(_.nonEmpty)
        tUri = c.get[String]("token_uri").toOption.map(_.trim).filter(_.nonEmpty).getOrElse(DefaultTokenUri)
        _ <- if (!email.contains("@")) Left("invalid client_email in service-account JSON") else Right(())
      } yield ServiceAccountKey(email.trim, pk, kid, tUri)
    }

  private def b64Url(bytes: Array[Byte]): String =
    Base64.getUrlEncoder.withoutPadding().encodeToString(bytes)

  /** Sign an RFC 7523 RS256 JWT assertion with domain-wide delegation (`sub = userEmail`). */
  def signAssertion(
      key: ServiceAccountKey,
      rsaKey: PrivateKey,
      userEmail: String,
      scopes: List[String],
      audienceUri: String,
      nowEpochSeconds: Long
  ): Either[String, String] =
    Try {
      val headerFields = List(
        Some("alg" -> "RS256".asJson),
        Some("typ" -> "JWT".asJson),
        key.privateKeyId.map(k => "kid" -> k.asJson)
      ).flatten
      val headerJson = io.circe.Json.obj(headerFields: _*).noSpaces
      val claimsJson = io.circe.Json
        .obj(
          "iss" -> key.clientEmail.asJson,
          "sub" -> userEmail.asJson,
          "scope" -> scopes.distinct.sorted.mkString(" ").asJson,
          "aud" -> audienceUri.asJson,
          "iat" -> nowEpochSeconds.asJson,
          "exp" -> (nowEpochSeconds + 3600L).asJson
        )
        .noSpaces
      val signingInput =
        s"${b64Url(headerJson.getBytes(StandardCharsets.UTF_8))}.${b64Url(claimsJson.getBytes(StandardCharsets.UTF_8))}"
      val sig = Signature.getInstance("SHA256withRSA")
      sig.initSign(rsaKey)
      sig.update(signingInput.getBytes(StandardCharsets.UTF_8))
      val sigB64 = b64Url(sig.sign())
      s"$signingInput.$sigB64"
    }.toEither.left.map(e => s"failed to sign RS256 service-account assertion: ${e.getClass.getSimpleName}")
}

object WorkspaceRepo {

  /** Canonical 5 operational mailboxes provisioned or mapped during Workspace onboarding (#12). */
  val OperationalMailboxSpecs: List[(String, String, String)] = List(
    ("deliveries", "Deliveries", "staff"),
    ("accounts", "Accounts", "manager"),
    ("house", "House", "staff"),
    ("vendors", "Vendors", "staff"),
    ("concierge", "Concierge", "staff")
  )

  def find(tenantId: UUID): ConnectionIO[Option[WorkspaceIntegration]] =
    sql"""select id, domain, service_account_email, authorized_scopes, validated_at, validation_error,
                 (encrypted_credentials is not null and encrypted_credentials <> ''), key_version
          from workspace_integrations where tenant_id = $tenantId and deleted_at is null limit 1"""
      .query[WorkspaceIntegration]
      .option

  /** Internal-only lookup used by [[HttpWorkspaceAuth]] to decrypt credentials in memory. */
  def findEncryptedCredentials(tenantId: UUID): ConnectionIO[Option[(UUID, String, Option[String], Int)]] =
    sql"""select id, domain, encrypted_credentials, key_version
          from workspace_integrations where tenant_id = $tenantId and deleted_at is null limit 1"""
      .query[(UUID, String, Option[String], Int)]
      .option

  def connect(
      tenantId: UUID,
      domain: String,
      serviceAccountEmail: String,
      secretsRef: String,
      scopes: List[String],
      createdBy: UUID,
      encryptedCredentials: Option[String] = None
  ): ConnectionIO[UUID] =
    sql"""insert into workspace_integrations
            (tenant_id, domain, service_account_email, secrets_manager_ref, authorized_scopes, encrypted_credentials, key_version, updated_at, created_by)
          values ($tenantId, $domain, $serviceAccountEmail, $secretsRef, $scopes, $encryptedCredentials, 1, now(), $createdBy)
          on conflict (tenant_id, domain) do update set
            service_account_email = excluded.service_account_email,
            secrets_manager_ref = excluded.secrets_manager_ref,
            authorized_scopes = excluded.authorized_scopes,
            encrypted_credentials = coalesce(excluded.encrypted_credentials, workspace_integrations.encrypted_credentials),
            key_version = workspace_integrations.key_version + 1,
            updated_at = now(),
            deleted_at = null,
            validation_error = null
          returning id""".query[UUID].unique

  /** Provision or map the 5 canonical operational mailboxes (`deliveries@`, `accounts@`, `house@`, `vendors@`,
    * `concierge@`) into `mail_inboxes` for `tenantId`. If a mailbox for that operational prefix/label already exists in
    * the tenant (e.g. seeded household mailboxes), it is preserved/mapped without duplicating tabs.
    */
  def provisionOperationalMailboxes(
      tenantId: UUID,
      domain: String,
      ownerId: UUID
  ): ConnectionIO[List[String]] = {
    val cleanDomain = domain.trim.toLowerCase
    for {
      existing <-
        sql"select address, label from mail_inboxes where tenant_id = $tenantId and deleted_at is null"
          .query[(String, String)]
          .to[List]
      mapped <- OperationalMailboxSpecs.traverse { case (prefix, label, visibility) =>
        val already = existing.find { case (addr, lbl) =>
          addr.toLowerCase.startsWith(s"$prefix@") || lbl.equalsIgnoreCase(label)
        }
        already match {
          case Some((existingAddr, _)) => existingAddr.pure[ConnectionIO]
          case None =>
            val targetAddr = s"$prefix@$cleanDomain"
            sql"""insert into mail_inboxes (tenant_id, owner_id, address, label, kind, visibility)
                  values ($tenantId, $ownerId, $targetAddr, $label, 'shared', $visibility)
                  on conflict (tenant_id, address) do update set deleted_at = null, visibility = excluded.visibility
                  returning address""".query[String].unique
        }
      }
    } yield mapped
  }

  def listOperationalMailboxes(tenantId: UUID): ConnectionIO[List[String]] =
    sql"""select address from mail_inboxes
          where tenant_id = $tenantId and deleted_at is null and kind = 'shared'
          order by label""".query[String].to[List]

  def setValidated(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update workspace_integrations set validated_at = now(), validation_error = null, updated_at = now() where id = $id and tenant_id = $tenantId".update.run

  def setValidationError(id: UUID, err: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update workspace_integrations set validation_error = $err, validated_at = null, updated_at = now() where id = $id and tenant_id = $tenantId".update.run
}

trait WorkspaceAuth {
  def tokenFor(tenantId: UUID, userEmail: String, scopes: List[String]): IO[String]
}

final class StubWorkspaceAuth(xa: doobie.util.transactor.Transactor[IO]) extends WorkspaceAuth {
  def tokenFor(tenantId: UUID, userEmail: String, scopes: List[String]): IO[String] =
    WorkspaceRepo.find(tenantId).transact(xa).flatMap {
      case None => IO.raiseError(WorkspaceNotConnected(tenantId))
      case Some(_) => IO.pure(s"stub-token:$tenantId:$userEmail:${scopes.mkString(",")}")
    }
}

/** Issue #12 — Live OAuth2 service-account token client with encrypted-credential decryption, RS256 JWT bearer
  * assertion (`urn:ietf:params:oauth:grant-type:jwt-bearer` + `sub` domain-wide delegation), configurable token URI
  * (for embedded HTTP stub integration tests + production `https://oauth2.googleapis.com/token`), key-versioned
  * near-expiry token caching, and optional local demo fallback for synthetic dev keys.
  */
final class HttpWorkspaceAuth private (
    xa: doobie.util.transactor.Transactor[IO],
    httpClient: HttpClient,
    tokenUriOverride: Option[String],
    cryptoSecret: String,
    safetyMarginSeconds: Long,
    allowDemoFallback: Boolean,
    clock: IO[Instant],
    cache: Ref[IO, Map[HttpWorkspaceAuth.CacheKey, HttpWorkspaceAuth.CachedToken]]
) extends WorkspaceAuth {

  def tokenFor(tenantId: UUID, userEmail: String, scopes: List[String]): IO[String] = {
    val normScopes = scopes.map(_.trim).filter(_.nonEmpty).distinct.sorted
    WorkspaceRepo.findEncryptedCredentials(tenantId).transact(xa).flatMap {
      case None => IO.raiseError(WorkspaceNotConnected(tenantId))
      case Some((_, _, None, _)) if allowDemoFallback =>
        IO.pure(s"stub-token:$tenantId:$userEmail:${normScopes.mkString(",")}")
      case Some((_, _, None, _)) =>
        IO.raiseError(
          PermanentIntegrationError("workspace-oauth", 401, "missing encrypted service-account credentials")
        )
      case Some((_, _, Some(sealedCreds), keyVer)) =>
        val ck = HttpWorkspaceAuth.CacheKey(tenantId, userEmail.toLowerCase, normScopes, keyVer)
        for {
          now <- clock
          cached <- cache.get.map(_.get(ck).filter(t => now.plusSeconds(safetyMarginSeconds).isBefore(t.expiresAt)))
          token <- cached match {
            case Some(hit) => IO.pure(hit.accessToken)
            case None =>
              exchangeFreshToken(tenantId, sealedCreds, userEmail, normScopes, now)
                .flatTap { fresh =>
                  // Evict older keyVersion entries for this tenant/user/scopes and store fresh token
                  cache.update { m =>
                    val pruned = m.filterNot { case (k, _) =>
                      k.tenantId == tenantId && k.userEmail == ck.userEmail && k.scopes == normScopes && k.keyVersion != keyVer
                    }
                    pruned.updated(ck, fresh)
                  }
                }
                .map(_.accessToken)
          }
        } yield token
    }
  }

  private def exchangeFreshToken(
      tenantId: UUID,
      sealedCreds: String,
      userEmail: String,
      scopes: List[String],
      now: Instant
  ): IO[HttpWorkspaceAuth.CachedToken] =
    WorkspaceCrypto.decryptCredentials(sealedCreds, tenantId, cryptoSecret) match {
      case Left(err) =>
        IO.raiseError(PermanentIntegrationError("workspace-oauth", 401, err))
      case Right(rawJson) =>
        ServiceAccountKey.parse(rawJson) match {
          case Left(err) =>
            IO.raiseError(PermanentIntegrationError("workspace-oauth", 400, err))
          case Right(saKey) =>
            saKey.parseRsaPrivateKey match {
              case Left(_) if allowDemoFallback =>
                IO.pure(
                  HttpWorkspaceAuth.CachedToken(
                    s"stub-token:$tenantId:$userEmail:${scopes.mkString(",")}",
                    now.plusSeconds(3600L)
                  )
                )
              case Left(err) =>
                IO.raiseError(PermanentIntegrationError("workspace-oauth", 400, err))
              case Right(rsaKey) =>
                val targetUri = tokenUriOverride.getOrElse(saKey.tokenUri)
                ServiceAccountKey.signAssertion(saKey, rsaKey, userEmail, scopes, targetUri, now.getEpochSecond) match {
                  case Left(err) =>
                    IO.raiseError(PermanentIntegrationError("workspace-oauth", 400, err))
                  case Right(assertion) =>
                    val formBody =
                      s"grant_type=${URLEncoder.encode(ServiceAccountKey.GrantType, "UTF-8")}&assertion=${URLEncoder
                          .encode(assertion, "UTF-8")}"
                    IO.blocking {
                      val req = HttpRequest
                        .newBuilder(URI.create(targetUri))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
                        .build()
                      httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                    }.redeemWith(
                      ex =>
                        IO.raiseError(
                          RetryableIntegrationError(
                            "workspace-oauth",
                            None,
                            s"token endpoint unreachable: ${ex.getClass.getSimpleName}"
                          )
                        ),
                      resp => {
                        val code = resp.statusCode()
                        val body = resp.body()
                        val retryAfter = resp
                          .headers()
                          .firstValue("Retry-After")
                          .toScalaOpt
                          .flatMap(v => Try(v.trim.toLong).toOption)
                        if (code >= 200 && code < 300) {
                          parser.parse(body).left.map(_.getMessage).flatMap { j =>
                            val c = j.hcursor
                            for {
                              tok <- c
                                .get[String]("access_token")
                                .left
                                .map(_ => "missing access_token in OAuth2 response")
                              ttl = c.get[Long]("expires_in").getOrElse(3600L)
                            } yield HttpWorkspaceAuth.CachedToken(tok, now.plusSeconds(math.max(60L, ttl)))
                          } match {
                            case Right(ct) => IO.pure(ct)
                            case Left(parseErr) =>
                              IO.raiseError(RetryableIntegrationError("workspace-oauth", Some(code), parseErr))
                          }
                        } else if (code == 429 || code >= 500) {
                          val errMsg = extractOAuthError(body).getOrElse(s"HTTP $code")
                          IO.raiseError(RetryableIntegrationError("workspace-oauth", Some(code), errMsg, retryAfter))
                        } else {
                          val errMsg = extractOAuthError(body).getOrElse(s"HTTP $code")
                          IO.raiseError(PermanentIntegrationError("workspace-oauth", code, errMsg))
                        }
                      }
                    )
                }
            }
        }
    }

  private def extractOAuthError(body: String): Option[String] =
    parser.parse(body).toOption.flatMap { j =>
      val c = j.hcursor
      c.get[String]("error_description")
        .toOption
        .orElse(c.get[String]("error").toOption)
    }

  private implicit class OptionalOps[A](private val o: java.util.Optional[A]) {
    def toScalaOpt: Option[A] = if (o.isPresent) Some(o.get()) else None
  }
}

object HttpWorkspaceAuth {
  final case class CacheKey(tenantId: UUID, userEmail: String, scopes: List[String], keyVersion: Int)
  final case class CachedToken(accessToken: String, expiresAt: Instant)

  def create(
      xa: doobie.util.transactor.Transactor[IO],
      tokenUriOverride: Option[String] = None,
      cryptoSecret: String = WorkspaceCrypto.resolveSecret(),
      safetyMarginSeconds: Long = 60L,
      allowDemoFallback: Boolean = false,
      clock: IO[Instant] = IO.realTimeInstant
  ): IO[HttpWorkspaceAuth] = {
    val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    Ref.of[IO, Map[CacheKey, CachedToken]](Map.empty).map { ref =>
      new HttpWorkspaceAuth(
        xa,
        client,
        tokenUriOverride,
        cryptoSecret,
        safetyMarginSeconds,
        allowDemoFallback,
        clock,
        ref
      )
    }
  }

  def sync(
      xa: doobie.util.transactor.Transactor[IO],
      tokenUriOverride: Option[String] = None,
      cryptoSecret: String = WorkspaceCrypto.resolveSecret(),
      safetyMarginSeconds: Long = 60L,
      allowDemoFallback: Boolean = true,
      clock: IO[Instant] = IO.realTimeInstant
  ): HttpWorkspaceAuth = {
    val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    val ref = Ref.unsafe[IO, Map[CacheKey, CachedToken]](Map.empty)
    new HttpWorkspaceAuth(
      xa,
      client,
      tokenUriOverride,
      cryptoSecret,
      safetyMarginSeconds,
      allowDemoFallback,
      clock,
      ref
    )
  }
}
