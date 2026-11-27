package com.kanzen.auth

import cats.effect.IO
import io.circe.{HCursor, parser}
import pdi.jwt.{JwtAlgorithm, JwtCirce}

import java.util.Base64
import scala.util.{Failure, Success, Try}

/** Claims we trust after RS256 + issuer/audience/expiry validation.
  *
  * `provider` is normalized (`cognito_native`, `google`, `apple`, `oidc:<name>`, `saml:<name>`, etc.) from direct
  * Google/Apple OIDC issuers (`https://accounts.google.com`, `https://appleid.apple.com`) or AWS Cognito's `identities`
  * array / `cognito:username` prefix so multi-login identities resolve accurately per provider.
  */
final case class Claims(
    subject: String,
    email: String,
    role: String,
    impersonatedBy: Option[String] = None,
    provider: String = "cognito_native",
    providerSubject: Option[String] = None,
    emailVerified: Boolean = true
)

/** Validates RS256 OIDC JWTs (AWS Cognito, Google OAuth 2.0, Apple Sign-In) against the injected `Jwks`: pick the key
  * by `kid`, verify signature + expiry (`jwt-scala`), then check allowed issuers/audiences.
  */
object JwtVerifier {
  val GoogleIssuers: Set[String] = Set("https://accounts.google.com", "accounts.google.com")
  val AppleIssuers: Set[String] = Set("https://appleid.apple.com")

  def normalizeProvider(rawName: String, rawType: Option[String] = None): String = {
    val clean = Option(rawName).map(_.trim).getOrElse("")
    val lower = clean.toLowerCase
    val tLower = rawType.map(_.trim.toLowerCase).filter(_.nonEmpty)
    lower match {
      case "" | "cognito" | "cognito_native" => "cognito_native"
      case "google" => "google"
      case "signinwithapple" | "apple" => "apple"
      case p if p.startsWith("oidc:") || p.startsWith("saml:") => p
      case p =>
        tLower match {
          case Some("oidc") => s"oidc:$p"
          case Some("saml") => s"saml:$p"
          case _ => p
        }
    }
  }

  def providerLabel(provider: String): String =
    Option(provider).map(_.trim.toLowerCase).getOrElse("cognito_native") match {
      case "google" => "Google"
      case "apple" | "signinwithapple" => "Apple"
      case "cognito_native" | "cognito" => "Workspace email"
      case "passkey" => "Passkey"
      case p if p.startsWith("oidc:") =>
        val name = p.stripPrefix("oidc:")
        s"${name.headOption.map(_.toUpper).getOrElse("")}${name.drop(1)} (OIDC)"
      case p if p.startsWith("saml:") =>
        val name = p.stripPrefix("saml:")
        s"${name.headOption.map(_.toUpper).getOrElse("")}${name.drop(1)} (SAML)"
      case other =>
        s"${other.headOption.map(_.toUpper).getOrElse("")}${other.drop(1)}"
    }

  private def extractFederatedIdentity(
      c: HCursor,
      issuerOpt: Option[String],
      subOpt: Option[String]
  ): (String, Option[String]) = {
    val fromDirectOidcIssuer = issuerOpt.map(_.trim).flatMap {
      case iss if GoogleIssuers.contains(iss) => Some(("google", subOpt.filter(_.nonEmpty)))
      case iss if AppleIssuers.contains(iss) => Some(("apple", subOpt.filter(_.nonEmpty)))
      case _ => None
    }
    val fromIdentities = {
      val idCursor = c.downField("identities").downArray
      val pName = idCursor.get[String]("providerName").toOption.map(_.trim).filter(_.nonEmpty)
      val pType = idCursor.get[String]("providerType").toOption.map(_.trim).filter(_.nonEmpty)
      val uId = idCursor.get[String]("userId").toOption.map(_.trim).filter(_.nonEmpty)
      pName.map(n => (normalizeProvider(n, pType), uId))
    }
    val fromExplicit = c.get[String]("provider").toOption.map(_.trim).filter(_.nonEmpty).map { p =>
      val pSub = c.get[String]("provider_sub").toOption.map(_.trim).filter(_.nonEmpty)
      (normalizeProvider(p, None), pSub)
    }
    val fromCognitoUsername = c.get[String]("cognito:username").toOption.map(_.trim).flatMap {
      case u if u.startsWith("Google_") => Some(("google", Some(u.stripPrefix("Google_")).filter(_.nonEmpty)))
      case u if u.startsWith("SignInWithApple_") =>
        Some(("apple", Some(u.stripPrefix("SignInWithApple_")).filter(_.nonEmpty)))
      case _ => None
    }
    fromDirectOidcIssuer
      .orElse(fromIdentities)
      .orElse(fromExplicit)
      .orElse(fromCognitoUsername)
      .getOrElse(("cognito_native", None))
  }

  private def extractEmailVerified(c: HCursor): Boolean =
    c.get[Boolean]("email_verified")
      .toOption
      .orElse(c.get[String]("email_verified").toOption.map(_.trim.equalsIgnoreCase("true")))
      .getOrElse(true)

  private def kidOf(token: String): Option[String] =
    token
      .split('.')
      .headOption
      .flatMap(h => Try(new String(Base64.getUrlDecoder.decode(h), "UTF-8")).toOption)
      .flatMap(json => parser.parse(json).toOption)
      .flatMap(_.hcursor.get[String]("kid").toOption)

  def verify(token: String, jwks: Jwks, issuer: String, audience: String): IO[Either[String, Claims]] =
    kidOf(token) match {
      case None => IO.pure(Left("malformed token: no kid in header"))
      case Some(kid) =>
        jwks.keyFor(kid).map {
          case None => Left(s"unknown key id: $kid")
          case Some(key) =>
            JwtCirce.decode(token, key, Seq(JwtAlgorithm.RS256)) match {
              case Failure(e) => Left(s"invalid token: ${e.getMessage}")
              case Success(claim) =>
                val allowedIssuers = issuer.split(',').map(_.trim).filter(_.nonEmpty).toSet
                val allowedAudiences = audience.split(',').map(_.trim).filter(_.nonEmpty).toSet
                if (allowedIssuers.nonEmpty && !claim.issuer.exists(allowedIssuers.contains)) Left("bad issuer")
                else if (allowedAudiences.nonEmpty && !claim.audience.exists(_.exists(allowedAudiences.contains)))
                  Left("bad audience")
                else
                  parser
                    .parse(claim.content)
                    .toOption
                    .flatMap { j =>
                      val c = j.hcursor
                      c.get[String]("email").toOption.map { email =>
                        val role = c
                          .get[String]("custom:role")
                          .toOption
                          .orElse(c.get[String]("role").toOption)
                          .getOrElse("staff")
                        val impersonatedBy = c.get[String]("impersonated_by").toOption // act-as: the real admin
                        val (provider, providerSub) = extractFederatedIdentity(c, claim.issuer, claim.subject)
                        val emailVerified = extractEmailVerified(c)
                        Claims(
                          subject = claim.subject.getOrElse(""),
                          email = email,
                          role = role,
                          impersonatedBy = impersonatedBy,
                          provider = provider,
                          providerSubject = providerSub,
                          emailVerified = emailVerified
                        )
                      }
                    }
                    .toRight("missing required claim: email")
            }
        }
    }
}
