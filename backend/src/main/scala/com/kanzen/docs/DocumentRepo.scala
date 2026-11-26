package com.kanzen.docs

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.{Instant, LocalDate}
import java.util.UUID

final case class Document(
    id: UUID,
    name: String,
    category: String,
    contentType: Option[String],
    sizeBytes: Option[Long],
    s3Key: Option[String],
    sha256: Option[String],
    visibility: String,
    source: String,
    propertyId: Option[UUID],
    immutable: Boolean,
    createdAt: Instant
)

/** F05 — in-house evidence store metadata. Originals are immutable (no update path); documents attach polymorphically
  * to any entity within `tenantId`.
  */
object DocumentRepo {
  private val cols =
    fr"id, name, category, content_type, size_bytes, s3_key, sha256, visibility, source, property_id, immutable, created_at"

  def insert(
      id: UUID,
      ownerId: UUID,
      tenantId: UUID,
      name: String,
      category: String,
      contentType: Option[String],
      sizeBytes: Option[Long],
      s3Key: String,
      sha256: String,
      visibility: String,
      source: String,
      propertyId: Option[UUID]
  ): ConnectionIO[Document] =
    (fr"""insert into documents (id, owner_id, tenant_id, name, category, content_type, size_bytes, s3_key, sha256, visibility, source, property_id)
          values ($id, $ownerId, $tenantId, $name, $category, $contentType, $sizeBytes, $s3Key, $sha256, $visibility, $source, $propertyId)
          returning""" ++ cols).query[Document].unique

  def find(id: UUID, tenantId: UUID): ConnectionIO[Option[Document]] =
    (fr"select" ++ cols ++ fr"from documents where id = $id and tenant_id = $tenantId and deleted_at is null")
      .query[Document]
      .option

  def findBySha256(sha: String, tenantId: UUID): ConnectionIO[Option[Document]] =
    (fr"select" ++ cols ++ fr"from documents where sha256 = $sha and tenant_id = $tenantId and deleted_at is null limit 1")
      .query[Document]
      .option

  def list(
      tenantId: UUID,
      category: Option[String],
      q: Option[String],
      from: Option[LocalDate] = None,
      to: Option[LocalDate] = None
  ): ConnectionIO[List[Document]] = {
    val conds = List(
      Some(fr"deleted_at is null"),
      Some(fr"tenant_id = $tenantId"),
      category.map(c => fr"category = $c"),
      q.map(s => fr"name ilike ${"%" + s + "%"}"),
      from.map(d => fr"created_at >= ($d::date)"),
      to.map(d => fr"created_at < ($d::date + interval '1 day')")
    ).flatten
    val where = conds.reduce((a, b) => a ++ fr"and" ++ b)
    (fr"select" ++ cols ++ fr"from documents where" ++ where ++ fr"order by created_at desc").query[Document].to[List]
  }

  def softDelete(id: UUID, tenantId: UUID): ConnectionIO[Int] =
    sql"update documents set deleted_at = now() where id = $id and tenant_id = $tenantId and deleted_at is null".update.run

  def link(
      documentId: UUID,
      targetType: String,
      targetId: UUID,
      role: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""insert into document_links (tenant_id, document_id, target_type, target_id, role)
          values ($tenantId, $documentId, $targetType, $targetId, $role)
          on conflict (document_id, target_type, target_id) do update set role = excluded.role""".update.run

  def unlink(
      documentId: UUID,
      targetType: String,
      targetId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""delete from document_links
          where document_id = $documentId and target_type = $targetType and target_id = $targetId and tenant_id = $tenantId""".update.run

  def linksFor(
      targetType: String,
      targetId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[UUID]] =
    sql"""select document_id from document_links
          where target_type = $targetType and target_id = $targetId and tenant_id = $tenantId"""
      .query[UUID]
      .to[List]

  /** The live documents attached to a target, newest first. */
  def documentsFor(targetType: String, targetId: UUID, tenantId: UUID): ConnectionIO[List[Document]] =
    documentsForWithRole(targetType, targetId, tenantId).map(_.map(_._1))

  /** The live documents attached to a target paired with their link role, newest first. */
  def documentsForWithRole(
      targetType: String,
      targetId: UUID,
      tenantId: UUID
  ): ConnectionIO[List[(Document, Option[String])]] =
    sql"""select d.id, d.name, d.category, d.content_type, d.size_bytes, d.s3_key, d.sha256,
                 d.visibility, d.source, d.property_id, d.immutable, d.created_at, dl.role
          from documents d
          join document_links dl on dl.document_id = d.id
          where dl.target_type = $targetType and dl.target_id = $targetId
            and dl.tenant_id = $tenantId and d.tenant_id = $tenantId and d.deleted_at is null
          order by d.created_at desc"""
      .query[(Document, Option[String])]
      .to[List]

  def targetsOf(documentId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[(String, UUID)]] =
    sql"select target_type, target_id from document_links where document_id = $documentId and tenant_id = $tenantId"
      .query[(String, UUID)]
      .to[List]
}
