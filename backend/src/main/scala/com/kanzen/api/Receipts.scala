package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.docs.{Document, DocumentRepo}
import com.kanzen.events.Events
import com.kanzen.finance.ExpenseRepo
import com.kanzen.property.PropertyRepo
import com.kanzen.receipt.{
  EditableReceiptLine,
  HttpBedrockReceiptOcr,
  LineItem,
  OcrProviderError,
  ReceiptOcrExtractor,
  ReceiptParseRun,
  ReceiptRecord,
  ReceiptRepo,
  ReceiptService
}
import com.kanzen.s3.ObjectStore
import doobie.ConnectionIO
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.time.{Instant, LocalDate}
import java.util.{Base64, UUID}
import scala.util.Try

/** F13 / #14 — Receipt upload, immutable document preservation, versioned OCR parse runs, human review & edit with
  * tenant-scoped merchant-category learning (#19), and idempotent expense posting.
  */
object Receipts {
  private type Out[A] = Either[(StatusCode, ApiError), A]
  private val PRESIGN_TTL = 300
  private val allowedMimePrefixes = List("image/", "application/pdf", "text/plain", "application/json")

  final case class ReceiptView(
      id: UUID,
      kind: String,
      merchant: Option[String],
      totalMinor: Option[Long],
      currency: Option[String],
      status: String,
      receiptDate: Option[LocalDate] = None,
      taxMinor: Option[Long] = None,
      category: Option[String] = None,
      documentId: Option[UUID] = None,
      propertyId: Option[UUID] = None,
      postedExpenseId: Option[UUID] = None
  )

  final case class LineView(
      id: UUID,
      lineNo: Option[Int],
      description: Option[String],
      totalMinor: Option[Long],
      currency: Option[String],
      brandNorm: Option[String],
      suggestedCategory: Option[String],
      confirmedCategory: Option[String],
      status: String
  )

  final case class SourceDocumentView(
      id: UUID,
      name: String,
      contentType: Option[String],
      sizeBytes: Option[Long],
      sha256: Option[String],
      immutable: Boolean,
      downloadUrl: Option[String],
      expiresInSeconds: Int
  )

  final case class ParseRunView(
      id: UUID,
      runNumber: Int,
      modelVersion: String,
      schemaVersion: String,
      overallConfidence: Double,
      fieldConfidences: Map[String, Double],
      lowConfidenceFields: List[String],
      extractedFields: Json,
      supersededByRunId: Option[UUID],
      createdAt: Instant
  )

  final case class ReceiptDetail(
      receipt: ReceiptView,
      lines: List[LineView],
      document: Option[SourceDocumentView] = None,
      currentParseRun: Option[ParseRunView] = None,
      parseRuns: List[ParseRunView] = Nil,
      lowConfidenceFields: List[String] = Nil
  )

  final case class LineIn(
      description: Option[String],
      totalMinor: Option[Long],
      currency: Option[String],
      suggestedCategory: Option[String]
  )
  final case class CreateReq(
      kind: Option[String],
      merchant: Option[String],
      totalMinor: Option[Long],
      currency: Option[String],
      lines: List[LineIn]
  )

  final case class UploadReceiptReq(
      name: String,
      contentType: String,
      contentBase64: String,
      propertyId: Option[UUID] = None,
      kind: Option[String] = None
  )

  final case class PatchLineReq(
      description: String,
      totalMinor: Option[Long] = None,
      currency: Option[String] = None,
      category: Option[String] = None,
      quantity: Option[Double] = None
  )

  final case class PatchReceiptReq(
      merchant: Option[String] = None,
      receiptDate: Option[LocalDate] = None,
      totalMinor: Option[Long] = None,
      taxMinor: Option[Long] = None,
      currency: Option[String] = None,
      category: Option[String] = None,
      lineItems: Option[List[PatchLineReq]] = None
  )

  final case class PostExpenseReq(
      deductible: Option[Boolean] = None,
      vatReclaimable: Option[Boolean] = None,
      description: Option[String] = None,
      propertyId: Option[UUID] = None
  )

  final case class PostExpenseResult(
      receiptId: UUID,
      expenseId: UUID,
      status: String,
      amountMinor: Long,
      currency: String,
      alreadyPosted: Boolean
  )

  final case class ConfirmReq(category: String)
  final case class SpendResult(brand: String, totalMinor: Long)
  final case class OkResult(ok: Boolean)

  private def rvRecord(r: ReceiptRecord): ReceiptView =
    ReceiptView(
      id = r.id,
      kind = r.kind,
      merchant = r.merchant,
      totalMinor = r.totalMinor,
      currency = r.currency,
      status = r.status,
      receiptDate = r.receiptDate,
      taxMinor = r.taxMinor,
      category = r.category,
      documentId = r.documentId,
      propertyId = r.propertyId,
      postedExpenseId = r.postedExpenseId
    )

  private def lv(l: LineItem): LineView =
    LineView(
      l.id,
      l.lineNo,
      l.description,
      l.totalMinor,
      l.currency,
      l.brandNorm,
      l.suggestedCategory,
      l.confirmedCategory,
      l.status
    )

  private def prv(run: ReceiptParseRun): ParseRunView = {
    val confMap: Map[String, Double] = run.fieldConfidences.asObject
      .map(_.toMap.flatMap { case (k, v) => v.asNumber.map(n => k -> n.toDouble) })
      .getOrElse(Map.empty)
    ParseRunView(
      id = run.id,
      runNumber = run.runNumber,
      modelVersion = run.modelVersion,
      schemaVersion = run.schemaVersion,
      overallConfidence = run.overallConfidence.toDouble,
      fieldConfidences = confMap,
      lowConfidenceFields = ReceiptOcrExtractor.lowConfidenceFieldsFromJson(run.fieldConfidences),
      extractedFields = run.extractedFields,
      supersededByRunId = run.supersededByRunId,
      createdAt = run.createdAt
    )
  }

  private def extOf(name: String): String = {
    val i = name.lastIndexOf('.')
    if (i > 0 && i < name.length - 1) name.substring(i + 1).toLowerCase.take(8) else "bin"
  }

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to receipts"))
  private val notFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such receipt or line."))
  private def badReq(m: String): (StatusCode, ApiError) =
    (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private def badGateway(m: String): (StatusCode, ApiError) =
    (StatusCode.BadGateway, ApiError(502, "ocr_unavailable", m))

  private def buildDetail(
      rec: ReceiptRecord,
      ls: List[LineItem],
      runs: List[ReceiptParseRun],
      docOpt: Option[Document],
      storeOpt: Option[ObjectStore]
  ): IO[ReceiptDetail] = {
    val docViewIO: IO[Option[SourceDocumentView]] = docOpt match {
      case None => IO.pure(None)
      case Some(d) =>
        val urlIO: IO[Option[String]] = (storeOpt, d.s3Key) match {
          case (Some(st), Some(k)) => st.presignGet(k, PRESIGN_TTL).map(Some(_))
          case _ => IO.pure(None)
        }
        urlIO.map { urlOpt =>
          Some(
            SourceDocumentView(
              id = d.id,
              name = d.name,
              contentType = d.contentType,
              sizeBytes = d.sizeBytes,
              sha256 = d.sha256,
              immutable = d.immutable,
              downloadUrl = urlOpt,
              expiresInSeconds = PRESIGN_TTL
            )
          )
        }
    }
    docViewIO.map { dv =>
      val runViews = runs.map(prv)
      val currentRun = runViews.find(_.supersededByRunId.isEmpty).orElse(runViews.headOption)
      val lowConf = currentRun.map(_.lowConfidenceFields).getOrElse(Nil)
      ReceiptDetail(
        receipt = rvRecord(rec),
        lines = ls.map(lv),
        document = dv,
        currentParseRun = currentRun,
        parseRuns = runViews,
        lowConfidenceFields = lowConf
      )
    }
  }

  def create(xa: Transactor[IO], p: Principal, req: CreateReq): IO[Out[ReceiptDetail]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("receipt:create")))
        MutationBoundary.deny[ApiError, ReceiptDetail](
          p,
          "receipt.create",
          "receipt",
          detail = Json.obj("merchant" -> req.merchant.asJson),
          err = forbidden
        )
      else
        MutationBoundary
          .auditedResult(p, "receipt.create", "receipt")(
            for {
              r <- ReceiptRepo.createRecord(
                ownerId = p.userId,
                tenantId = p.tenantId,
                kind = req.kind.getOrElse("receipt"),
                merchant = req.merchant,
                receiptDate = None,
                totalMinor = req.totalMinor,
                taxMinor = None,
                currency = req.currency,
                category = None,
                status = "parsed",
                documentId = None,
                propertyId = None
              )
              ls <- req.lines.zipWithIndex.traverse { case (l, i) =>
                val bn = l.description.map(ReceiptService.brandNorm).filter(_.nonEmpty)
                ReceiptRepo.addLine(
                  r.id,
                  Some(i + 1),
                  l.description,
                  l.totalMinor,
                  l.currency,
                  bn,
                  l.suggestedCategory,
                  p.tenantId
                )
              }
            } yield ReceiptDetail(rvRecord(r), ls.map(lv))
          )(
            targetIdOf = d => Some(d.receipt.id),
            detailOf = d =>
              Json.obj(
                "merchant" -> req.merchant.asJson,
                "totalMinor" -> req.totalMinor.asJson,
                "lineCount" -> d.lines.size.asJson
              ),
            emitEventOf = d =>
              Some(
                (
                  Events.Receipt.Created,
                  d.receipt.id,
                  None,
                  Json.obj(
                    "merchant" -> Json.fromString(req.merchant.getOrElse("")),
                    "totalMinor" -> Json.fromLong(req.totalMinor.getOrElse(0L))
                  )
                )
              )
          )
          .map(Right(_): Out[ReceiptDetail])
    }
    tx.transact(xa)
  }

  def upload(
      xa: Transactor[IO],
      store: ObjectStore,
      p: Principal,
      req: UploadReceiptReq,
      ocr: ReceiptOcrExtractor = HttpBedrockReceiptOcr.fromEnv()
  ): IO[Out[ReceiptDetail]] = {
    val ctLower = req.contentType.trim.toLowerCase
    if (req.name.trim.isEmpty) IO.pure(Left(badReq("name is required")))
    else if (!allowedMimePrefixes.exists(ctLower.startsWith))
      IO.pure(
        Left(badReq(s"Unsupported receipt contentType '${req.contentType}' (expected image/* or application/pdf)"))
      )
    else {
      Try(Base64.getDecoder.decode(req.contentBase64.trim)).toEither match {
        case Left(_) => IO.pure(Left(badReq("contentBase64 is not valid base64")))
        case Right(bytes) if bytes.isEmpty => IO.pure(Left(badReq("Uploaded receipt file is empty")))
        case Right(bytes) =>
          val sha = ObjectStore.sha256Hex(bytes)
          val pre = for {
            authz <- Authz.forUser(p.userId, p.role, p.tenantId)
            scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
            existingDoc <- DocumentRepo.findBySha256(sha, p.tenantId)
          } yield (authz.can(Actions.byKey("receipt:create")), scoped, existingDoc)

          pre.transact(xa).flatMap {
            case (false, _, _) =>
              MutationBoundary
                .deny[ApiError, ReceiptDetail](
                  p,
                  "receipt.upload",
                  "receipt",
                  detail = Json.obj("name" -> req.name.asJson, "sha256" -> sha.asJson),
                  err = forbidden
                )
                .transact(xa)
            case (true, scoped, _) if req.propertyId.exists(pid => !scoped.contains(pid)) =>
              IO.pure(Left(notFound))
            case (true, _, existingDocOpt) =>
              val newDocId = UUID.randomUUID()
              val s3Key = s"receipts/${p.tenantId}/$newDocId/original.${extOf(req.name)}"
              val ensureBlobIO: IO[Unit] = existingDocOpt match {
                case Some(existing) =>
                  existing.s3Key.fold(store.put(s3Key, req.contentType, bytes)) { k =>
                    store.exists(k).flatMap(ex => if (ex) IO.unit else store.put(k, req.contentType, bytes))
                  }
                case None =>
                  store.put(s3Key, req.contentType, bytes)
              }

              ensureBlobIO *> ocr.extract(p.tenantId, req.name, req.contentType, bytes).flatMap {
                case Left(OcrProviderError.ProviderUnavailable(msg)) => IO.pure(Left(badGateway(msg)))
                case Left(OcrProviderError.MalformedExtraction(msg)) => IO.pure(Left(badReq(msg)))
                case Right(extracted) =>
                  val tx = MutationBoundary.auditedResult(p, "receipt.upload", "receipt")(
                    for {
                      doc <- existingDocOpt match {
                        case Some(d) => d.pure[ConnectionIO]
                        case None =>
                          DocumentRepo.insert(
                            id = newDocId,
                            ownerId = p.userId,
                            tenantId = p.tenantId,
                            name = req.name.trim,
                            category = "receipt",
                            contentType = Some(req.contentType.trim),
                            sizeBytes = Some(bytes.length.toLong),
                            s3Key = s3Key,
                            sha256 = sha,
                            visibility = "household",
                            source = "receipt_upload",
                            propertyId = req.propertyId
                          )
                      }
                      learnedHint <- extracted.merchant.fold(
                        Option.empty[com.kanzen.receipt.MerchantCategoryHint].pure[ConnectionIO]
                      )(m => ReceiptRepo.lookupMerchantHint(p.tenantId, m))
                      resolvedCategory = extracted.category.orElse(learnedHint.map(_.category))
                      enrichedExtraction =
                        if (learnedHint.isDefined && extracted.category.isEmpty)
                          extracted.copy(
                            category = resolvedCategory,
                            fieldConfidences = extracted.fieldConfidences.updated("category", BigDecimal("0.91"))
                          )
                        else extracted
                      initialStatus =
                        if (enrichedExtraction.lowConfidenceFields.nonEmpty) "needs_review" else "parsed"
                      rec <- ReceiptRepo.createRecord(
                        ownerId = p.userId,
                        tenantId = p.tenantId,
                        kind = req.kind.getOrElse("receipt"),
                        merchant = enrichedExtraction.merchant,
                        receiptDate = enrichedExtraction.receiptDate,
                        totalMinor = enrichedExtraction.totalMinor,
                        taxMinor = enrichedExtraction.taxMinor,
                        currency = enrichedExtraction.currency,
                        category = resolvedCategory,
                        status = initialStatus,
                        documentId = Some(doc.id),
                        propertyId = req.propertyId
                      )
                      _ <- DocumentRepo.link(doc.id, "receipt", rec.id, Some("source"), p.tenantId)
                      run <- ReceiptRepo.recordParseRun(p.tenantId, rec.id, enrichedExtraction)
                      ls <- ReceiptRepo.replaceLines(
                        receiptId = rec.id,
                        linesIn = enrichedExtraction.lines.map(l =>
                          EditableReceiptLine(
                            description = l.description,
                            totalMinor = l.totalMinor,
                            currency = l.currency.orElse(enrichedExtraction.currency),
                            category = l.suggestedCategory.orElse(resolvedCategory),
                            quantity = l.quantity
                          )
                        ),
                        defaultCurrency = enrichedExtraction.currency,
                        confirmed = false,
                        tenantId = p.tenantId
                      )
                    } yield (rec, ls, List(run), doc)
                  )(
                    targetIdOf = { case (rec, _, _, _) => Some(rec.id) },
                    detailOf = { case (rec, ls, runs, doc) =>
                      Json.obj(
                        "documentId" -> doc.id.asJson,
                        "sha256" -> sha.asJson,
                        "modelVersion" -> runs.head.modelVersion.asJson,
                        "runNumber" -> runs.head.runNumber.asJson,
                        "status" -> rec.status.asJson,
                        "lineCount" -> ls.size.asJson
                      )
                    },
                    emitEventOf = { case (rec, _, _, _) =>
                      Some(
                        (
                          Events.Receipt.Created,
                          rec.id,
                          rec.propertyId,
                          Json.obj(
                            "merchant" -> Json.fromString(rec.merchant.getOrElse("")),
                            "totalMinor" -> Json.fromLong(rec.totalMinor.getOrElse(0L))
                          )
                        )
                      )
                    }
                  )

                  tx.transact(xa).flatMap { case (rec, ls, runs, doc) =>
                    buildDetail(rec, ls, runs, Some(doc), Some(store)).map(Right(_): Out[ReceiptDetail])
                  }
              }
          }
      }
    }
  }

  def reparse(
      xa: Transactor[IO],
      store: ObjectStore,
      p: Principal,
      id: UUID,
      ocr: ReceiptOcrExtractor = HttpBedrockReceiptOcr.fromEnv()
  ): IO[Out[ReceiptDetail]] = {
    val pre = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      recOpt <- ReceiptRepo.getRecord(id, p.tenantId)
      docOpt <- recOpt
        .flatMap(_.documentId)
        .fold(Option.empty[Document].pure[ConnectionIO])(did => DocumentRepo.find(did, p.tenantId))
    } yield (authz.can(Actions.byKey("receipt:parse")) || authz.can(Actions.byKey("receipt:edit")), recOpt, docOpt)

    pre.transact(xa).flatMap {
      case (false, _, _) =>
        MutationBoundary
          .deny[ApiError, ReceiptDetail](p, "receipt.reparse", "receipt", Some(id), err = forbidden)
          .transact(xa)
      case (true, None, _) => IO.pure(Left(notFound))
      case (true, Some(_), None) =>
        IO.pure(Left(badReq("Receipt has no linked source document to re-parse")))
      case (true, Some(rec), Some(doc)) =>
        doc.s3Key.fold(IO.pure(Option.empty[Array[Byte]]))(store.get).flatMap {
          case None => IO.pure(Left(badReq("Source document bytes unavailable in object store")))
          case Some(bytes) =>
            ocr.extract(p.tenantId, doc.name, doc.contentType.getOrElse("application/octet-stream"), bytes).flatMap {
              case Left(OcrProviderError.ProviderUnavailable(msg)) => IO.pure(Left(badGateway(msg)))
              case Left(OcrProviderError.MalformedExtraction(msg)) => IO.pure(Left(badReq(msg)))
              case Right(extracted) =>
                val tx = MutationBoundary.auditedResult(p, "receipt.reparse", "receipt")(
                  for {
                    learnedHint <- extracted.merchant.fold(
                      Option.empty[com.kanzen.receipt.MerchantCategoryHint].pure[ConnectionIO]
                    )(m => ReceiptRepo.lookupMerchantHint(p.tenantId, m))
                    resolvedCategory = extracted.category.orElse(learnedHint.map(_.category)).orElse(rec.category)
                    newStatus =
                      if (rec.postedExpenseId.isDefined) "confirmed"
                      else if (extracted.lowConfidenceFields.nonEmpty) "needs_review"
                      else "parsed"
                    updatedRec <- ReceiptRepo.updateExtractedFields(
                      receiptId = rec.id,
                      tenantId = p.tenantId,
                      merchant = extracted.merchant.orElse(rec.merchant),
                      receiptDate = extracted.receiptDate.orElse(rec.receiptDate),
                      totalMinor = extracted.totalMinor.orElse(rec.totalMinor),
                      taxMinor = extracted.taxMinor.orElse(rec.taxMinor),
                      currency = extracted.currency.orElse(rec.currency),
                      category = resolvedCategory,
                      status = newStatus
                    )
                    newRun <- ReceiptRepo.recordParseRun(p.tenantId, rec.id, extracted)
                    ls <-
                      if (extracted.lines.nonEmpty && rec.postedExpenseId.isEmpty)
                        ReceiptRepo.replaceLines(
                          receiptId = rec.id,
                          linesIn = extracted.lines.map(l =>
                            EditableReceiptLine(
                              description = l.description,
                              totalMinor = l.totalMinor,
                              currency = l.currency.orElse(extracted.currency),
                              category = l.suggestedCategory.orElse(resolvedCategory),
                              quantity = l.quantity
                            )
                          ),
                          defaultCurrency = extracted.currency,
                          confirmed = false,
                          tenantId = p.tenantId
                        )
                      else ReceiptRepo.lines(rec.id, p.tenantId)
                    allRuns <- ReceiptRepo.parseRuns(rec.id, p.tenantId)
                  } yield (updatedRec, ls, newRun, allRuns)
                )(
                  targetIdOf = { case (r, _, _, _) => Some(r.id) },
                  detailOf = { case (_, _, newRun, _) =>
                    Json.obj(
                      "runNumber" -> newRun.runNumber.asJson,
                      "modelVersion" -> newRun.modelVersion.asJson,
                      "schemaVersion" -> newRun.schemaVersion.asJson
                    )
                  }
                )
                tx.transact(xa).flatMap { case (updatedRec, ls, _, allRuns) =>
                  buildDetail(updatedRec, ls, allRuns, Some(doc), Some(store)).map(Right(_): Out[ReceiptDetail])
                }
            }
        }
    }
  }

  def update(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      req: PatchReceiptReq,
      storeOpt: Option[ObjectStore] = None
  ): IO[Out[ReceiptDetail]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      existingOpt <- ReceiptRepo.getRecord(id, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("receipt:edit")))
          MutationBoundary.deny[ApiError, (ReceiptRecord, List[LineItem], List[ReceiptParseRun], Option[Document])](
            p,
            "receipt.update",
            "receipt",
            Some(id),
            err = forbidden
          )
        else
          existingOpt match {
            case None =>
              (Left(notFound): Out[(ReceiptRecord, List[LineItem], List[ReceiptParseRun], Option[Document])])
                .pure[ConnectionIO]
            case Some(existing) =>
              val nextMerchant = req.merchant.map(_.trim).filter(_.nonEmpty).orElse(existing.merchant)
              val nextDate = req.receiptDate.orElse(existing.receiptDate)
              val nextTotal = req.totalMinor.orElse(existing.totalMinor)
              val nextTax = req.taxMinor.orElse(existing.taxMinor)
              val nextCcy = req.currency.map(_.trim.toUpperCase).filter(_.nonEmpty).orElse(existing.currency)
              val nextCategory = req.category.map(_.trim).filter(_.nonEmpty).orElse(existing.category)
              if (nextCcy.exists(_.length != 3))
                (Left(badReq("currency must be a 3-letter ISO-4217 code")): Out[
                  (ReceiptRecord, List[LineItem], List[ReceiptParseRun], Option[Document])
                ]).pure[ConnectionIO]
              else
                MutationBoundary
                  .auditedResult(p, "receipt.update", "receipt")(
                    for {
                      updated <- ReceiptRepo.updateExtractedFields(
                        receiptId = id,
                        tenantId = p.tenantId,
                        merchant = nextMerchant,
                        receiptDate = nextDate,
                        totalMinor = nextTotal,
                        taxMinor = nextTax,
                        currency = nextCcy,
                        category = nextCategory,
                        status = "confirmed"
                      )
                      ls <- req.lineItems match {
                        case Some(items) =>
                          ReceiptRepo.replaceLines(
                            receiptId = id,
                            linesIn = items.map(i =>
                              EditableReceiptLine(
                                description = i.description.trim,
                                totalMinor = i.totalMinor,
                                currency = i.currency.map(_.trim.toUpperCase).orElse(nextCcy),
                                category = i.category.map(_.trim).filter(_.nonEmpty).orElse(nextCategory),
                                quantity = i.quantity
                              )
                            ),
                            defaultCurrency = nextCcy,
                            confirmed = true,
                            tenantId = p.tenantId
                          )
                        case None => ReceiptRepo.lines(id, p.tenantId)
                      }
                      _ <- (nextMerchant, nextCategory).tupled.traverse_ { case (m, c) =>
                        ReceiptRepo.upsertMerchantHint(p.tenantId, m, c, p.userId).void
                      }
                      runs <- ReceiptRepo.parseRuns(id, p.tenantId)
                      doc <- updated.documentId.fold(Option.empty[Document].pure[ConnectionIO])(did =>
                        DocumentRepo.find(did, p.tenantId)
                      )
                    } yield (updated, ls, runs, doc)
                  )(
                    targetIdOf = _ => Some(id),
                    detailOf = { case (u, ls, _, _) =>
                      Json.obj(
                        "merchant" -> u.merchant.asJson,
                        "receiptDate" -> u.receiptDate.map(_.toString).asJson,
                        "totalMinor" -> u.totalMinor.asJson,
                        "taxMinor" -> u.taxMinor.asJson,
                        "currency" -> u.currency.asJson,
                        "category" -> u.category.asJson,
                        "lineCount" -> ls.size.asJson
                      )
                    }
                  )
                  .map(Right(_): Out[(ReceiptRecord, List[LineItem], List[ReceiptParseRun], Option[Document])])
          }
    } yield res

    tx.transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right((updated, ls, runs, doc)) =>
        buildDetail(updated, ls, runs, doc, storeOpt).map(Right(_): Out[ReceiptDetail])
    }
  }

  def postExpense(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      req: PostExpenseReq
  ): IO[Out[PostExpenseResult]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      recOpt <- ReceiptRepo.getRecord(id, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("receipt:edit")) || !authz.can(Actions.byKey("expense:create")))
          MutationBoundary.deny[ApiError, PostExpenseResult](
            p,
            "receipt.post_expense",
            "receipt",
            Some(id),
            err = forbidden
          )
        else
          recOpt match {
            case None => (Left(notFound): Out[PostExpenseResult]).pure[ConnectionIO]
            case Some(rec) =>
              rec.postedExpenseId match {
                case Some(existingExpId) =>
                  ExpenseRepo.get(existingExpId, p.tenantId).flatMap {
                    case Some(exp) =>
                      MutationBoundary
                        .audited(
                          p,
                          "receipt.post_expense",
                          "expense",
                          Some(exp.id),
                          Json.obj("receiptId" -> rec.id.asJson, "alreadyPosted" -> true.asJson)
                        )(
                          PostExpenseResult(
                            receiptId = rec.id,
                            expenseId = exp.id,
                            status = exp.status,
                            amountMinor = exp.amountMinor,
                            currency = exp.currency,
                            alreadyPosted = true
                          ).pure[ConnectionIO]
                        )
                        .map(Right(_): Out[PostExpenseResult])
                    case None =>
                      (Left(badReq("Linked expense could not be resolved")): Out[PostExpenseResult]).pure[ConnectionIO]
                  }
                case None =>
                  rec.totalMinor.filter(_ > 0L) match {
                    case None =>
                      (Left(badReq("Receipt totalMinor must be > 0 before posting to expenses")): Out[
                        PostExpenseResult
                      ]).pure[ConnectionIO]
                    case Some(amountMinor) =>
                      val ccy = rec.currency.filter(_.nonEmpty).getOrElse("GBP")
                      val propId = req.propertyId.orElse(rec.propertyId)
                      val deductible = req.deductible.getOrElse(false)
                      val vatReclaimable = req.vatReclaimable.getOrElse(rec.taxMinor.exists(_ > 0L))
                      val desc = req.description.filter(_.trim.nonEmpty).orElse(rec.category)
                      MutationBoundary
                        .auditedResult(p, "receipt.post_expense", "expense")(
                          for {
                            exp <- ExpenseRepo.submit(
                              ownerId = p.userId,
                              tenantId = p.tenantId,
                              payee = rec.merchant,
                              description = desc,
                              amountMinor = amountMinor,
                              currency = ccy,
                              propertyId = propId,
                              categoryId = None,
                              deductible = deductible,
                              vatReclaimable = vatReclaimable,
                              taxCategory = rec.category,
                              requestedBy = p.userId
                            )
                            _ <- ReceiptRepo.setPostedExpense(rec.id, exp.id, p.tenantId)
                            _ <- rec.documentId.traverse_(docId =>
                              DocumentRepo.link(docId, "expense", exp.id, Some("receipt"), p.tenantId)
                            )
                          } yield PostExpenseResult(
                            receiptId = rec.id,
                            expenseId = exp.id,
                            status = exp.status,
                            amountMinor = exp.amountMinor,
                            currency = exp.currency,
                            alreadyPosted = false
                          )
                        )(
                          targetIdOf = r => Some(r.expenseId),
                          detailOf = r =>
                            Json.obj(
                              "receiptId" -> r.receiptId.asJson,
                              "expenseId" -> r.expenseId.asJson,
                              "amountMinor" -> r.amountMinor.asJson,
                              "currency" -> r.currency.asJson,
                              "status" -> r.status.asJson
                            ),
                          emitEventOf = r =>
                            Some(
                              (
                                Events.Expense.Submitted,
                                r.expenseId,
                                propId,
                                Json.obj(
                                  "receiptId" -> r.receiptId.asJson,
                                  "amountMinor" -> r.amountMinor.asJson,
                                  "currency" -> r.currency.asJson
                                )
                              )
                            )
                        )
                        .map(Right(_): Out[PostExpenseResult])
                  }
              }
          }
    } yield res
    tx.transact(xa)
  }

  def list(xa: Transactor[IO], p: Principal): IO[Out[List[ReceiptView]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("receipt:view"))) (Left(forbidden): Out[List[ReceiptView]]).pure[ConnectionIO]
      else ReceiptRepo.listRecords(p.tenantId).map(rs => Right(rs.map(rvRecord)): Out[List[ReceiptView]])
    }
    tx.transact(xa)
  }

  def detail(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      storeOpt: Option[ObjectStore] = None
  ): IO[Out[ReceiptDetail]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      r <- ReceiptRepo.getRecord(id, p.tenantId)
      ls <- r.fold(List.empty[LineItem].pure[ConnectionIO])(_ => ReceiptRepo.lines(id, p.tenantId))
      runs <- r.fold(List.empty[ReceiptParseRun].pure[ConnectionIO])(_ => ReceiptRepo.parseRuns(id, p.tenantId))
      doc <- r
        .flatMap(_.documentId)
        .fold(Option.empty[Document].pure[ConnectionIO])(did => DocumentRepo.find(did, p.tenantId))
    } yield (authz.can(Actions.byKey("receipt:view")), r, ls, runs, doc)

    tx.transact(xa).flatMap {
      case (false, _, _, _, _) => IO.pure(Left(forbidden))
      case (true, None, _, _, _) => IO.pure(Left(notFound))
      case (true, Some(rec), ls, runs, doc) =>
        buildDetail(rec, ls, runs, doc, storeOpt).map(Right(_): Out[ReceiptDetail])
    }
  }

  def confirmLine(
      xa: Transactor[IO],
      p: Principal,
      receiptId: UUID,
      lineId: UUID,
      category: String
  ): IO[Out[OkResult]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exists <- ReceiptRepo.lineExists(lineId, receiptId, p.tenantId)
      recOpt <-
        if (exists) ReceiptRepo.getRecord(receiptId, p.tenantId)
        else Option.empty[ReceiptRecord].pure[ConnectionIO]
      res <-
        if (!authz.can(Actions.byKey("receipt:edit")))
          MutationBoundary.deny[ApiError, OkResult](
            p,
            "receipt.confirm_line",
            "receipt_line",
            Some(lineId),
            Json.obj("receiptId" -> receiptId.asJson, "category" -> category.asJson),
            forbidden
          )
        else if (!exists) (Left(notFound): Out[OkResult]).pure[ConnectionIO]
        else
          MutationBoundary
            .audited(
              p,
              "receipt.confirm_line",
              "receipt_line",
              Some(lineId),
              Json.obj("receiptId" -> receiptId.asJson, "category" -> category.asJson)
            )(
              for {
                _ <- ReceiptRepo.confirmLine(lineId, category, p.tenantId)
                _ <- recOpt.flatMap(_.merchant).traverse_ { m =>
                  ReceiptRepo.upsertMerchantHint(p.tenantId, m, category, p.userId).void
                }
              } yield OkResult(true)
            )
            .map(Right(_): Out[OkResult])
    } yield res
    tx.transact(xa)
  }

  /** F32 preview — product-level spend across receipt line items by brand within `p.tenantId`. */
  def spend(xa: Transactor[IO], p: Principal, brand: String): IO[Out[SpendResult]] = {
    val key = ReceiptService.brandNorm(brand)
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("receipt:view"))) (Left(forbidden): Out[SpendResult]).pure[ConnectionIO]
      else ReceiptRepo.spendByBrand(key, p.tenantId).map(total => Right(SpendResult(key, total)): Out[SpendResult])
    }
    tx.transact(xa)
  }

  private val err = statusCode.and(jsonBody[ApiError])

  val createEndpoint: Endpoint[String, CreateReq, (StatusCode, ApiError), ReceiptDetail, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "receipts")
      .in(jsonBody[CreateReq])
      .errorOut(err)
      .out(jsonBody[ReceiptDetail])
      .summary("Create a parsed receipt (Manager+)")

  val uploadEndpoint: Endpoint[String, UploadReceiptReq, (StatusCode, ApiError), ReceiptDetail, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "receipts" / "upload")
      .in(jsonBody[UploadReceiptReq])
      .errorOut(err)
      .out(jsonBody[ReceiptDetail])
      .summary("Upload receipt image/PDF, store write-once source document, and run versioned OCR parse (Manager+)")

  val listEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[ReceiptView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "receipts")
      .errorOut(err)
      .out(jsonBody[List[ReceiptView]])
      .summary("Receipts (finance read)")

  val spendEndpoint: Endpoint[String, String, (StatusCode, ApiError), SpendResult, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "receipts" / "spend")
      .in(query[String]("brand"))
      .errorOut(err)
      .out(jsonBody[SpendResult])
      .summary("Product-level spend by brand (F32)")

  val detailEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), ReceiptDetail, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "receipts" / path[UUID]("id"))
      .errorOut(err)
      .out(jsonBody[ReceiptDetail])
      .summary("A receipt + source document metadata + parse-run history + line items")

  val updateEndpoint: Endpoint[String, (UUID, PatchReceiptReq), (StatusCode, ApiError), ReceiptDetail, Any] =
    sttp.tapir.endpoint.patch
      .securityIn(auth.bearer[String]())
      .in("api" / "receipts" / path[UUID]("id"))
      .in(jsonBody[PatchReceiptReq])
      .errorOut(err)
      .out(jsonBody[ReceiptDetail])
      .summary(
        "Review and edit extracted receipt fields + line items; records tenant merchant-category hint (Manager+)"
      )

  val reparseEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), ReceiptDetail, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "receipts" / path[UUID]("id") / "reparse")
      .errorOut(err)
      .out(jsonBody[ReceiptDetail])
      .summary("Re-run OCR extraction as a new versioned parse run superseding prior run (Manager+)")

  val postExpenseEndpoint: Endpoint[String, (UUID, PostExpenseReq), (StatusCode, ApiError), PostExpenseResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "receipts" / path[UUID]("id") / "post-expense")
      .in(jsonBody[PostExpenseReq])
      .errorOut(err)
      .out(jsonBody[PostExpenseResult])
      .summary("Post reviewed receipt to expenses idempotently without creating duplicate expenses (Manager+)")

  val confirmEndpoint: Endpoint[String, (UUID, UUID, ConfirmReq), (StatusCode, ApiError), OkResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "receipts" / path[UUID]("id") / "lines" / path[UUID]("lineId") / "confirm")
      .in(jsonBody[ConfirmReq])
      .errorOut(err)
      .out(jsonBody[OkResult])
      .summary("Confirm a line item's category (Manager+)")

  private lazy val fallbackStore: ObjectStore =
    ObjectStore.inMemory.unsafeRunSync()(cats.effect.unsafe.implicits.global)

  def serverEndpoints(
      a: Auth,
      xa: Transactor[IO],
      storeOpt: Option[ObjectStore] = None,
      ocr: ReceiptOcrExtractor = HttpBedrockReceiptOcr.fromEnv()
  ): List[ServerEndpoint[Any, IO]] = {
    val activeStore = storeOpt.getOrElse(fallbackStore)
    List(
      createEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateReq) => create(xa, p, r)),
      uploadEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => (r: UploadReceiptReq) => upload(xa, activeStore, p, r, ocr)),
      listEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => list(xa, p)),
      spendEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (b: String) => spend(xa, p, b)),
      detailEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => (id: UUID) => detail(xa, p, id, Some(activeStore))),
      updateEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => { case (id, req) => update(xa, p, id, req, Some(activeStore)) }),
      reparseEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => (id: UUID) => reparse(xa, activeStore, p, id, ocr)),
      postExpenseEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => { case (id, req) => postExpense(xa, p, id, req) }),
      confirmEndpoint
        .serverSecurityLogic(a.securityLogic)
        .serverLogic(p => { case (id, lineId, r) => confirmLine(xa, p, id, lineId, r.category) })
    )
  }

  val endpoints: List[AnyEndpoint] = List(
    createEndpoint,
    uploadEndpoint,
    listEndpoint,
    spendEndpoint,
    detailEndpoint,
    updateEndpoint,
    reparseEndpoint,
    postExpenseEndpoint,
    confirmEndpoint
  )
}
