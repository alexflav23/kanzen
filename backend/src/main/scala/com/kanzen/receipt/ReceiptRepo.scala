package com.kanzen.receipt

import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.time.{Instant, LocalDate}
import java.util.UUID

final case class Receipt(
    id: UUID,
    kind: String,
    merchant: Option[String],
    totalMinor: Option[Long],
    currency: Option[String],
    status: String
)

final case class ReceiptRecord(
    id: UUID,
    ownerId: Option[UUID],
    kind: String,
    merchant: Option[String],
    totalMinor: Option[Long],
    taxMinor: Option[Long],
    currency: Option[String],
    receiptDate: Option[LocalDate],
    category: Option[String],
    status: String,
    documentId: Option[UUID],
    propertyId: Option[UUID],
    postedExpenseId: Option[UUID],
    createdAt: Instant
)

final case class LineItem(
    id: UUID,
    receiptId: UUID,
    lineNo: Option[Int],
    description: Option[String],
    totalMinor: Option[Long],
    currency: Option[String],
    brandNorm: Option[String],
    suggestedCategory: Option[String],
    confirmedCategory: Option[String],
    status: String
)

final case class ReceiptParseRun(
    id: UUID,
    tenantId: UUID,
    receiptId: UUID,
    runNumber: Int,
    modelVersion: String,
    schemaVersion: String,
    rawExtraction: Json,
    extractedFields: Json,
    overallConfidence: BigDecimal,
    fieldConfidences: Json,
    supersededByRunId: Option[UUID],
    createdAt: Instant
)

final case class MerchantCategoryHint(
    id: UUID,
    tenantId: UUID,
    normalizedMerchant: String,
    displayMerchant: Option[String],
    category: String,
    confirmationCount: Int,
    updatedAt: Instant
)

final case class EditableReceiptLine(
    description: String,
    totalMinor: Option[Long],
    currency: Option[String],
    category: Option[String],
    quantity: Option[Double] = None
)

/** F13 / #14 — receipts, line items, versioned OCR parse runs, and tenant-scoped merchant-category hints. Brand
  * normalisation on each line powers product-level spend (F32).
  */
object ReceiptService {

  /** A stable brand/product key from a free-text line: the text before the first digit, lowercased and hyphenated.
    * "Coca-Cola 330ml" → "coca-cola".
    */
  def brandNorm(description: String): String =
    description.takeWhile(c => !c.isDigit).toLowerCase.replaceAll("[^a-z0-9]+", "-").replaceAll("(^-+|-+$)", "")

  def normalizeMerchant(merchant: String): String =
    merchant.trim.toLowerCase.replaceAll("[^a-z0-9]+", " ").trim
}

object ReceiptRepo {
  private val rCols = fr"id, kind, merchant, total_minor, currency, status"
  private val recCols =
    fr"""id, owner_id, kind, merchant, total_minor, tax_minor, currency, receipt_date, category,
         status, document_id, property_id, posted_expense_id, created_at"""
  private val liCols =
    fr"id, receipt_id, line_no, description, total_minor, currency, brand_norm, suggested_category, confirmed_category, status"
  private val runCols =
    fr"""id, tenant_id, receipt_id, run_number, model_version, schema_version, raw_extraction,
         extracted_fields, overall_confidence, field_confidences, superseded_by_run_id, created_at"""
  private val hintCols =
    fr"id, tenant_id, normalized_merchant, display_merchant, category, confirmation_count, updated_at"

  def create(
      ownerId: UUID,
      kind: String,
      merchant: Option[String],
      totalMinor: Option[Long],
      currency: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Receipt] =
    (fr"""insert into receipts (tenant_id, owner_id, kind, merchant, total_minor, currency)
          values ($tenantId, $ownerId, $kind, $merchant, $totalMinor, $currency) returning""" ++ rCols)
      .query[Receipt]
      .unique

  def createRecord(
      ownerId: UUID,
      tenantId: UUID,
      kind: String,
      merchant: Option[String],
      receiptDate: Option[LocalDate],
      totalMinor: Option[Long],
      taxMinor: Option[Long],
      currency: Option[String],
      category: Option[String],
      status: String,
      documentId: Option[UUID],
      propertyId: Option[UUID]
  ): ConnectionIO[ReceiptRecord] =
    (fr"""insert into receipts (
            tenant_id, owner_id, kind, merchant, receipt_date, total_minor, tax_minor,
            currency, category, status, document_id, property_id
          )
          values (
            $tenantId, $ownerId, $kind, $merchant, $receiptDate, $totalMinor, $taxMinor,
            $currency, $category, $status, $documentId, $propertyId
          )
          returning""" ++ recCols).query[ReceiptRecord].unique

  def addLine(
      receiptId: UUID,
      lineNo: Option[Int],
      description: Option[String],
      totalMinor: Option[Long],
      currency: Option[String],
      brandNorm: Option[String],
      suggestedCategory: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[LineItem] =
    (fr"""insert into receipt_line_items (tenant_id, receipt_id, line_no, description, total_minor, currency, brand_norm, suggested_category)
          values ($tenantId, $receiptId, $lineNo, $description, $totalMinor, $currency, $brandNorm, $suggestedCategory)
          returning""" ++ liCols).query[LineItem].unique

  def replaceLines(
      receiptId: UUID,
      linesIn: List[EditableReceiptLine],
      defaultCurrency: Option[String],
      confirmed: Boolean,
      tenantId: UUID
  ): ConnectionIO[List[LineItem]] =
    for {
      _ <- sql"delete from receipt_line_items where receipt_id = $receiptId and tenant_id = $tenantId".update.run
      inserted <- linesIn.zipWithIndex.traverse { case (l, idx) =>
        val bn = Option(ReceiptService.brandNorm(l.description)).filter(_.nonEmpty)
        val ccy = l.currency.orElse(defaultCurrency)
        val confirmedCat = if (confirmed) l.category else None
        val lineStatus = if (confirmed && l.category.isDefined) "confirmed" else "suggested"
        (fr"""insert into receipt_line_items (
                tenant_id, receipt_id, line_no, description, quantity, total_minor, currency,
                brand_norm, suggested_category, confirmed_category, status
              )
              values (
                $tenantId, $receiptId, ${idx + 1}, ${Some(l.description)}, ${l.quantity}, ${l.totalMinor}, $ccy,
                $bn, ${l.category}, $confirmedCat, $lineStatus
              )
              returning""" ++ liCols).query[LineItem].unique
      }
    } yield inserted

  def get(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[Receipt]] =
    (fr"select" ++ rCols ++ fr"from receipts where id = $id and tenant_id = $tenantId").query[Receipt].option

  def getRecord(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[ReceiptRecord]] =
    (fr"select" ++ recCols ++ fr"from receipts where id = $id and tenant_id = $tenantId").query[ReceiptRecord].option

  def list(tenantId: UUID): ConnectionIO[List[Receipt]] =
    (fr"select" ++ rCols ++ fr"from receipts where tenant_id = $tenantId order by created_at desc")
      .query[Receipt]
      .to[List]

  def listRecords(tenantId: UUID): ConnectionIO[List[ReceiptRecord]] =
    (fr"select" ++ recCols ++ fr"from receipts where tenant_id = $tenantId order by created_at desc")
      .query[ReceiptRecord]
      .to[List]

  def list: ConnectionIO[List[Receipt]] = list(Tenant.DefaultId)

  def lines(receiptId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[LineItem]] =
    (fr"select" ++ liCols ++ fr"from receipt_line_items where receipt_id = $receiptId and tenant_id = $tenantId order by line_no")
      .query[LineItem]
      .to[List]

  def lineExists(lineId: UUID, receiptId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from receipt_line_items where id = $lineId and receipt_id = $receiptId and tenant_id = $tenantId)"
      .query[Boolean]
      .unique

  def confirmLine(lineId: UUID, category: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update receipt_line_items set confirmed_category = $category, status = 'confirmed' where id = $lineId and tenant_id = $tenantId".update.run

  /** Append a new versioned parse run (`run_number = max + 1`) and mark any prior active run as superseded by it —
    * never overwriting parse history (#14).
    */
  def recordParseRun(
      tenantId: UUID,
      receiptId: UUID,
      extraction: OcrExtractionResult
  ): ConnectionIO[ReceiptParseRun] =
    for {
      nextNo <-
        sql"select coalesce(max(run_number), 0) + 1 from receipt_parse_runs where receipt_id = $receiptId and tenant_id = $tenantId"
          .query[Int]
          .unique
      run <- (fr"""insert into receipt_parse_runs (
                    tenant_id, receipt_id, run_number, model_version, schema_version,
                    raw_extraction, extracted_fields, overall_confidence, field_confidences
                  )
                  values (
                    $tenantId, $receiptId, $nextNo, ${extraction.modelVersion}, ${extraction.schemaVersion},
                    ${extraction.rawExtraction}, ${extraction.extractedFieldsJson},
                    ${extraction.overallConfidence}, ${extraction.fieldConfidencesJson}
                  )
                  returning""" ++ runCols).query[ReceiptParseRun].unique
      _ <- sql"""update receipt_parse_runs
                 set superseded_by_run_id = ${run.id}
                 where receipt_id = $receiptId
                   and tenant_id = $tenantId
                   and id <> ${run.id}
                   and superseded_by_run_id is null""".update.run
    } yield run

  def parseRuns(receiptId: UUID, tenantId: UUID): ConnectionIO[List[ReceiptParseRun]] =
    (fr"select" ++ runCols ++ fr"from receipt_parse_runs where receipt_id = $receiptId and tenant_id = $tenantId order by run_number desc")
      .query[ReceiptParseRun]
      .to[List]

  def updateExtractedFields(
      receiptId: UUID,
      tenantId: UUID,
      merchant: Option[String],
      receiptDate: Option[LocalDate],
      totalMinor: Option[Long],
      taxMinor: Option[Long],
      currency: Option[String],
      category: Option[String],
      status: String
  ): ConnectionIO[ReceiptRecord] =
    (fr"""update receipts
          set merchant = $merchant,
              receipt_date = $receiptDate,
              total_minor = $totalMinor,
              tax_minor = $taxMinor,
              currency = $currency,
              category = $category,
              status = $status
          where id = $receiptId and tenant_id = $tenantId
          returning""" ++ recCols).query[ReceiptRecord].unique

  def upsertMerchantHint(
      tenantId: UUID,
      merchant: String,
      category: String,
      updatedBy: UUID
  ): ConnectionIO[Option[MerchantCategoryHint]] = {
    val norm = ReceiptService.normalizeMerchant(merchant)
    val cleanCat = category.trim
    if (norm.isEmpty || cleanCat.isEmpty) Option.empty[MerchantCategoryHint].pure[ConnectionIO]
    else
      (fr"""insert into merchant_category_hints (
              tenant_id, normalized_merchant, display_merchant, category, confirmation_count, updated_by, updated_at
            )
            values ($tenantId, $norm, ${Some(merchant.trim)}, $cleanCat, 1, $updatedBy, now())
            on conflict (tenant_id, normalized_merchant) do update set
              display_merchant = excluded.display_merchant,
              category = excluded.category,
              confirmation_count = merchant_category_hints.confirmation_count + 1,
              updated_by = excluded.updated_by,
              updated_at = now()
            returning""" ++ hintCols).query[MerchantCategoryHint].unique.map(Option(_))
  }

  def lookupMerchantHint(tenantId: UUID, merchant: String): ConnectionIO[Option[MerchantCategoryHint]] = {
    val norm = ReceiptService.normalizeMerchant(merchant)
    if (norm.isEmpty) Option.empty[MerchantCategoryHint].pure[ConnectionIO]
    else
      (fr"select" ++ hintCols ++ fr"from merchant_category_hints where tenant_id = $tenantId and normalized_merchant = $norm")
        .query[MerchantCategoryHint]
        .option
  }

  def listMerchantHints(tenantId: UUID): ConnectionIO[List[MerchantCategoryHint]] =
    (fr"select" ++ hintCols ++ fr"from merchant_category_hints where tenant_id = $tenantId order by confirmation_count desc, normalized_merchant")
      .query[MerchantCategoryHint]
      .to[List]

  def setPostedExpense(receiptId: UUID, expenseId: UUID, tenantId: UUID): ConnectionIO[Int] =
    sql"""update receipts
          set posted_expense_id = $expenseId,
              status = 'confirmed'
          where id = $receiptId and tenant_id = $tenantId and posted_expense_id is null""".update.run

  /** Total spend across confirmed/parsed line items for a brand within `tenantId` (F32 product-level spend). */
  def spendByBrand(brandNorm: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Long] =
    sql"select coalesce(sum(total_minor), 0) from receipt_line_items where brand_norm = $brandNorm and tenant_id = $tenantId"
      .query[Long]
      .unique
}
