package com.kanzen.auth

import cats.effect.IO
import io.circe.Json
import pdi.jwt.{JwtAlgorithm, JwtCirce, JwtClaim, JwtHeader}

import java.nio.charset.StandardCharsets
import java.security.interfaces.RSAPublicKey
import java.security.{KeyPair, KeyPairGenerator}
import java.time.Clock
import java.util.UUID

/** DEV-ONLY local auth. When `env=local` and no real Cognito pool is configured, the app generates an ephemeral RSA
  * keypair and mints its own RS256 JWTs (via `POST /api/dev/token`), verified against the matching in-memory `Jwks`.
  * Lets the web app + curl exercise the real auth/authz + federated Cognito `identities` claim path without a live
  * pool.
  */
final class DevAuth private (kid: String, kp: KeyPair, issuer: String, audience: String) {
  private implicit val clock: Clock = Clock.systemUTC()

  val jwks: Jwks = Jwks.inMemory(Map(kid -> kp.getPublic.asInstanceOf[RSAPublicKey]))

  private def federatedMeta(rawProvider: String): (String, String, String) = {
    val clean = rawProvider.trim
    clean.toLowerCase match {
      case "google" => ("google", "Google", "Google")
      case "apple" | "signinwithapple" => ("apple", "SignInWithApple", "SignInWithApple")
      case p if p.startsWith("saml:") =>
        val n = clean.drop(5)
        (JwtVerifier.normalizeProvider(n, Some("SAML")), n, "SAML")
      case p if p.startsWith("oidc:") =>
        val n = clean.drop(5)
        (JwtVerifier.normalizeProvider(n, Some("OIDC")), n, "OIDC")
      case _ =>
        (JwtVerifier.normalizeProvider(clean, Some("OIDC")), clean, "OIDC")
    }
  }

  /** Mint a 12h dev token carrying the email + role (and optional Cognito federated `identities` claim when `provider`
    * is supplied). When `impersonatedBy` is set, the token authenticates AS `email` but records the real admin (F02).
    */
  def mint(
      email: String,
      role: String,
      impersonatedBy: Option[String] = None,
      provider: Option[String] = None,
      providerSub: Option[String] = None
  ): String = {
    val cleanEmail = email.trim.toLowerCase
    val rawProv =
      provider.map(_.trim).filter(p => p.nonEmpty && !Set("cognito", "cognito_native").contains(p.toLowerCase))
    val (jwtSubject, extraFields) = rawProv match {
      case None =>
        val sub = providerSub.map(_.trim).filter(_.nonEmpty).getOrElse(email)
        (sub, List("email_verified" -> Json.fromBoolean(true)))
      case Some(p) =>
        val (normProv, cogProvName, cogProvType) = federatedMeta(p)
        val idpUserId = providerSub
          .map(_.trim)
          .filter(_.nonEmpty)
          .getOrElse(
            s"$normProv-${UUID.nameUUIDFromBytes(s"$normProv:$cleanEmail".getBytes(StandardCharsets.UTF_8))}"
          )
        val cognitoPoolSub =
          s"fed-${UUID.nameUUIDFromBytes(s"$normProv:$idpUserId".getBytes(StandardCharsets.UTF_8))}"
        val identityObj = Json.obj(
          "userId" -> Json.fromString(idpUserId),
          "providerName" -> Json.fromString(cogProvName),
          "providerType" -> Json.fromString(cogProvType),
          "primary" -> Json.fromString("true")
        )
        (
          cognitoPoolSub,
          List(
            "email_verified" -> Json.fromBoolean(true),
            "cognito:username" -> Json.fromString(s"${cogProvName}_$idpUserId"),
            "identities" -> Json.arr(identityObj)
          )
        )
    }

    // Real Cognito federated tokens (Google, SignInWithApple, OIDC, SAML) omit `custom:role`;
    // the backend's `Principals.resolve` and `/api/me` supply the authoritative DB role.
    val roleField = if (rawProv.isEmpty) List("custom:role" -> Json.fromString(role)) else Nil
    val fields = List(
      "email" -> Json.fromString(email)
    ) ++ roleField ++ extraFields ++ impersonatedBy.map(a => "impersonated_by" -> Json.fromString(a))
    val content = Json.obj(fields: _*).noSpaces
    val base = JwtClaim(content).about(jwtSubject).issuedNow.expiresIn(43200)
    val withIss = if (issuer.nonEmpty) base.by(issuer) else base
    val claim = if (audience.nonEmpty) withIss.to(audience) else withIss
    JwtCirce.encode(JwtHeader(Some(JwtAlgorithm.RS256), Some("JWT"), None, Some(kid)), claim, kp.getPrivate)
  }
}

object DevAuth {

  /** DEV-ONLY: a *stable* RSA keypair, derived deterministically from a fixed seed, so tokens survive backend restarts
    * (a random per-boot key would invalidate every browser session on each rebuild — "Invalid signature for this
    * token"). This only ever runs when `env=local` with no Cognito pool; real deployments verify against Cognito JWKS
    * and never touch this. The seed is not a secret.
    */
  def generate(issuer: String, audience: String): IO[DevAuth] =
    IO.blocking {
      val rnd = java.security.SecureRandom.getInstance("SHA1PRNG")
      rnd.setSeed("kanzen-dev-local-signing-key-v1".getBytes("UTF-8"))
      val gen = KeyPairGenerator.getInstance("RSA")
      gen.initialize(2048, rnd)
      new DevAuth("dev-local", gen.generateKeyPair(), issuer, audience)
    }
}
