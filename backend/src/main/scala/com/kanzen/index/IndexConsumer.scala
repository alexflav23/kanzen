package com.kanzen.index

import cats.effect.{IO, Temporal}
import cats.syntax.all._
import com.kanzen.events.{Consumer, EventRepo}
import doobie.ConnectionIO
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor

import java.util.UUID
import scala.concurrent.duration._

/** F32 / NL-2 — the RAG indexer. Preserves the real `tenant_id` of every rendered entity and verifies outbox events
  * never cross tenant boundaries.
  */
object IndexConsumer extends Consumer {
  val name = "EntityIndexer"

  def handle(evt: EventRepo.OutboxRow): ConnectionIO[Unit] = {
    val c = evt.payload.hcursor
    val subjType = c.downField("subject").get[String]("type").toOption
    val subjId = c.downField("subject").get[UUID]("id").toOption
    (subjType, subjId) match {
      case (Some("asset"), Some(id)) => indexForTenant(AssetDocRenderer.render(id), evt.tenantId)
      case (Some("person"), Some(id)) => indexForTenant(PersonDocRenderer.render(id), evt.tenantId)
      case (Some("property"), Some(id)) => indexForTenant(PropertyDocRenderer.render(id), evt.tenantId)
      case (Some("document"), Some(id)) => indexForTenant(DocumentDocRenderer.render(id), evt.tenantId)
      case _ => ().pure[ConnectionIO]
    }
  }

  private def indexForTenant(rendered: ConnectionIO[Option[RenderedDoc]], expectedTenantId: UUID): ConnectionIO[Unit] =
    rendered.flatMap {
      case Some(doc) if doc.tenantId == expectedTenantId => EntityDocRepo.upsert(doc).void
      case _ => ().pure[ConnectionIO]
    }

  /** Render → upsert (idempotent); a renderer returning None (deleted/missing) is a no-op. */
  def index(rendered: ConnectionIO[Option[RenderedDoc]]): ConnectionIO[Unit] =
    rendered.flatMap {
      case Some(doc) => EntityDocRepo.upsert(doc).void
      case None => ().pure[ConnectionIO]
    }

  def indexAsset(id: UUID): ConnectionIO[Unit] = index(AssetDocRenderer.render(id))
}

/** F32 / NL-2 — keep the RAG index complete across all tenants (preserving each entity's own `tenant_id`). */
object IndexReconcile {
  private val groups: List[(ConnectionIO[List[UUID]], UUID => ConnectionIO[Option[RenderedDoc]])] = List(
    (AssetDocRenderer.allIds, AssetDocRenderer.render),
    (PersonDocRenderer.allIds, PersonDocRenderer.render),
    (PropertyDocRenderer.allIds, PropertyDocRenderer.render),
    (DocumentDocRenderer.allIds, DocumentDocRenderer.render)
  )

  def run(xa: Transactor[IO]): IO[Int] =
    groups
      .flatTraverse { case (ids, render) =>
        for {
          xs <- ids
          _ <- xs.traverse_(id => IndexConsumer.index(render(id)))
        } yield xs
      }
      .map(_.size)
      .transact(xa)

  def runForTenant(xa: Transactor[IO], tenantId: UUID): IO[Int] = {
    val tenantGroups: List[(ConnectionIO[List[UUID]], UUID => ConnectionIO[Option[RenderedDoc]])] = List(
      (AssetDocRenderer.allIdsForTenant(tenantId), AssetDocRenderer.render),
      (
        sql"select id from employment_records where deleted_at is null and tenant_id = $tenantId".query[UUID].to[List],
        PersonDocRenderer.render
      ),
      (
        sql"select id from properties where deleted_at is null and tenant_id = $tenantId".query[UUID].to[List],
        PropertyDocRenderer.render
      ),
      (
        sql"select id from documents where deleted_at is null and tenant_id = $tenantId".query[UUID].to[List],
        DocumentDocRenderer.render
      )
    )
    tenantGroups
      .flatTraverse { case (ids, render) =>
        for {
          xs <- ids
          _ <- xs.traverse_(id => IndexConsumer.index(render(id)))
        } yield xs
      }
      .map(_.size)
      .transact(xa)
  }

  def loop(xa: Transactor[IO], every: FiniteDuration = 15.seconds)(implicit T: Temporal[IO]): IO[Unit] =
    (run(xa).attempt *> T.sleep(every)).foreverM
}
