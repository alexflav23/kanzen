package com.kanzen.index

import cats.effect.{IO, Temporal}
import cats.syntax.all._
import com.kanzen.events.{Consumer, EventRepo}
import com.kanzen.index.FinanceDocRenderers.{BillDocRenderer, BudgetDocRenderer, ExpenseDocRenderer}
import com.kanzen.s3.ObjectStore
import com.kanzen.search.{EmbeddingProvider, HashedSemanticEmbeddingProvider}
import doobie.ConnectionIO
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor

import java.util.UUID
import scala.concurrent.duration._

/** F32 / Issue #17 — RAG & hybrid semantic indexer. Preserves the real `tenant_id` and `source_document_id` of every
  * rendered entity, strictly excluding raw general ledger tables (`gl_*`, `ledger_*`).
  */
object IndexConsumer extends Consumer {
  val name = "EntityIndexer"

  val ForbiddenLedgerSubjects: Set[String] =
    Set("gl_account", "gl_transaction", "gl_split", "ledger_account", "ledger_posting", "ledger_posting_group")

  def handle(evt: EventRepo.OutboxRow): ConnectionIO[Unit] = {
    val c = evt.payload.hcursor
    val subjType = c.downField("subject").get[String]("type").toOption
    val subjId = c.downField("subject").get[UUID]("id").toOption
    (subjType, subjId) match {
      case (Some(t), _) if ForbiddenLedgerSubjects.contains(t) => ().pure[ConnectionIO]
      case (Some("asset"), Some(id)) => indexForTenant(AssetDocRenderer.render(id), evt.tenantId)
      case (Some("person"), Some(id)) => indexForTenant(PersonDocRenderer.render(id), evt.tenantId)
      case (Some("property"), Some(id)) => indexForTenant(PropertyDocRenderer.render(id), evt.tenantId)
      case (Some("document"), Some(id)) => indexForTenant(DocumentDocRenderer.render(id), evt.tenantId)
      case (Some("receipt"), Some(id)) => indexForTenant(ReceiptDocRenderer.render(id), evt.tenantId)
      case (Some("bill"), Some(id)) => indexForTenant(BillDocRenderer.render(id), evt.tenantId)
      case (Some("expense"), Some(id)) => indexForTenant(ExpenseDocRenderer.render(id), evt.tenantId)
      case (Some("budget"), Some(id)) => indexForTenant(BudgetDocRenderer.render(id), evt.tenantId)
      case _ => ().pure[ConnectionIO]
    }
  }

  private def indexForTenant(rendered: ConnectionIO[Option[RenderedDoc]], expectedTenantId: UUID): ConnectionIO[Unit] =
    rendered.flatMap {
      case Some(doc) if doc.tenantId == expectedTenantId && !ForbiddenLedgerSubjects.contains(doc.entityType) =>
        EntityDocRepo.upsert(doc).void
      case _ => ().pure[ConnectionIO]
    }

  /** Render → upsert (idempotent); a renderer returning None (deleted/missing) is a no-op. */
  def index(rendered: ConnectionIO[Option[RenderedDoc]]): ConnectionIO[Unit] =
    rendered.flatMap {
      case Some(doc) if !ForbiddenLedgerSubjects.contains(doc.entityType) => EntityDocRepo.upsert(doc).void
      case _ => ().pure[ConnectionIO]
    }

  def indexAsset(id: UUID): ConnectionIO[Unit] = index(AssetDocRenderer.render(id))
}

/** F32 / Issue #17 — Reconciles `entity_documents` + `search_index` across all tenants, extracting document bodies from
  * S3 (`ObjectStore`) when available and computing semantic embeddings via [[EmbeddingProvider]].
  */
object IndexReconcile {
  private val dbGroups: List[(ConnectionIO[List[UUID]], UUID => ConnectionIO[Option[RenderedDoc]])] = List(
    (AssetDocRenderer.allIds, AssetDocRenderer.render),
    (PersonDocRenderer.allIds, PersonDocRenderer.render),
    (PropertyDocRenderer.allIds, PropertyDocRenderer.render),
    (ReceiptDocRenderer.allIds, ReceiptDocRenderer.render),
    (BillDocRenderer.allIds, BillDocRenderer.render),
    (ExpenseDocRenderer.allIds, ExpenseDocRenderer.render),
    (BudgetDocRenderer.allIds, BudgetDocRenderer.render)
  )

  def run(xa: Transactor[IO]): IO[Int] =
    runWithStore(xa, None, HashedSemanticEmbeddingProvider)

  def runWithStore(
      xa: Transactor[IO],
      storeOpt: Option[ObjectStore],
      embedder: EmbeddingProvider = EmbeddingProvider.fromEnvOrDefault()
  ): IO[Int] =
    for {
      baseDocs <- dbGroups
        .flatTraverse { case (idsQ, render) =>
          for {
            ids <- idsQ
            docs <- ids.traverse(render)
          } yield docs.flatten
        }
        .transact(xa)
      docIds <- DocumentDocRenderer.allIds.transact(xa)
      fileDocs <- docIds.traverse(id => DocumentDocRenderer.renderWithStore(xa, storeOpt, id)).map(_.flatten)
      allDocs = (baseDocs ++ fileDocs).filterNot(d => IndexConsumer.ForbiddenLedgerSubjects.contains(d.entityType))
      _ <- allDocs.traverse_ { d =>
        embedder.embed(s"${d.title}. ${d.body}").flatMap { emb =>
          EntityDocRepo.upsertWithEmbedding(d, emb).transact(xa).void
        }
      }
    } yield allDocs.size

  def runForTenant(
      xa: Transactor[IO],
      tenantId: UUID,
      storeOpt: Option[ObjectStore] = None,
      embedder: EmbeddingProvider = HashedSemanticEmbeddingProvider
  ): IO[Int] = {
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
        sql"select id from receipts where tenant_id = $tenantId".query[UUID].to[List],
        ReceiptDocRenderer.render
      ),
      (
        sql"select id from bills where deleted_at is null and tenant_id = $tenantId".query[UUID].to[List],
        BillDocRenderer.render
      ),
      (
        sql"select id from expenses where deleted_at is null and tenant_id = $tenantId".query[UUID].to[List],
        ExpenseDocRenderer.render
      ),
      (
        sql"select id from budgets where deleted_at is null and tenant_id = $tenantId".query[UUID].to[List],
        BudgetDocRenderer.render
      )
    )
    for {
      baseDocs <- tenantGroups
        .flatTraverse { case (idsQ, render) =>
          for {
            ids <- idsQ
            docs <- ids.traverse(render)
          } yield docs.flatten
        }
        .transact(xa)
      docIds <- sql"select id from documents where deleted_at is null and tenant_id = $tenantId"
        .query[UUID]
        .to[List]
        .transact(xa)
      fileDocs <- docIds.traverse(id => DocumentDocRenderer.renderWithStore(xa, storeOpt, id)).map(_.flatten)
      allDocs = (baseDocs ++ fileDocs).filter(d =>
        d.tenantId == tenantId && !IndexConsumer.ForbiddenLedgerSubjects.contains(d.entityType)
      )
      _ <- allDocs.traverse_ { d =>
        embedder.embed(s"${d.title}. ${d.body}").flatMap { emb =>
          EntityDocRepo.upsertWithEmbedding(d, emb).transact(xa).void
        }
      }
    } yield allDocs.size
  }

  def loop(xa: Transactor[IO], every: FiniteDuration = 15.seconds)(implicit T: Temporal[IO]): IO[Unit] =
    loopWithStore(xa, None, every)

  def loopWithStore(
      xa: Transactor[IO],
      storeOpt: Option[ObjectStore],
      every: FiniteDuration = 15.seconds
  )(implicit T: Temporal[IO]): IO[Unit] =
    (runWithStore(xa, storeOpt).attempt *> T.sleep(every)).foreverM
}
