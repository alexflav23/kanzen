package com.kanzen.api

import cats.effect.IO
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.s3.ObjectStore
import com.kanzen.unfurl.{UnfurlPreview, UnfurlService}
import doobie.util.transactor.Transactor
import io.circe.generic.auto._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

/** W9.4b-iii / Issue #28 — Authorized URL unfurl endpoint (`GET /api/unfurl?url=...`).
  *
  * **Uniform no-leak contract**: unrecognized URLs, nonexistent records, soft-deleted records, cross-tenant records,
  * and records forbidden to the caller ALL return the exact same `404 {"error":"unfurl_unavailable"}` JSON response.
  */
object Unfurl {

  final case class UnfurlError(error: String)

  val Unavailable: (StatusCode, UnfurlError) =
    (StatusCode.NotFound, UnfurlError("unfurl_unavailable"))

  val unfurlEndpoint: Endpoint[String, String, (StatusCode, UnfurlError), UnfurlPreview, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "unfurl")
      .in(query[String]("url"))
      .errorOut(statusCode.and(jsonBody[UnfurlError]))
      .out(jsonBody[UnfurlPreview])
      .summary(
        "Authorized Kanzen URL preview (uniform 404 unfurl_unavailable on unknown/deleted/cross-tenant/forbidden)"
      )

  def resolve(
      xa: Transactor[IO],
      storeOpt: Option[ObjectStore],
      p: Principal,
      url: String
  ): IO[Either[(StatusCode, UnfurlError), UnfurlPreview]] =
    UnfurlService.unfurl(xa, storeOpt, p, url).map {
      case Some(preview) => Right(preview)
      case None => Left(Unavailable)
    }

  def serverEndpoints(
      a: Auth,
      xa: Transactor[IO],
      storeOpt: Option[ObjectStore] = None
  ): List[ServerEndpoint[Any, IO]] =
    List(
      unfurlEndpoint
        .serverSecurityLogic(tok =>
          a.securityLogic(tok).map(_.left.map { case (sc, err) => (sc, UnfurlError(err.code)) })
        )
        .serverLogic(p => (url: String) => resolve(xa, storeOpt, p, url))
    )

  val endpoints: List[AnyEndpoint] = List(unfurlEndpoint)
}
