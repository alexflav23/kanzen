package com.kanzen.search

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.auth.Principal
import com.kanzen.index.{EntityDocRepo, ScopedDocCandidate}
import doobie.implicits._
import doobie.util.transactor.Transactor

import java.util.UUID

/** Issue #17 — Hybrid Reciprocal Rank Fusion (RRF) combining PostgreSQL full-text search (`ts_rank`) + semantic vector
  * cosine similarity (`cosine_similarity_f8`), strictly filtered by [[SearchAccessFilter]] BEFORE fusion so
  * unauthorized records never influence rankings, confidence scores, or citations.
  */
object HybridSearchService {
  private val RrfK = 60.0
  private val MinSemanticSim = 0.28

  final case class RankedEvidence(
      entityType: String,
      entityId: UUID,
      title: String,
      passage: String,
      sourceDocumentId: Option[UUID],
      route: String,
      rrfScore: Double,
      ftsScore: Double,
      semanticScore: Double,
      confidence: Double
  )

  final case class RetrievalBundle(
      hits: List[RankedEvidence],
      topConfidence: Double
  )

  /** Extract the most relevant window (~220 chars) around query terms from `body`. */
  def extractPassage(title: String, body: String, query: String, maxLen: Int = 220): String = {
    val cleaned = body.stripPrefix(title).stripPrefix(".").stripPrefix(":").trim
    if (cleaned.isEmpty) return title
    if (cleaned.length <= maxLen) return cleaned

    val qStems = HashedSemanticEmbeddingProvider.tokenize(query).map(HashedSemanticEmbeddingProvider.lightStem).toSet
    val sentences = cleaned.split("(?<=[.|!|?])\\s+").map(_.trim).filter(_.nonEmpty)
    val bestSentence =
      if (qStems.isEmpty || sentences.isEmpty) cleaned
      else
        sentences.maxBy { s =>
          val toks = HashedSemanticEmbeddingProvider.tokenize(s).map(HashedSemanticEmbeddingProvider.lightStem)
          toks.count(qStems.contains)
        }

    if (bestSentence.length <= maxLen) bestSentence
    else bestSentence.take(maxLen).reverse.dropWhile(c => c != ' ' && c != '.').reverse.trim + "…"
  }

  private def computeConfidence(ftsRankOpt: Option[Int], ftsScore: Double, semScore: Double): Double = {
    val ftsPart = ftsRankOpt match {
      case Some(0) => math.min(0.92, 0.58 + math.min(0.34, ftsScore * 2.5))
      case Some(r) => math.max(0.45, 0.62 - r * 0.04)
      case None => 0.0
    }
    val semPart =
      if (semScore >= 0.55) math.min(0.92, semScore * 1.15)
      else if (semScore >= 0.34) math.min(0.78, 0.36 + (semScore - 0.34) * 1.6)
      else semScore * 0.85

    val consensusBonus = if (ftsRankOpt.isDefined && semScore >= 0.32) 0.08 else 0.0
    math.min(0.98, math.max(ftsPart, semPart) + consensusBonus)
  }

  private def toDocCandidate(h: SearchHit): ScopedDocCandidate =
    ScopedDocCandidate(
      entityType = h.entityType,
      entityId = h.entityId,
      ownerId = h.ownerId,
      propertyId = h.propertyId,
      visibility = h.visibility,
      title = h.title,
      body = h.subtitle.getOrElse(h.title),
      sourceDocumentId = h.sourceDocumentId,
      tenantId = UUID.fromString("00000000-0000-0000-0000-000000000000"), // stamped below
      score = h.score
    )

  def retrieve(
      xa: Transactor[IO],
      p: Principal,
      query: String,
      limit: Int = 20,
      embedder: EmbeddingProvider = EmbeddingProvider.fromEnvOrDefault()
  ): IO[RetrievalBundle] = {
    val trimmed = query.trim
    if (trimmed.isEmpty) IO.pure(RetrievalBundle(Nil, 0.0))
    else
      for {
        qVec <- embedder.embed(trimmed)
        raw <- (for {
          ctx <- SearchAccessFilter.loadContext(p)
          edFts <- EntityDocRepo.ftsCandidates(trimmed, 60, p.tenantId)
          edSem <- EntityDocRepo.semanticCandidates(qVec, MinSemanticSim, 60, p.tenantId)
          siFts <- SearchRepo.hits(trimmed, p.tenantId)
          siSem <- SearchRepo.semanticHits(qVec, MinSemanticSim, 60, p.tenantId)
        } yield (ctx, edFts, edSem, siFts, siSem)).transact(xa)
      } yield {
        val (ctx, edFts, edSem, siFts, siSem) = raw

        def mergeSource(
            primary: List[ScopedDocCandidate],
            fallback: List[SearchHit]
        ): List[ScopedDocCandidate] = {
          val seen = primary.map(c => (c.entityType, c.entityId)).toSet
          val extras = fallback
            .filterNot(h => seen.contains((h.entityType, h.entityId)))
            .map(h => toDocCandidate(h).copy(tenantId = p.tenantId))
          (primary ++ extras).filter(c =>
            SearchAccessFilter.canViewCandidate(
              ctx,
              c.tenantId,
              c.entityType,
              c.entityId,
              c.ownerId,
              c.propertyId,
              c.visibility
            )
          )
        }

        val allowedFts = mergeSource(edFts, siFts).sortBy(-_.score)
        val allowedSem = mergeSource(edSem, siSem).sortBy(-_.score)

        val ftsByKey: Map[(String, UUID), (ScopedDocCandidate, Int)] =
          allowedFts.zipWithIndex.map { case (c, idx) => (c.entityType, c.entityId) -> (c, idx) }.toMap
        val semByKey: Map[(String, UUID), (ScopedDocCandidate, Int)] =
          allowedSem.zipWithIndex.map { case (c, idx) => (c.entityType, c.entityId) -> (c, idx) }.toMap

        val allKeys = (ftsByKey.keySet ++ semByKey.keySet).toList
        val fused = allKeys
          .map { key =>
            val ftsEntry = ftsByKey.get(key)
            val semEntry = semByKey.get(key)
            val doc = ftsEntry.map(_._1).orElse(semEntry.map(_._1)).get
            val ftsRrf = ftsEntry.fold(0.0) { case (_, idx) => 1.0 / (RrfK + idx + 1) }
            val semRrf = semEntry.fold(0.0) { case (_, idx) => 1.0 / (RrfK + idx + 1) }
            val ftsScore = ftsEntry.fold(0.0)(_._1.score)
            val semScore = semEntry.fold(0.0)(_._1.score)
            val conf = computeConfidence(ftsEntry.map(_._2), ftsScore, semScore)
            val safeBody = SearchAccessFilter.sanitizePassage(ctx, doc.entityType, doc.body)
            val passage = extractPassage(doc.title, safeBody, trimmed)
            val docId =
              if (doc.entityType == "document") Some(doc.entityId)
              else doc.sourceDocumentId
            RankedEvidence(
              entityType = doc.entityType,
              entityId = doc.entityId,
              title = doc.title,
              passage = passage,
              sourceDocumentId = docId,
              route = SearchAccessFilter.routeFor(doc.entityType, doc.entityId, docId),
              rrfScore = ftsRrf + semRrf,
              ftsScore = ftsScore,
              semanticScore = semScore,
              confidence = conf
            )
          }
          .sortBy(e => (-e.rrfScore, -e.confidence))
          .take(limit)

        val topConf = fused.headOption.map(_.confidence).getOrElse(0.0)
        RetrievalBundle(fused, topConf)
      }
  }
}
