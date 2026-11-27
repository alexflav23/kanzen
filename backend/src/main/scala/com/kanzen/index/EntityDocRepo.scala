package com.kanzen.index

import cats.syntax.all._
import com.kanzen.search.{EmbeddingProvider, HashedSemanticEmbeddingProvider}
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

/** F32 / Issue #17 — Tenant-scoped RAG & hybrid semantic index store (`entity_documents`), preserving provenance back
  * to immutable `documents.id` (`sourceDocumentId`) and storing portable L2-normalized embeddings.
  */
final case class RenderedDoc(
    entityType: String,
    entityId: UUID,
    owner: Option[UUID],
    property: Option[UUID],
    visibility: String,
    title: String,
    body: String,
    tenantId: UUID = Tenant.DefaultId,
    sourceDocumentId: Option[UUID] = None
)

final case class DocHit(
    entityType: String,
    entityId: UUID,
    title: String,
    body: String,
    rank: Double
)

final case class ScopedDocCandidate(
    entityType: String,
    entityId: UUID,
    ownerId: Option[UUID],
    propertyId: Option[UUID],
    visibility: String,
    title: String,
    body: String,
    sourceDocumentId: Option[UUID],
    tenantId: UUID,
    score: Double
)

object EntityDocRepo {
  private def subtitleOf(title: String, body: String): Option[String] = {
    val trimmed = body.stripPrefix(title).stripPrefix(".").stripPrefix(":").trim
    if (trimmed.isEmpty) None
    else Some(if (trimmed.length <= 140) trimmed else trimmed.take(140).trim + "…")
  }

  def upsertWithEmbedding(d: RenderedDoc, embedding: List[Double]): ConnectionIO[Int] = {
    val sub = subtitleOf(d.title, d.body)
    val ftsText = s"${d.title} ${d.body}"
    for {
      n <-
        sql"""insert into entity_documents (
                tenant_id, entity_type, entity_id, owner_id, property_id, visibility,
                title, body, source_document_id, embedding, indexed_at
              )
              values (
                ${d.tenantId}, ${d.entityType}, ${d.entityId}, ${d.owner}, ${d.property}, ${d.visibility},
                ${d.title}, ${d.body}, ${d.sourceDocumentId}, $embedding, now()
              )
              on conflict (tenant_id, entity_type, entity_id) do update set
                owner_id = excluded.owner_id,
                property_id = excluded.property_id,
                visibility = excluded.visibility,
                title = excluded.title,
                body = excluded.body,
                source_document_id = excluded.source_document_id,
                embedding = excluded.embedding,
                indexed_at = now()""".update.run
      _ <-
        sql"""insert into search_index (
                tenant_id, entity_type, entity_id, owner_id, property_id, visibility,
                source_document_id, title, subtitle, fts, embedding
              )
              values (
                ${d.tenantId}, ${d.entityType}, ${d.entityId}, ${d.owner}, ${d.property}, ${d.visibility},
                ${d.sourceDocumentId}, ${d.title}, $sub, to_tsvector('english', $ftsText), $embedding
              )
              on conflict (tenant_id, entity_type, entity_id) do update set
                owner_id = excluded.owner_id,
                property_id = excluded.property_id,
                visibility = excluded.visibility,
                source_document_id = excluded.source_document_id,
                title = excluded.title,
                subtitle = excluded.subtitle,
                fts = excluded.fts,
                embedding = excluded.embedding""".update.run
    } yield n
  }

  def upsert(d: RenderedDoc, embedder: EmbeddingProvider = HashedSemanticEmbeddingProvider): ConnectionIO[Int] =
    upsertWithEmbedding(d, embedder.embedSync(s"${d.title}. ${d.body}"))

  def search(
      query: String,
      limit: Int,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[DocHit]] =
    sql"""with q as (select replace(plainto_tsquery('english', $query)::text, ' & ', ' | ')::tsquery as tq)
          select d.entity_type, d.entity_id, d.title, d.body, ts_rank(d.fts, q.tq)::double precision
          from entity_documents d, q
          where d.tenant_id = $tenantId and q.tq <> ''::tsquery and d.fts @@ q.tq
          order by ts_rank(d.fts, q.tq) desc
          limit $limit""".query[DocHit].to[List]

  def ftsCandidates(
      query: String,
      limit: Int,
      tenantId: UUID
  ): ConnectionIO[List[ScopedDocCandidate]] =
    sql"""with q as (select replace(plainto_tsquery('english', $query)::text, ' & ', ' | ')::tsquery as tq)
          select d.entity_type, d.entity_id, d.owner_id, d.property_id, d.visibility,
                 d.title, d.body, d.source_document_id, d.tenant_id,
                 ts_rank(d.fts, q.tq)::double precision as score
          from entity_documents d, q
          where d.tenant_id = $tenantId and q.tq <> ''::tsquery and d.fts @@ q.tq
          order by score desc
          limit $limit""".query[ScopedDocCandidate].to[List]

  def semanticCandidates(
      queryEmbedding: List[Double],
      minSimilarity: Double,
      limit: Int,
      tenantId: UUID
  ): ConnectionIO[List[ScopedDocCandidate]] =
    if (queryEmbedding.isEmpty || queryEmbedding.forall(_ == 0.0))
      List.empty[ScopedDocCandidate].pure[ConnectionIO]
    else
      sql"""select d.entity_type, d.entity_id, d.owner_id, d.property_id, d.visibility,
                   d.title, d.body, d.source_document_id, d.tenant_id,
                   cosine_similarity_f8(d.embedding, $queryEmbedding) as score
            from entity_documents d
            where d.tenant_id = $tenantId
              and d.embedding is not null
              and cosine_similarity_f8(d.embedding, $queryEmbedding) >= $minSimilarity
            order by score desc
            limit $limit""".query[ScopedDocCandidate].to[List]

  def count(tenantId: UUID): ConnectionIO[Long] =
    sql"select count(*) from entity_documents where tenant_id = $tenantId".query[Long].unique
  def count: ConnectionIO[Long] = count(Tenant.DefaultId)

  def countOf(entityType: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Long] =
    sql"select count(*) from entity_documents where entity_type = $entityType and tenant_id = $tenantId"
      .query[Long]
      .unique
}
