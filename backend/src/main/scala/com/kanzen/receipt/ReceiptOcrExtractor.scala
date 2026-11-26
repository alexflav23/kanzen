package com.kanzen.receipt

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.bank.BankNormalizer
import io.circe.{Decoder, Encoder, Json}
import io.circe.generic.semiauto._
import io.circe.syntax._
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.time.{Duration, LocalDate}
import java.util.{Base64, UUID}
import scala.concurrent.duration._
import scala.math.BigDecimal.RoundingMode
import scala.util.Try

/** Issue #14 — Tenant-safe, observable, retryable OCR & structured receipt extraction adapter.
  *
  *   - [[HttpBedrockReceiptOcr]] calls a configurable HTTP OCR/model endpoint (`java.net.http.HttpClient`) with retry
  *     and structured latency/attempt logging, falling back to [[StructuredReceiptOcr]] when no external endpoint is
  *     configured in local dev.
  *   - [[StructuredReceiptOcr]] deterministically parses JSON/text receipt fixtures and PDFs/images into integer minor
  *     units and per-field confidence scores (`0.00`–`1.00`), flagging any field `< 0.80` for human review.
  */
sealed trait OcrProviderError extends Exception {
  def message: String
  override def getMessage: String = message
}
object OcrProviderError {
  final case class ProviderUnavailable(message: String) extends OcrProviderError
  final case class MalformedExtraction(message: String) extends OcrProviderError
}

final case class ExtractedReceiptLine(
    description: String,
    quantity: Option[Double],
    totalMinor: Option[Long],
    currency: Option[String],
    suggestedCategory: Option[String]
)

object ExtractedReceiptLine {
  implicit val encoder: Encoder[ExtractedReceiptLine] = deriveEncoder
  implicit val decoder: Decoder[ExtractedReceiptLine] = deriveDecoder
}

final case class OcrExtractionResult(
    modelVersion: String,
    schemaVersion: String,
    merchant: Option[String],
    receiptDate: Option[LocalDate],
    totalMinor: Option[Long],
    taxMinor: Option[Long],
    currency: Option[String],
    category: Option[String],
    lines: List[ExtractedReceiptLine],
    overallConfidence: BigDecimal,
    fieldConfidences: Map[String, BigDecimal],
    rawExtraction: Json
) {
  def extractedFieldsJson: Json =
    Json.obj(
      "merchant" -> merchant.asJson,
      "receiptDate" -> receiptDate.map(_.toString).asJson,
      "totalMinor" -> totalMinor.asJson,
      "taxMinor" -> taxMinor.asJson,
      "currency" -> currency.asJson,
      "category" -> category.asJson,
      "lines" -> lines.asJson
    )

  def fieldConfidencesJson: Json =
    Json.fromFields(fieldConfidences.map { case (k, v) => k -> Json.fromBigDecimal(v) })

  def lowConfidenceFields: List[String] =
    ReceiptOcrExtractor.lowConfidenceFields(fieldConfidences)
}

trait ReceiptOcrExtractor {
  def extract(
      tenantId: UUID,
      fileName: String,
      contentType: String,
      bytes: Array[Byte]
  ): IO[Either[OcrProviderError, OcrExtractionResult]]
}

object ReceiptOcrExtractor {
  val SchemaVersion: String = "2026-11-v1"
  val LowConfidenceThreshold: BigDecimal = BigDecimal("0.80")

  def lowConfidenceFields(confidences: Map[String, BigDecimal]): List[String] =
    confidences.collect { case (field, score) if score < LowConfidenceThreshold => field }.toList.sorted

  def lowConfidenceFieldsFromJson(confJson: Json): List[String] =
    confJson.asObject
      .map { obj =>
        obj.toMap
          .collect {
            case (k, v) if v.asNumber.flatMap(_.toBigDecimal).exists(_ < LowConfidenceThreshold) => k
          }
          .toList
          .sorted
      }
      .getOrElse(Nil)
}

/** Deterministic / fixture receipt parser for local dev and reproducible tests. */
object StructuredReceiptOcr extends ReceiptOcrExtractor {
  val ModelVersion: String = "structured-receipt-ocr-v1"

  private val kvMerchant = "(?i)^merchant\\s*:\\s*(.+)$".r
  private val kvDate = "(?i)^date\\s*:\\s*(.+)$".r
  private val kvTotal = "(?i)^total\\s*:\\s*(.+)$".r
  private val kvTax = "(?i)^(?:tax|vat|gst)\\s*:\\s*(.+)$".r
  private val kvCurrency = "(?i)^currency\\s*:\\s*([a-zA-Z]{3})$".r
  private val kvCategory = "(?i)^category\\s*:\\s*(.+)$".r
  private val kvLine = "(?i)^line\\s*:\\s*([^|]+)\\|\\s*([^|]+)(?:\\|\\s*(.+))?$".r
  private val dateInName = "(\\d{4}-\\d{2}-\\d{2})".r

  private def cleanMerchantFromFileName(fileName: String): Option[String] = {
    val base = fileName.replaceAll("\\.[A-Za-z0-9]{1,6}$", "")
    val withoutDate = dateInName.replaceAllIn(base, " ")
    val words = withoutDate
      .replaceAll("[^A-Za-z0-9]+", " ")
      .trim
      .split("\\s+")
      .filter(w =>
        w.nonEmpty && !w.equalsIgnoreCase("receipt") && !w.equalsIgnoreCase("invoice") && !w.forall(_.isDigit)
      )
    if (words.isEmpty) None
    else Some(words.map(w => w.head.toUpper + w.tail.toLowerCase).mkString(" "))
  }

  override def extract(
      tenantId: UUID,
      fileName: String,
      contentType: String,
      bytes: Array[Byte]
  ): IO[Either[OcrProviderError, OcrExtractionResult]] =
    IO.delay {
      val text = new String(bytes, StandardCharsets.UTF_8).trim
      if (text.startsWith("{") && text.endsWith("}")) {
        parseJsonPayload(text, ModelVersion)
      } else {
        Right(parseTextOrBinary(fileName, contentType, text, bytes.length))
      }
    }

  def parseJsonPayload(
      rawBody: String,
      defaultModelVersion: String
  ): Either[OcrProviderError, OcrExtractionResult] =
    io.circe.parser.parse(rawBody) match {
      case Left(err) => Left(OcrProviderError.MalformedExtraction(s"Malformed OCR JSON: ${err.message}"))
      case Right(json) =>
        val hc = json.hcursor
        val modelVer = hc.get[String]("modelVersion").getOrElse(defaultModelVersion)
        val schemaVer = hc.get[String]("schemaVersion").getOrElse(ReceiptOcrExtractor.SchemaVersion)
        val merchant = hc.get[String]("merchant").toOption.map(_.trim).filter(_.nonEmpty)
        val receiptDate = hc
          .get[String]("receiptDate")
          .toOption
          .flatMap(s => BankNormalizer.parseDate(s, None).toOption)
        val totalMinor = hc
          .get[Long]("totalMinor")
          .toOption
          .orElse(hc.get[String]("total").toOption.flatMap(s => BankNormalizer.parseDecimalToMinor(s).toOption))
        val taxMinor = hc
          .get[Long]("taxMinor")
          .toOption
          .orElse(hc.get[String]("tax").toOption.flatMap(s => BankNormalizer.parseDecimalToMinor(s).toOption))
        val currency = hc.get[String]("currency").toOption.map(_.trim.toUpperCase).filter(_.length == 3)
        val category = hc.get[String]("category").toOption.map(_.trim).filter(_.nonEmpty)
        val lines = hc
          .downField("lines")
          .as[List[Json]]
          .getOrElse(Nil)
          .flatMap { lj =>
            val lc = lj.hcursor
            lc.get[String]("description").toOption.map(_.trim).filter(_.nonEmpty).map { desc =>
              val qty = lc.get[Double]("quantity").toOption
              val lMinor = lc
                .get[Long]("totalMinor")
                .toOption
                .orElse(lc.get[String]("total").toOption.flatMap(s => BankNormalizer.parseDecimalToMinor(s).toOption))
              val lCcy = lc.get[String]("currency").toOption.map(_.trim.toUpperCase).orElse(currency)
              val cat = lc.get[String]("suggestedCategory").toOption.orElse(category)
              ExtractedReceiptLine(desc, qty, lMinor, lCcy, cat)
            }
          }

        val explicitConfs: Map[String, BigDecimal] = hc
          .downField("fieldConfidences")
          .as[Map[String, BigDecimal]]
          .getOrElse(Map.empty)

        val fieldConfs: Map[String, BigDecimal] = Map(
          "merchant" -> explicitConfs
            .getOrElse("merchant", if (merchant.isDefined) BigDecimal("0.94") else BigDecimal("0.45")),
          "receiptDate" -> explicitConfs
            .getOrElse("receiptDate", if (receiptDate.isDefined) BigDecimal("0.92") else BigDecimal("0.50")),
          "totalMinor" -> explicitConfs
            .getOrElse("totalMinor", if (totalMinor.isDefined) BigDecimal("0.96") else BigDecimal("0.40")),
          "taxMinor" -> explicitConfs
            .getOrElse("taxMinor", if (taxMinor.isDefined) BigDecimal("0.90") else BigDecimal("0.65")),
          "currency" -> explicitConfs
            .getOrElse("currency", if (currency.isDefined) BigDecimal("0.98") else BigDecimal("0.70")),
          "category" -> explicitConfs.getOrElse(
            "category",
            if (category.isDefined) BigDecimal("0.88") else BigDecimal("0.60")
          )
        ) ++ explicitConfs

        val overall = hc
          .get[BigDecimal]("overallConfidence")
          .toOption
          .getOrElse {
            val vals = fieldConfs.values.toList
            (vals.sum / BigDecimal(vals.size.max(1))).setScale(4, RoundingMode.HALF_UP)
          }

        Right(
          OcrExtractionResult(
            modelVersion = modelVer,
            schemaVersion = schemaVer,
            merchant = merchant,
            receiptDate = receiptDate,
            totalMinor = totalMinor,
            taxMinor = taxMinor,
            currency = currency.orElse(Some("GBP")),
            category = category,
            lines = lines,
            overallConfidence = overall,
            fieldConfidences = fieldConfs,
            rawExtraction = json
          )
        )
    }

  private def parseTextOrBinary(
      fileName: String,
      contentType: String,
      text: String,
      byteLen: Int
  ): OcrExtractionResult = {
    val rawLines = text.split("\r?\n").map(_.trim).filter(_.nonEmpty).toList
    var merchantOpt: Option[String] = None
    var dateOpt: Option[LocalDate] = None
    var totalOpt: Option[Long] = None
    var taxOpt: Option[Long] = None
    var ccyOpt: Option[String] = None
    var catOpt: Option[String] = None
    val parsedLines = scala.collection.mutable.ListBuffer.empty[ExtractedReceiptLine]
    val lowHint = text.contains("LOW_CONFIDENCE")

    rawLines.foreach {
      case kvMerchant(v) => merchantOpt = Some(v.trim).filter(_.nonEmpty)
      case kvDate(v) => dateOpt = BankNormalizer.parseDate(v, None).toOption
      case kvTotal(v) => totalOpt = BankNormalizer.parseDecimalToMinor(v).toOption.map(math.abs)
      case kvTax(v) => taxOpt = BankNormalizer.parseDecimalToMinor(v).toOption.map(math.abs)
      case kvCurrency(v) => ccyOpt = Some(v.trim.toUpperCase)
      case kvCategory(v) => catOpt = Some(v.trim).filter(_.nonEmpty)
      case kvLine(desc, amt, catNullable) =>
        val lineMinor = BankNormalizer.parseDecimalToMinor(amt).toOption.map(math.abs)
        val lineCat = Option(catNullable).map(_.trim).filter(_.nonEmpty)
        parsedLines += ExtractedReceiptLine(desc.trim, Some(1.0), lineMinor, ccyOpt, lineCat)
      case _ => ()
    }

    val finalMerchant = merchantOpt.orElse(cleanMerchantFromFileName(fileName))
    val finalDate = dateOpt.orElse(dateInName.findFirstIn(fileName).flatMap(s => Try(LocalDate.parse(s)).toOption))
    val finalCcy = ccyOpt.getOrElse("GBP")
    val finalTotal = totalOpt.orElse {
      val lineSum = parsedLines.flatMap(_.totalMinor).sum
      if (lineSum > 0L) Some(lineSum) else None
    }
    val finalLines =
      if (parsedLines.nonEmpty) parsedLines.toList.map(l => l.copy(currency = l.currency.orElse(Some(finalCcy))))
      else
        finalTotal.toList.map(tot =>
          ExtractedReceiptLine(
            description = finalMerchant.map(m => s"$m receipt").getOrElse("Receipt item"),
            quantity = Some(1.0),
            totalMinor = Some(tot),
            currency = Some(finalCcy),
            suggestedCategory = catOpt
          )
        )

    def conf(present: Boolean, fromKv: Boolean): BigDecimal =
      if (lowHint) BigDecimal("0.62")
      else if (present && fromKv) BigDecimal("0.95")
      else if (present) BigDecimal("0.74")
      else BigDecimal("0.45")

    val fieldConfs: Map[String, BigDecimal] = Map(
      "merchant" -> conf(finalMerchant.isDefined, merchantOpt.isDefined),
      "receiptDate" -> conf(finalDate.isDefined, dateOpt.isDefined),
      "totalMinor" -> conf(finalTotal.isDefined, totalOpt.isDefined),
      "taxMinor" -> (if (taxOpt.isDefined && !lowHint) BigDecimal("0.93") else BigDecimal("0.58")),
      "currency" -> (if (ccyOpt.isDefined && !lowHint) BigDecimal("0.98") else BigDecimal("0.85")),
      "category" -> (if (catOpt.isDefined && !lowHint) BigDecimal("0.89") else BigDecimal("0.60"))
    )
    val overall = (fieldConfs.values.sum / BigDecimal(fieldConfs.size)).setScale(4, RoundingMode.HALF_UP)

    OcrExtractionResult(
      modelVersion = ModelVersion,
      schemaVersion = ReceiptOcrExtractor.SchemaVersion,
      merchant = finalMerchant,
      receiptDate = finalDate,
      totalMinor = finalTotal,
      taxMinor = taxOpt,
      currency = Some(finalCcy),
      category = catOpt,
      lines = finalLines,
      overallConfidence = overall,
      fieldConfidences = fieldConfs,
      rawExtraction = Json.obj(
        "adapter" -> "structured".asJson,
        "fileName" -> fileName.asJson,
        "contentType" -> contentType.asJson,
        "sizeBytes" -> byteLen.asJson
      )
    )
  }
}

/** HTTP OCR / Bedrock model extractor with retry, timeout, and structured observability. */
final class HttpBedrockReceiptOcr(
    baseUrlOpt: Option[String],
    apiKeyOpt: Option[String] = None,
    modelId: String = "bedrock-claude-receipt-v1",
    maxRetries: Int = 2,
    retryBackoff: FiniteDuration = 40.millis,
    requestTimeout: Duration = Duration.ofSeconds(15)
) extends ReceiptOcrExtractor {

  private val logger: Logger[IO] = Slf4jLogger.getLoggerFromName[IO]("com.kanzen.receipt.HttpBedrockReceiptOcr")

  private lazy val httpClient: HttpClient =
    HttpClient.newBuilder().connectTimeout(requestTimeout).build()

  private def sendWithRetry(
      req: HttpRequest,
      tenantId: UUID,
      attempt: Int = 0
  ): IO[Either[OcrProviderError, (HttpResponse[String], Int)]] =
    IO.blocking(httpClient.send(req, HttpResponse.BodyHandlers.ofString())).attempt.flatMap {
      case Left(ex) =>
        if (attempt < maxRetries)
          logger.warn(s"OCR HTTP transport failure for tenant=$tenantId attempt=${attempt + 1}: ${ex.getMessage}") *>
            IO.sleep(retryBackoff * (attempt + 1).toLong) *>
            sendWithRetry(req, tenantId, attempt + 1)
        else
          logger.error(s"OCR HTTP exhausted retries for tenant=$tenantId: ${ex.getMessage}") *>
            IO.pure(Left(OcrProviderError.ProviderUnavailable(s"OCR provider unreachable: ${ex.getMessage}")))
      case Right(resp) =>
        val code = resp.statusCode()
        if ((code == 429 || code >= 500) && attempt < maxRetries)
          logger.warn(s"OCR HTTP $code for tenant=$tenantId attempt=${attempt + 1}; retrying") *>
            IO.sleep(retryBackoff * (attempt + 1).toLong) *>
            sendWithRetry(req, tenantId, attempt + 1)
        else if (code == 429 || code >= 500)
          IO.pure(Left(OcrProviderError.ProviderUnavailable(s"OCR provider HTTP $code")))
        else if (code >= 400)
          IO.pure(Left(OcrProviderError.MalformedExtraction(s"OCR provider rejected input (HTTP $code)")))
        else
          IO.pure(Right((resp, attempt + 1)))
    }

  override def extract(
      tenantId: UUID,
      fileName: String,
      contentType: String,
      bytes: Array[Byte]
  ): IO[Either[OcrProviderError, OcrExtractionResult]] =
    baseUrlOpt.map(_.trim).filter(_.nonEmpty) match {
      case None =>
        StructuredReceiptOcr.extract(tenantId, fileName, contentType, bytes)
      case Some(rawBase) =>
        val base = rawBase.stripSuffix("/")
        val payload = Json
          .obj(
            "tenantId" -> tenantId.toString.asJson,
            "fileName" -> fileName.asJson,
            "contentType" -> contentType.asJson,
            "modelId" -> modelId.asJson,
            "schemaVersion" -> ReceiptOcrExtractor.SchemaVersion.asJson,
            "contentBase64" -> Base64.getEncoder.encodeToString(bytes).asJson
          )
          .noSpaces
        val builder = HttpRequest
          .newBuilder()
          .uri(URI.create(s"$base/v1/receipts/extract"))
          .timeout(requestTimeout)
          .header("Content-Type", "application/json")
          .header("Accept", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(payload))
        val req = apiKeyOpt.filter(_.nonEmpty).fold(builder)(k => builder.header("Authorization", s"Bearer $k")).build()

        for {
          t0 <- IO.monotonic
          outcome <- sendWithRetry(req, tenantId)
          t1 <- IO.monotonic
          elapsedMs = (t1 - t0).toMillis
          res <- outcome match {
            case Left(err) => IO.pure(Left(err))
            case Right((resp, attempts)) =>
              logger.info(
                s"OCR extraction succeeded for tenant=$tenantId model=$modelId attempts=$attempts latencyMs=$elapsedMs"
              ) *> IO.pure(
                StructuredReceiptOcr.parseJsonPayload(resp.body(), modelId).map { parsed =>
                  val enrichedRaw = parsed.rawExtraction.asObject
                    .map(o =>
                      Json.fromJsonObject(
                        o.add("_telemetry", Json.obj("attempts" -> attempts.asJson, "latencyMs" -> elapsedMs.asJson))
                      )
                    )
                    .getOrElse(parsed.rawExtraction)
                  parsed.copy(rawExtraction = enrichedRaw)
                }
              )
          }
        } yield res
    }
}

object HttpBedrockReceiptOcr {
  def fromEnv(): HttpBedrockReceiptOcr = {
    val base = sys.env
      .get("KANZEN_OCR_BASE_URL")
      .orElse(sys.props.get("kanzen.ocr.base-url"))
      .map(_.trim)
      .filter(_.nonEmpty)
    val key = sys.env
      .get("KANZEN_OCR_API_KEY")
      .orElse(sys.props.get("kanzen.ocr.api-key"))
      .map(_.trim)
      .filter(_.nonEmpty)
    val model = sys.env
      .get("KANZEN_OCR_MODEL_ID")
      .orElse(sys.props.get("kanzen.ocr.model-id"))
      .filter(_.nonEmpty)
      .getOrElse("bedrock-claude-receipt-v1")
    new HttpBedrockReceiptOcr(base, key, model)
  }
}
