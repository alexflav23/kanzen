package com.kanzen.search

import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

final case class SearchHit(
    entityType: String,
    entityId: UUID,
    title: String,
    subtitle: Option[String],
    ownerId: Option[UUID] = None,
    propertyId: Option[UUID] = None,
    visibility: String = "household",
    sourceDocumentId: Option[UUID] = None,
    score: Double = 0.0
)

/** F28 / Issue #17 — Full-text + semantic search projection repository, strictly tenant-scoped. */
object SearchRepo {
  def index(
      entityType: String,
      entityId: UUID,
      title: String,
      subtitle: Option[String],
      tenantId: UUID = Tenant.DefaultId,
      ownerId: Option[UUID] = None,
      propertyId: Option[UUID] = None,
      visibility: String = "household",
      sourceDocumentId: Option[UUID] = None
  ): ConnectionIO[Int] = {
    if (SearchAccessFilter.ForbiddenLedgerTypes.contains(entityType.toLowerCase)) 0.pure[ConnectionIO]
    else {
      val combinedText = s"$title ${subtitle.getOrElse("")}".trim
      val emb = HashedSemanticEmbeddingProvider.embedSync(combinedText)
      sql"""insert into search_index (
              tenant_id, entity_type, entity_id, owner_id, property_id, visibility,
              source_document_id, title, subtitle, fts, embedding
            )
            values (
              $tenantId, $entityType, $entityId, $ownerId, $propertyId, $visibility,
              $sourceDocumentId, $title, $subtitle, to_tsvector('english', $combinedText), $emb
            )
            on conflict (tenant_id, entity_type, entity_id)
            do update set
              owner_id = coalesce(excluded.owner_id, search_index.owner_id),
              property_id = coalesce(excluded.property_id, search_index.property_id),
              visibility = excluded.visibility,
              source_document_id = coalesce(excluded.source_document_id, search_index.source_document_id),
              title = excluded.title,
              subtitle = excluded.subtitle,
              fts = excluded.fts,
              embedding = excluded.embedding""".update.run
    }
  }

  def search(q: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[(String, String)]] =
    sql"""select entity_type, title from search_index
          where tenant_id = $tenantId and fts @@ plainto_tsquery('english', $q)
          order by ts_rank(fts, plainto_tsquery('english', $q)) desc""".query[(String, String)].to[List]

  /** Direct FTS hits from `search_index` within `tenantId` (enriched with scope/visibility columns). */
  def hits(q: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[SearchHit]] =
    sql"""with tq as (select replace(plainto_tsquery('english', $q)::text, ' & ', ' | ')::tsquery as qv)
          select s.entity_type, s.entity_id, s.title, s.subtitle,
                 s.owner_id, s.property_id, coalesce(s.visibility, 'household'), s.source_document_id,
                 ts_rank(s.fts, tq.qv)::double precision as score
          from search_index s, tq
          where s.tenant_id = $tenantId and tq.qv <> ''::tsquery and s.fts @@ tq.qv
          order by score desc limit 50""".query[SearchHit].to[List]

  def semanticHits(
      queryEmbedding: List[Double],
      minSimilarity: Double,
      limit: Int,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[SearchHit]] =
    if (queryEmbedding.isEmpty || queryEmbedding.forall(_ == 0.0))
      List.empty[SearchHit].pure[ConnectionIO]
    else
      sql"""select s.entity_type, s.entity_id, s.title, s.subtitle,
                   s.owner_id, s.property_id, coalesce(s.visibility, 'household'), s.source_document_id,
                   cosine_similarity_f8(s.embedding, $queryEmbedding) as score
            from search_index s
            where s.tenant_id = $tenantId
              and s.embedding is not null
              and cosine_similarity_f8(s.embedding, $queryEmbedding) >= $minSimilarity
            order by score desc limit $limit""".query[SearchHit].to[List]
}
