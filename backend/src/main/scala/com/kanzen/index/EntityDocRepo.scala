package com.kanzen.index

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

/** F32 / NL-2 — the RAG index store, strictly scoped to each entity's real `tenantId`. */
final case class RenderedDoc(
    entityType: String,
    entityId: UUID,
    owner: Option[UUID],
    property: Option[UUID],
    visibility: String,
    title: String,
    body: String,
    tenantId: UUID = Tenant.DefaultId
)
final case class DocHit(entityType: String, entityId: UUID, title: String, body: String, rank: Double)

object EntityDocRepo {
  def upsert(d: RenderedDoc): ConnectionIO[Int] =
    sql"""insert into entity_documents (tenant_id, entity_type, entity_id, owner_id, property_id, visibility, title, body, indexed_at)
          values (${d.tenantId}, ${d.entityType}, ${d.entityId}, ${d.owner}, ${d.property}, ${d.visibility}, ${d.title}, ${d.body}, now())
          on conflict (tenant_id, entity_type, entity_id) do update set
            owner_id = excluded.owner_id, property_id = excluded.property_id, visibility = excluded.visibility,
            title = excluded.title, body = excluded.body, indexed_at = now()""".update.run

  def search(
      query: String,
      limit: Int,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[DocHit]] =
    sql"""with q as (select replace(plainto_tsquery('english', $query)::text, ' & ', ' | ')::tsquery as tq)
          select d.entity_type, d.entity_id, d.title, d.body, ts_rank(d.fts, q.tq)
          from entity_documents d, q
          where d.tenant_id = $tenantId and q.tq <> ''::tsquery and d.fts @@ q.tq
          order by ts_rank(d.fts, q.tq) desc
          limit $limit""".query[DocHit].to[List]

  def count(tenantId: UUID): ConnectionIO[Long] =
    sql"select count(*) from entity_documents where tenant_id = $tenantId".query[Long].unique
  def count: ConnectionIO[Long] = count(Tenant.DefaultId)

  def countOf(entityType: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Long] =
    sql"select count(*) from entity_documents where entity_type = $entityType and tenant_id = $tenantId"
      .query[Long]
      .unique
}
