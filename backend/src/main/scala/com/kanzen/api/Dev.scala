package com.kanzen.api

import cats.effect.IO
import com.kanzen.auth.DevAuth
import com.kanzen.mail.{OutboundEmail, OutboundEmailRepo}
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.generic.auto._
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

/** DEV-ONLY — `POST /api/dev/token`: mint a local JWT for a role (including simulated federated Cognito providers such
  * as `Google`, `SignInWithApple`, `Okta`, `Microsoft`), so the web app + E2E tests exercise the exact RS256 JWKS +
  * multi-login identity resolution path without a live Cognito pool. Mounted only when `env=local` (see Main).
  */
object Dev {
  final case class TokenReq(
      email: String,
      role: String,
      provider: Option[String] = None,
      providerSub: Option[String] = None
  )
  final case class TokenResp(token: String, note: String)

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
}
