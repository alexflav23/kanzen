package com.kanzen.api

import cats.effect.IO
import com.kanzen.auth.DevAuth
import com.kanzen.mail.{OutboundEmail, OutboundEmailRepo}
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.generic.auto._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.net.{URLDecoder, URLEncoder}
import java.nio.charset.StandardCharsets
import java.security.{MessageDigest, SecureRandom}
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** DEV-ONLY — `POST /api/dev/token`, `GET /api/dev/outbox`, and Hosted-UI-compatible OAuth2 PKCE endpoints (`GET
  * /api/dev/oauth2/authorize` + `POST /api/dev/oauth2/token`) so Google Account Chooser, Sign in with Apple, and
  * Enterprise OIDC/SAML redirects run the real browser OAuth2 PKCE + `/auth/callback` loop locally without an in-app
  * email modal. Mounted only when `env=local` (see Main).
  */
object Dev {
  final case class TokenReq(
      email: String,
      role: String,
      provider: Option[String] = None,
      providerSub: Option[String] = None
  )
  final case class TokenResp(token: String, note: String)

  final case class OAuthTokenResp(
      id_token: String,
      access_token: String,
      refresh_token: String,
      token_type: String,
      expires_in: Int
  )

  private final case class PendingAuthCode(
      email: String,
      provider: String,
      providerSub: Option[String],
      codeChallenge: String,
      redirectUri: String,
      expiresAtEpochSec: Long
  )

  private val rng = new SecureRandom()
  private val pendingCodes = new ConcurrentHashMap[String, PendingAuthCode]()
  private val refreshTokens = new ConcurrentHashMap[String, (String, String, Option[String])]()

  private def randomUrlSafe(numBytes: Int): String = {
    val b = new Array[Byte](numBytes)
    rng.nextBytes(b)
    Base64.getUrlEncoder.withoutPadding().encodeToString(b)
  }

  private def s256Challenge(verifier: String): String = {
    val digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.UTF_8))
    Base64.getUrlEncoder.withoutPadding().encodeToString(digest)
  }

  private def escHtml(s: String): String =
    Option(s)
      .getOrElse("")
      .replace("&", "&amp;")
      .replace("<", "&lt;")
      .replace(">", "&gt;")
      .replace("\"", "&quot;")
      .replace("'", "&#39;")

  private def urlEnc(s: String): String =
    URLEncoder.encode(Option(s).getOrElse(""), StandardCharsets.UTF_8.name())

  private def parseFormUrlEncoded(raw: String): Map[String, String] =
    Option(raw)
      .getOrElse("")
      .split('&')
      .iterator
      .filter(_.nonEmpty)
      .flatMap { pair =>
        pair.split("=", 2) match {
          case Array(k, v) =>
            Some(
              URLDecoder.decode(k, StandardCharsets.UTF_8.name()) ->
                URLDecoder.decode(v, StandardCharsets.UTF_8.name())
            )
          case Array(k) =>
            Some(URLDecoder.decode(k, StandardCharsets.UTF_8.name()) -> "")
          case _ => None
        }
      }
      .toMap

  val endpoint: PublicEndpoint[TokenReq, Unit, TokenResp, Any] =
    sttp.tapir.endpoint.post
      .in("api" / "dev" / "token")
      .in(jsonBody[TokenReq])
      .out(jsonBody[TokenResp])
      .summary("DEV ONLY — mint a local JWT for a role or federated Cognito provider (no live Cognito pool)")

  val outboxEndpoint: PublicEndpoint[Option[String], Unit, List[OutboundEmail], Any] =
    sttp.tapir.endpoint.get
      .in("api" / "dev" / "outbox")
      .in(query[Option[String]]("to"))
      .out(jsonBody[List[OutboundEmail]])
      .summary("DEV ONLY — the StubMailer's recorded outbound emails (verification & invite links)")

  val oauthAuthorizeEndpoint: PublicEndpoint[
    (
        Option[String],
        Option[String],
        Option[String],
        Option[String],
        Option[String],
        Option[String],
        Option[String],
        Option[String]
    ),
    Unit,
    String,
    Any
  ] =
    sttp.tapir.endpoint.get
      .in("api" / "dev" / "oauth2" / "authorize")
      .in(query[Option[String]]("client_id"))
      .in(query[Option[String]]("redirect_uri"))
      .in(query[Option[String]]("state"))
      .in(query[Option[String]]("code_challenge"))
      .in(query[Option[String]]("identity_provider"))
      .in(query[Option[String]]("prompt"))
      .in(query[Option[String]]("chosen_email"))
      .in(query[Option[String]]("chosen_provider"))
      .out(htmlBodyUtf8)
      .summary("DEV ONLY — Cognito/Google/Apple OAuth2 PKCE Account Chooser redirect page")

  val oauthTokenEndpoint: PublicEndpoint[String, (StatusCode, ApiError), OAuthTokenResp, Any] =
    sttp.tapir.endpoint.post
      .in("api" / "dev" / "oauth2" / "token")
      .in(stringBody)
      .errorOut(statusCode.and(jsonBody[ApiError]))
      .out(jsonBody[OAuthTokenResp])
      .summary("DEV ONLY — OAuth2 PKCE authorization_code / refresh_token exchange")

  private def renderAccountChooserHtml(
      clientId: String,
      redirectUri: String,
      state: String,
      codeChallenge: String,
      rawProvider: String,
      knownUsers: List[(String, String)]
  ): String = {
    val prov = if (rawProvider.trim.isEmpty) "Google" else rawProvider.trim
    val isApple = prov.equalsIgnoreCase("SignInWithApple") || prov.equalsIgnoreCase("apple")
    val isGoogle = prov.equalsIgnoreCase("Google")
    val isGenericSso = prov.equalsIgnoreCase("SSO")

    val brandTitle =
      if (isGoogle) "Sign in with Google"
      else if (isApple) "Sign in with Apple"
      else if (isGenericSso) "Enterprise Single Sign-On"
      else s"Sign in with ${escHtml(prov)}"

    val chooserHeading =
      if (isGoogle) "Choose an account"
      else if (isApple) "Use your Apple ID to sign in to Kanzen"
      else "Choose your identity provider & account"

    // Build realistic 1-click accounts from non-demo workspace users + clean personal/relay accounts
    val nonDemo = knownUsers.filterNot(_._2.toLowerCase.endsWith("@kanzen.local")).take(4)
    val baseIdentities: List[(String, String, String)] =
      if (nonDemo.nonEmpty) {
        nonDemo
          .flatMap { case (displayName, wsEmail) =>
            val handle = wsEmail.takeWhile(_ != '@').replaceAll("[^a-zA-Z0-9._-]", "").toLowerCase
            if (isGoogle)
              List(
                (displayName, s"$handle@gmail.com", "Personal Google Account"),
                (s"$displayName (Workspace)", wsEmail, "Google Workspace")
              )
            else if (isApple)
              List(
                (displayName, wsEmail, "Share My Email"),
                (displayName, s"$handle.relay@privaterelay.appleid.com", "Hide My Email · Private Relay")
              )
            else
              List((displayName, wsEmail, s"${if (isGenericSso) "Okta" else prov} Directory"))
          }
          .distinctBy(_._2)
          .take(5)
      } else {
        if (isGoogle)
          List(
            ("Flavian", "flavian@gmail.com", "Personal Google Account"),
            ("Flavian Workspace", "flv@kanzen.family", "Google Workspace")
          )
        else if (isApple)
          List(
            ("Flavian", "flavian.relay@privaterelay.appleid.com", "Hide My Email · Private Relay"),
            ("Flavian", "flv@kanzen.family", "Share My Email")
          )
        else
          List(("Flavian", "flv@kanzen.family", "Enterprise OIDC"))
      }

    val effectiveProvDefault = if (isGenericSso) "Okta" else prov

    val accountLinksHtml = baseIdentities.zipWithIndex
      .map { case ((name, email, badge), idx) =>
        val initial = name.trim.headOption.map(_.toUpper).getOrElse('U')
        val href =
          s"/api/dev/oauth2/authorize?client_id=${urlEnc(clientId)}&redirect_uri=${urlEnc(redirectUri)}&state=${urlEnc(state)}&code_challenge=${urlEnc(
              codeChallenge
            )}&identity_provider=${urlEnc(effectiveProvDefault)}&chosen_email=${urlEnc(email)}&chosen_provider=${urlEnc(effectiveProvDefault)}"
        s"""<a class="acct-row" href="$href" data-testid="oauth-account-option-$idx" data-email="${escHtml(email)}">
           |  <span class="avatar">$initial</span>
           |  <span class="acct-meta">
           |    <span class="acct-name">${escHtml(name)}</span>
           |    <span class="acct-email">${escHtml(email)}</span>
           |  </span>
           |  <span class="acct-badge">${escHtml(badge)}</span>
           |</a>""".stripMargin
      }
      .mkString("\n")

    val providerSelectHtml =
      if (isGenericSso)
        """<label class="field-lbl" for="custom-prov">Identity Provider</label>
          |<select id="custom-prov" name="chosen_provider" class="txt-in" data-testid="oauth-provider-select">
          |  <option value="Okta">Okta (OIDC)</option>
          |  <option value="Microsoft">Microsoft Entra ID (OIDC)</option>
          |  <option value="saml:AzureAD">Azure AD Enterprise (SAML)</option>
          |</select>""".stripMargin
      else
        s"""<input type="hidden" name="chosen_provider" value="${escHtml(effectiveProvDefault)}" />"""

    val logoSvg =
      if (isGoogle)
        """<svg width="24" height="24" viewBox="0 0 24 24"><path fill="#4285F4" d="M23.49 12.27c0-.79-.07-1.54-.19-2.27H12v4.51h6.47c-.29 1.48-1.14 2.73-2.4 3.58v2.98h3.86c2.26-2.09 3.56-5.17 3.56-8.8z"/><path fill="#34A853" d="M12 24c3.24 0 5.95-1.08 7.93-2.91l-3.86-2.98c-1.08.72-2.45 1.16-4.07 1.16-3.13 0-5.78-2.11-6.73-4.96H1.29v3.07A12 12 0 0 0 12 24z"/><path fill="#FBBC05" d="M5.27 14.31A7.22 7.22 0 0 1 4.9 12c0-.8.14-1.58.37-2.31V6.62H1.29A12 12 0 0 0 0 12c0 1.94.46 3.77 1.29 5.38l3.98-3.07z"/><path fill="#EA4335" d="M12 4.75c1.77 0 3.35.61 4.6 1.8l3.42-3.42C17.95 1.19 15.24 0 12 0A12 12 0 0 0 1.29 6.62l3.98 3.07c.95-2.85 3.6-4.94 6.73-4.94z"/></svg>"""
      else if (isApple)
        """<svg width="24" height="24" viewBox="0 0 24 24" fill="#F5F5F7"><path d="M17.05 20.28c-.98.95-2.05.8-3.08.35-1.09-.46-2.09-.48-3.24 0-1.44.62-2.2.44-3.06-.35C2.79 15.25 3.51 7.59 9.05 7.31c1.35.07 2.29.74 3.08.8 1.18-.24 2.31-.93 3.57-.84 1.51.12 2.65.72 3.4 1.8-3.12 1.87-2.38 5.98.48 7.13-.57 1.5-1.31 2.99-2.54 4.09l.01-.01zM12.03 7.25c-.15-2.23 1.66-4.07 3.74-4.25.29 2.58-2.34 4.5-3.74 4.25z"/></svg>"""
      else
        """<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="#F5F5F7" stroke-width="2"><circle cx="8" cy="15" r="4"/><path d="m10.85 12.15 8.65-8.65"/><path d="m18 5 2 2"/></svg>"""

    s"""<!doctype html>
       |<html lang="en">
       |<head>
       |  <meta charset="utf-8" />
       |  <meta name="viewport" content="width=device-width, initial-scale=1" />
       |  <title>$brandTitle</title>
       |  <style>
       |    * { box-sizing: border-box; }
       |    body {
       |      margin: 0; min-height: 100vh; display: grid; place-items: center; padding: 24px;
       |      font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", "Segoe UI", Roboto, sans-serif;
       |      background: radial-gradient(ellipse at top, #1b2030 0%, #0b0d12 70%); color: #f5f5f7;
       |    }
       |    .card {
       |      width: min(460px, 100%); background: rgba(22, 25, 34, 0.92);
       |      border: 1px solid rgba(255,255,255,0.12); border-radius: 24px;
       |      padding: 34px 32px 28px; box-shadow: 0 28px 80px rgba(0,0,0,0.55);
       |    }
       |    .top { display: flex; align-items: center; justify-content: space-between; padding-bottom: 18px; border-bottom: 1px solid rgba(255,255,255,0.08); margin-bottom: 22px; }
       |    .brand { display: inline-flex; align-items: center; gap: 10px; font-size: 14px; font-weight: 500; color: #d0d5e0; }
       |    .env-pill { font-size: 11px; padding: 3px 9px; border-radius: 999px; background: rgba(255,255,255,0.08); color: #aeb6c8; }
       |    h1 { margin: 0 0 6px; font-size: 24px; font-weight: 600; letter-spacing: -0.02em; }
       |    .sub { margin: 0 0 20px; font-size: 14px; color: #9da6b8; }
       |    .sub strong { color: #f5f5f7; font-weight: 600; }
       |    .acct-list { display: flex; flex-direction: column; border: 1px solid rgba(255,255,255,0.10); border-radius: 16px; overflow: hidden; background: rgba(255,255,255,0.03); }
       |    .acct-row {
       |      display: flex; align-items: center; gap: 14px; padding: 14px 16px;
       |      text-decoration: none; color: inherit; border-bottom: 1px solid rgba(255,255,255,0.07);
       |      transition: background 0.14s ease;
       |    }
       |    .acct-row:last-child { border-bottom: 0; }
       |    .acct-row:hover { background: rgba(255,255,255,0.08); }
       |    .avatar {
       |      width: 38px; height: 38px; border-radius: 999px; background: linear-gradient(135deg, #4f6ef7, #7c5dfa);
       |      color: #fff; display: grid; place-items: center; font-weight: 600; font-size: 15px; flex-shrink: 0;
       |    }
       |    .acct-meta { display: flex; flex-direction: column; min-width: 0; flex: 1; }
       |    .acct-name { font-size: 14.5px; font-weight: 600; color: #f5f5f7; }
       |    .acct-email { font-size: 12.5px; color: #9da6b8; overflow: hidden; text-overflow: ellipsis; }
       |    .acct-badge { font-size: 11px; color: #c4cad8; background: rgba(255,255,255,0.08); padding: 3px 8px; border-radius: 999px; white-space: nowrap; }
       |    details { margin-top: 16px; border: 1px solid rgba(255,255,255,0.10); border-radius: 14px; padding: 12px 15px; background: rgba(255,255,255,0.02); }
       |    summary { cursor: pointer; font-size: 13.5px; font-weight: 500; color: #d5dae4; }
       |    .other-form { margin-top: 14px; display: flex; flex-direction: column; gap: 10px; }
       |    .field-lbl { font-size: 12px; color: #9da6b8; }
       |    .txt-in {
       |      width: 100%; height: 46px; padding: 0 14px; border-radius: 11px;
       |      border: 1px solid rgba(255,255,255,0.16); background: rgba(0,0,0,0.35); color: #f5f5f7; font-size: 14.5px;
       |    }
       |    .btn-go {
       |      height: 44px; border-radius: 11px; border: 0; background: #f5f5f7; color: #0b0d12;
       |      font-size: 14px; font-weight: 600; cursor: pointer; margin-top: 4px;
       |    }
       |  </style>
       |</head>
       |<body data-testid="oauth-account-chooser">
       |  <div class="card">
       |    <div class="top">
       |      <span class="brand">$logoSvg <span>$brandTitle</span></span>
       |      <span class="env-pill">OAuth 2.0 · PKCE</span>
       |    </div>
       |    <h1>$chooserHeading</h1>
       |    <p class="sub">to continue to <strong>Kanzen</strong></p>
       |    <div class="acct-list">
       |      $accountLinksHtml
       |    </div>
       |    <details data-testid="oauth-use-another">
       |      <summary>Use another account</summary>
       |      <form class="other-form" method="GET" action="/api/dev/oauth2/authorize">
       |        <input type="hidden" name="client_id" value="${escHtml(clientId)}" />
       |        <input type="hidden" name="redirect_uri" value="${escHtml(redirectUri)}" />
       |        <input type="hidden" name="state" value="${escHtml(state)}" />
       |        <input type="hidden" name="code_challenge" value="${escHtml(codeChallenge)}" />
       |        <input type="hidden" name="identity_provider" value="${escHtml(effectiveProvDefault)}" />
       |        $providerSelectHtml
       |        <label class="field-lbl" for="other-email">Account email</label>
       |        <input id="other-email" class="txt-in" type="email" name="chosen_email" required placeholder="name@example.com" data-testid="oauth-other-email-input" />
       |        <button type="submit" class="btn-go" data-testid="oauth-other-submit">Continue</button>
       |      </form>
       |    </details>
       |  </div>
       |</body>
       |</html>""".stripMargin
  }

  def serverEndpoint(dev: DevAuth): ServerEndpoint[Any, IO] =
    endpoint.serverLogicSuccess(req =>
      IO.pure(
        TokenResp(
          dev.mint(req.email, req.role, provider = req.provider, providerSub = req.providerSub),
          "dev token — local only, expires in 12h"
        )
      )
    )

  def outboxServerEndpoint(xa: Transactor[IO]): ServerEndpoint[Any, IO] =
    outboxEndpoint.serverLogicSuccess(to => OutboundEmailRepo.recent(to, 20).transact(xa))

  def oauthServerEndpoints(dev: DevAuth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = {
    val authzEp = oauthAuthorizeEndpoint.serverLogicSuccess {
      case (clientIdOpt, redirectUriOpt, stateOpt, challengeOpt, idpOpt, _, chosenEmailOpt, chosenProvOpt) =>
        val clientId = clientIdOpt.getOrElse("kanzen-local-web")
        val redirectUri = redirectUriOpt.filter(_.nonEmpty).getOrElse("http://localhost:23020/auth/callback")
        val state = stateOpt.getOrElse("")
        val challenge = challengeOpt.getOrElse("")
        val rawProvider = chosenProvOpt.filter(_.nonEmpty).orElse(idpOpt).getOrElse("Google")

        chosenEmailOpt.map(_.trim.toLowerCase).filter(_.contains("@")) match {
          case Some(selectedEmail) =>
            IO.realTimeInstant.map { now =>
              val code = randomUrlSafe(24)
              pendingCodes.put(
                code,
                PendingAuthCode(
                  email = selectedEmail,
                  provider = rawProvider,
                  providerSub = None,
                  codeChallenge = challenge,
                  redirectUri = redirectUri,
                  expiresAtEpochSec = now.getEpochSecond + 300L
                )
              )
              val sep = if (redirectUri.contains("?")) "&" else "?"
              val target =
                s"$redirectUri${sep}code=${urlEnc(code)}${if (state.nonEmpty) s"&state=${urlEnc(state)}" else ""}"
              s"""<!doctype html><html><head><meta charset="utf-8"><script>window.location.replace("${target.replace(
                  "\"",
                  "\\\""
                )}");</script></head><body>Redirecting…</body></html>"""
            }
          case None =>
            sql"select display_name, email from users where deleted_at is null order by created_at desc limit 8"
              .query[(String, String)]
              .to[List]
              .transact(xa)
              .map { users =>
                renderAccountChooserHtml(clientId, redirectUri, state, challenge, rawProvider, users)
              }
        }
    }

    val tokenEp = oauthTokenEndpoint.serverLogic { rawBody =>
      IO.realTimeInstant.map { now =>
        val form = parseFormUrlEncoded(rawBody)
        form.getOrElse("grant_type", "") match {
          case "authorization_code" =>
            val code = form.getOrElse("code", "")
            val verifier = form.getOrElse("code_verifier", "")
            Option(pendingCodes.remove(code)) match {
              case None =>
                Left((StatusCode.BadRequest, ApiError(400, "invalid_grant", "Invalid or expired authorization code.")))
              case Some(p) if p.expiresAtEpochSec < now.getEpochSecond =>
                Left((StatusCode.BadRequest, ApiError(400, "invalid_grant", "Authorization code expired.")))
              case Some(p) if p.codeChallenge.nonEmpty && s256Challenge(verifier) != p.codeChallenge =>
                Left((StatusCode.BadRequest, ApiError(400, "invalid_grant", "PKCE code_verifier mismatch.")))
              case Some(p) =>
                val jwt = dev.mint(p.email, "staff", provider = Some(p.provider), providerSub = p.providerSub)
                val refresh = s"dev-rt-${randomUrlSafe(24)}"
                refreshTokens.put(refresh, (p.email, p.provider, p.providerSub))
                Right(OAuthTokenResp(jwt, jwt, refresh, "Bearer", 3600))
            }
          case "refresh_token" =>
            val rt = form.getOrElse("refresh_token", "")
            Option(refreshTokens.get(rt)) match {
              case None =>
                Left((StatusCode.BadRequest, ApiError(400, "invalid_grant", "Unknown refresh token.")))
              case Some((em, prov, pSub)) =>
                val jwt = dev.mint(em, "staff", provider = Some(prov), providerSub = pSub)
                Right(OAuthTokenResp(jwt, jwt, rt, "Bearer", 3600))
            }
          case other =>
            Left((StatusCode.BadRequest, ApiError(400, "unsupported_grant_type", s"Unsupported grant_type: $other")))
        }
      }
    }

    List(authzEp, tokenEp)
  }
}
