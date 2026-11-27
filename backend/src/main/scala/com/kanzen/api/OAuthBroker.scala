package com.kanzen.api

import cats.effect.IO
import com.kanzen.auth.{Jwks, JwtVerifier}
import io.circe.generic.auto._
import io.circe.parser
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.net.{URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import java.time.Duration
import scala.jdk.CollectionConverters._
import scala.util.Try

/** Real OAuth 2.0 / OIDC discovery & server-side authorization-code exchange for Google (`accounts.google.com` +
  * `oauth2.googleapis.com/token`) alongside AWS Cognito Hosted UI.
  *
  * Reads `.env.local` / `.env` dynamically so adding `GOOGLE_OAUTH_CLIENT_ID` and `GOOGLE_OAUTH_CLIENT_SECRET` enables
  * live redirects to `https://accounts.google.com/o/oauth2/v2/auth` immediately without rebuilding the SPA or
  * restarting the backend.
  */
object OAuthBroker {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class OAuthPublicConfig(
      cognitoHostedDomain: Option[String],
      cognitoClientId: Option[String],
      googleClientId: Option[String],
      appleClientId: Option[String]
  )

  final case class OAuthExchangeReq(
      provider: String,
      code: String,
      codeVerifier: Option[String] = None,
      redirectUri: String
  )

  final case class OAuthExchangeResp(
      idToken: String,
      provider: String,
      email: String
  )

  private val httpClient: HttpClient =
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

  private val dotEnvCandidates = List(
    Paths.get(".env.local"),
    Paths.get(".env"),
    Paths.get("../.env.local"),
    Paths.get("../.env")
  )

  /** Merge `.env` / `.env.local` files (if present) with `sys.env` (explicit `sys.env` wins). */
  def readEnv(): Map[String, String] = {
    val fromFiles = dotEnvCandidates.foldLeft(Map.empty[String, String]) { (acc, p) =>
      if (!Files.isRegularFile(p)) acc
      else {
        val parsed = Try(Files.readAllLines(p, StandardCharsets.UTF_8).asScala.toList)
          .getOrElse(Nil)
          .map(_.trim)
          .filter(l => l.nonEmpty && !l.startsWith("#") && l.contains("="))
          .flatMap { line =>
            val clean = if (line.startsWith("export ")) line.drop(7).trim else line
            val idx = clean.indexOf('=')
            if (idx <= 0) None
            else {
              val k = clean.substring(0, idx).trim
              val rawV = clean.substring(idx + 1).trim
              val v =
                if ((rawV.startsWith("\"") && rawV.endsWith("\"")) || (rawV.startsWith("'") && rawV.endsWith("'")))
                  rawV.substring(1, rawV.length - 1)
                else rawV
              if (acc.contains(k)) None else Some(k -> v)
            }
          }
          .toMap
        acc ++ parsed
      }
    }
    fromFiles ++ sys.env
  }

  private def nonEmpty(env: Map[String, String], keys: String*): Option[String] =
    keys.iterator.flatMap(k => env.get(k).map(_.trim).filter(_.nonEmpty)).nextOption()

  def currentPublicConfig: IO[OAuthPublicConfig] = IO.blocking {
    val env = readEnv()
    OAuthPublicConfig(
      cognitoHostedDomain = nonEmpty(env, "COGNITO_HOSTED_DOMAIN", "VITE_COGNITO_HOSTED_DOMAIN"),
      cognitoClientId = nonEmpty(env, "COGNITO_CLIENT_ID", "VITE_COGNITO_CLIENT_ID"),
      googleClientId = nonEmpty(env, "GOOGLE_OAUTH_CLIENT_ID", "GOOGLE_CLIENT_ID", "VITE_GOOGLE_CLIENT_ID"),
      appleClientId = nonEmpty(env, "APPLE_SERVICES_ID", "VITE_APPLE_CLIENT_ID")
    )
  }

  def dynamicAudiences: IO[List[String]] =
    currentPublicConfig.map { cfg =>
      List(cfg.cognitoClientId, cfg.googleClientId, cfg.appleClientId).flatten.map(_.trim).filter(_.nonEmpty)
    }

  private def urlEnc(s: String): String =
    URLEncoder.encode(s, StandardCharsets.UTF_8.name())

  def exchangeGoogleCode(
      req: OAuthExchangeReq,
      googleJwks: Jwks
  ): IO[Out[OAuthExchangeResp]] =
    IO.blocking(readEnv()).flatMap { env =>
      val clientIdOpt = nonEmpty(env, "GOOGLE_OAUTH_CLIENT_ID", "GOOGLE_CLIENT_ID", "VITE_GOOGLE_CLIENT_ID")
      val clientSecretOpt = nonEmpty(env, "GOOGLE_OAUTH_CLIENT_SECRET", "GOOGLE_CLIENT_SECRET")

      (clientIdOpt, clientSecretOpt) match {
        case (None, _) =>
          IO.pure(
            Left(
              (
                StatusCode.BadRequest,
                ApiError(400, "oauth_not_configured", "GOOGLE_OAUTH_CLIENT_ID is not set in .env or environment.")
              )
            )
          )
        case (_, None) =>
          IO.pure(
            Left(
              (
                StatusCode.BadRequest,
                ApiError(
                  400,
                  "oauth_not_configured",
                  "GOOGLE_OAUTH_CLIENT_SECRET is not set in .env or environment (required by Google Web OAuth clients)."
                )
              )
            )
          )
        case (Some(clientId), Some(clientSecret)) =>
          val basePairs = List(
            "code" -> req.code.trim,
            "client_id" -> clientId,
            "client_secret" -> clientSecret,
            "redirect_uri" -> req.redirectUri.trim,
            "grant_type" -> "authorization_code"
          ) ++ req.codeVerifier.map(_.trim).filter(_.nonEmpty).map("code_verifier" -> _)

          val formBody = basePairs.map { case (k, v) => s"${urlEnc(k)}=${urlEnc(v)}" }.mkString("&")

          IO.blocking {
            val httpReq = HttpRequest
              .newBuilder(URI.create("https://oauth2.googleapis.com/token"))
              .timeout(Duration.ofSeconds(12))
              .header("Content-Type", "application/x-www-form-urlencoded")
              .header("Accept", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
              .build()
            httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
          }.attempt
            .flatMap {
              case Left(err) =>
                IO.pure(
                  Left(
                    (
                      StatusCode.BadGateway,
                      ApiError(
                        502,
                        "google_unreachable",
                        s"Could not reach Google OAuth token endpoint: ${err.getMessage}"
                      )
                    )
                  )
                )
              case Right(resp) if resp.statusCode() < 200 || resp.statusCode() >= 300 =>
                val detail = parser
                  .parse(resp.body())
                  .toOption
                  .flatMap { j =>
                    val c = j.hcursor
                    c.get[String]("error_description").toOption.orElse(c.get[String]("error").toOption)
                  }
                  .getOrElse(s"HTTP ${resp.statusCode()}")
                IO.pure(
                  Left(
                    (
                      StatusCode.BadRequest,
                      ApiError(400, "google_token_exchange_failed", s"Google rejected the authorization code: $detail")
                    )
                  )
                )
              case Right(resp) =>
                val idTokOpt = parser
                  .parse(resp.body())
                  .toOption
                  .flatMap(_.hcursor.get[String]("id_token").toOption)
                  .filter(_.nonEmpty)

                idTokOpt match {
                  case None =>
                    IO.pure(
                      Left(
                        (
                          StatusCode.BadRequest,
                          ApiError(400, "missing_id_token", "Google token response did not contain an id_token.")
                        )
                      )
                    )
                  case Some(idTok) =>
                    JwtVerifier
                      .verify(
                        idTok,
                        googleJwks,
                        "https://accounts.google.com,accounts.google.com",
                        clientId
                      )
                      .map {
                        case Left(vErr) =>
                          Left(
                            (
                              StatusCode.Unauthorized,
                              ApiError(401, "invalid_google_token", s"Google ID token verification failed: $vErr")
                            )
                          )
                        case Right(claims) =>
                          Right(OAuthExchangeResp(idTok, claims.provider, claims.email))
                      }
                }
            }
      }
    }

  private val err = statusCode.and(jsonBody[ApiError])

  val configEndpoint: PublicEndpoint[Unit, (StatusCode, ApiError), OAuthPublicConfig, Any] =
    endpoint.get
      .in("api" / "auth" / "oauth" / "config")
      .errorOut(err)
      .out(jsonBody[OAuthPublicConfig])
      .summary("Public: configured OAuth 2.0 client IDs (AWS Cognito Hosted UI, direct Google OAuth, Apple)")

  val exchangeEndpoint: PublicEndpoint[OAuthExchangeReq, (StatusCode, ApiError), OAuthExchangeResp, Any] =
    endpoint.post
      .in("api" / "auth" / "oauth" / "exchange")
      .in(jsonBody[OAuthExchangeReq])
      .errorOut(err)
      .out(jsonBody[OAuthExchangeResp])
      .summary("Public: exchange an OAuth 2.0 authorization code with Google and verify the returned RS256 ID token")

  def publicServerEndpoints(googleJwks: Jwks): List[ServerEndpoint[Any, IO]] =
    List(
      configEndpoint.serverLogic(_ => currentPublicConfig.map(Right(_): Out[OAuthPublicConfig])),
      exchangeEndpoint.serverLogic { req =>
        req.provider.trim.toLowerCase match {
          case "google" => exchangeGoogleCode(req, googleJwks)
          case other =>
            IO.pure(
              Left(
                (
                  StatusCode.BadRequest,
                  ApiError(400, "unsupported_provider", s"Unsupported direct OAuth provider '$other'.")
                )
              )
            )
        }
      }
    )

  val endpoints: List[AnyEndpoint] = List(configEndpoint, exchangeEndpoint)
}
