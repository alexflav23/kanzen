package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.search.{EmbeddingProvider, HybridSearchService}
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.generic.auto._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.util.UUID

/** F28 / Issue #17 — Hybrid semantic + full-text search (⌘K). Server-side filtered by tenant, role, grant
  * `property_ids` + user/team property scopes, document `visibility` (`private`, `principal_private`, `hr_private`),
  * and effective impersonated principal.
  */
object Search {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class Hit(
      entityType: String,
      entityId: UUID,
      title: String,
      subtitle: Option[String],
      documentId: Option[UUID] = None,
      route: Option[String] = None
  )
  final case class Results(query: String, hits: List[Hit])

  private val forbidden: (StatusCode, ApiError) = (StatusCode.Forbidden, ApiError(403, "forbidden", "no search access"))

  def search(
      xa: Transactor[IO],
      p: Principal,
      q: String,
      embedder: EmbeddingProvider = EmbeddingProvider.fromEnvOrDefault()
  ): IO[Out[Results]] =
    Authz.forUser(p.userId, p.role, p.tenantId).transact(xa).flatMap { a =>
      if (!a.can(Actions.byKey("search:view"))) IO.pure(Left(forbidden): Out[Results])
      else
        HybridSearchService.retrieve(xa, p, q, limit = 30, embedder = embedder).map { bundle =>
          val hits = bundle.hits.map { ev =>
            val sub = Option(ev.passage).filter(s => s.nonEmpty && s != ev.title)
            Hit(ev.entityType, ev.entityId, ev.title, sub, ev.sourceDocumentId, Some(ev.route))
          }
          Right(Results(q, hits)): Out[Results]
        }
    }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val searchEndpoint = sttp.tapir.endpoint.get
    .securityIn(bearer)
    .in("api" / "search")
    .in(query[String]("q"))
    .errorOut(err)
    .out(jsonBody[Results])
    .summary("Permission- and privacy-filtered hybrid semantic + full-text search (⌘K)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    searchEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (q: String) => search(xa, p, q))
  )

  val endpoints: List[AnyEndpoint] = List(searchEndpoint)
}
