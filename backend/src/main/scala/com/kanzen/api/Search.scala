package com.kanzen.api

import cats.data.NonEmptyList
import cats.effect.IO
import cats.syntax.all._
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.docs.DocumentRepo
import com.kanzen.property.PropertyRepo
import com.kanzen.s3.ObjectStore
import com.kanzen.search.{EmbeddingProvider, HybridSearchService}
import doobie.ConnectionIO
import doobie.Fragments
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.generic.auto._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.util.UUID

/** F28 / Issues #17 & #28 — Hybrid semantic + full-text search (⌘K) with `small` (`96px`) capability thumbnail URLs.
  * Server-side filtered by tenant, role, grant `property_ids` + user/team property scopes, document `visibility`
  * (`private`, `principal_private`, `hr_private`), and effective impersonated principal.
  */
object Search {
  private type Out[A] = Either[(StatusCode, ApiError), A]
  private val THUMB_TTL = 300

  final case class Hit(
      entityType: String,
      entityId: UUID,
      title: String,
      subtitle: Option[String],
      documentId: Option[UUID] = None,
      route: Option[String] = None,
      thumbnailUrl: Option[String] = None
  )
  final case class Results(query: String, hits: List[Hit])

  private val forbidden: (StatusCode, ApiError) = (StatusCode.Forbidden, ApiError(403, "forbidden", "no search access"))

  private def resolveHeroDocIdsForHits(
      tenantId: UUID,
      hits: List[HybridSearchService.RankedEvidence]
  ): ConnectionIO[Map[(String, UUID), UUID]] = {
    val directDocs: Map[(String, UUID), UUID] = hits.flatMap { h =>
      h.sourceDocumentId.map(did => (h.entityType, h.entityId) -> did)
    }.toMap

    val missingAssetIds = hits.collect {
      case h if h.entityType == "asset" && !directDocs.contains((h.entityType, h.entityId)) => h.entityId
    }.distinct
    val missingPersonIds = hits.collect {
      case h if h.entityType == "person" && !directDocs.contains((h.entityType, h.entityId)) => h.entityId
    }.distinct

    for {
      assetHeroes <- NonEmptyList.fromList(missingAssetIds) match {
        case None => List.empty[(UUID, UUID)].pure[ConnectionIO]
        case Some(nel) =>
          (fr"select id, hero_document_id from assets where tenant_id = $tenantId and deleted_at is null and hero_document_id is not null and" ++
            Fragments.in(fr"id", nel)).query[(UUID, UUID)].to[List]
      }
      personPhotos <- NonEmptyList.fromList(missingPersonIds) match {
        case None => List.empty[(UUID, UUID)].pure[ConnectionIO]
        case Some(nel) =>
          (fr"select id, photo_document_id from users where tenant_id = $tenantId and photo_document_id is not null and" ++
            Fragments.in(fr"id", nel)).query[(UUID, UUID)].to[List]
      }
    } yield directDocs ++
      assetHeroes.map { case (aid, did) => ("asset", aid) -> did } ++
      personPhotos.map { case (uid, did) => ("person", uid) -> did }
  }

  def search(
      xa: Transactor[IO],
      p: Principal,
      q: String,
      embedder: EmbeddingProvider = EmbeddingProvider.fromEnvOrDefault(),
      storeOpt: Option[ObjectStore] = None
  ): IO[Out[Results]] =
    (Authz.forUser(p.userId, p.role, p.tenantId), PropertyRepo.listForPrincipal(p.tenantId, p.userId)).tupled
      .transact(xa)
      .flatMap { case (a, props) =>
        if (!a.can(Actions.byKey("search:view"))) IO.pure(Left(forbidden): Out[Results])
        else {
          val scopedProps = props.map(_.id).toSet
          for {
            bundle <- HybridSearchService.retrieve(xa, p, q, limit = 30, embedder = embedder)
            docMap <-
              if (storeOpt.isEmpty || bundle.hits.isEmpty) IO.pure(Map.empty[(String, UUID), UUID])
              else resolveHeroDocIdsForHits(p.tenantId, bundle.hits).transact(xa)
            urlByDoc <- DocumentRepo.resolvePhotoUrls(
              storeOpt = storeOpt,
              xa = xa,
              p = p,
              authz = a,
              scopedProperties = scopedProps,
              docIds = docMap.values.toSet,
              ttlSeconds = THUMB_TTL,
              sizeOpt = Some("small")
            )
          } yield {
            val hits = bundle.hits.map { ev =>
              val sub = Option(ev.passage).filter(s => s.nonEmpty && s != ev.title)
              val thumbUrl = docMap.get((ev.entityType, ev.entityId)).flatMap(urlByDoc.get)
              Hit(ev.entityType, ev.entityId, ev.title, sub, ev.sourceDocumentId, Some(ev.route), thumbUrl)
            }
            Right(Results(q, hits)): Out[Results]
          }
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
    .summary("Permission- and privacy-filtered hybrid semantic + full-text search (⌘K) with small thumbnails")

  def serverEndpoints(
      a: Auth,
      xa: Transactor[IO],
      storeOpt: Option[ObjectStore] = None
  ): List[ServerEndpoint[Any, IO]] = List(
    searchEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (q: String) => search(xa, p, q, storeOpt = storeOpt))
  )

  val endpoints: List[AnyEndpoint] = List(searchEndpoint)
}
