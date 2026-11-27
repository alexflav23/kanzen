package com.kanzen.onboarding

import cats.syntax.all._
import com.kanzen.asset.{TemplateRepo, TemplateService}
import com.kanzen.ext.{CustomFieldDef, CustomFieldRepo, CustomFieldValidator}
import com.kanzen.property.PropertyRepo
import com.kanzen.quality.CompletenessService
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.{Json, JsonObject}
import io.circe.syntax._

import java.time.LocalDate
import java.util.UUID
import scala.util.Try

final case class ImportBatchRecord(
    id: UUID,
    targetDomain: String,
    filename: String,
    headers: List[String],
    columnMapping: Map[String, String],
    status: String,
    summaryReport: Json,
    idempotencyKey: Option[String],
    createdBy: UUID,
    committedAt: Option[String],
    undoneAt: Option[String],
    createdAt: String
)

final case class ImportRowRecord(
    id: UUID,
    batchId: UUID,
    rowNumber: Int,
    rawData: Map[String, String],
    normalizedData: Json,
    validationErrors: List[String],
    duplicateOfId: Option[UUID],
    duplicateReason: Option[String],
    resolution: String,
    committedEntityId: Option[UUID]
)

/** Issue #30 — Isolated CSV staging, mapping, deterministic scope/schema/duplicate validation, idempotent resumable
  * commit, and safe tenant-scoped undo across `assets | vendors | products | people`.
  */
object OnboardingRepo {
  val SupportedDomains: Set[String] = Set("assets", "vendors", "products", "people")
  val SupportedResolutions: Set[String] = Set("import", "skip", "update_existing")

  private type BatchRow =
    (
        UUID,
        String,
        String,
        Json,
        Json,
        String,
        Json,
        Option[String],
        UUID,
        Option[String],
        Option[String],
        String
    )

  private type StagedRowTuple =
    (UUID, UUID, Int, Json, Json, Json, Option[UUID], Option[String], String, Option[UUID])

  private def toBatch(r: BatchRow): ImportBatchRecord = {
    val (id, dom, fn, hdrs, mapJ, st, rep, ik, cb, ca, ua, cr) = r
    val headers = hdrs.asArray.toList.flatten.flatMap(_.asString)
    val mapping = mapJ.asObject.map(_.toMap.flatMap { case (k, v) => v.asString.map(k -> _) }).getOrElse(Map.empty)
    ImportBatchRecord(id, dom, fn, headers, mapping, st, rep, ik, cb, ca, ua, cr)
  }

  private def toRow(r: StagedRowTuple): ImportRowRecord = {
    val (id, bid, rn, rawJ, normJ, errJ, dupId, dupReason, res, commId) = r
    val raw = rawJ.asObject
      .map(_.toMap.map { case (k, v) => k -> v.asString.getOrElse(v.noSpaces) })
      .getOrElse(Map.empty)
    val errs = errJ.asArray.toList.flatten.flatMap(_.asString)
    ImportRowRecord(id, bid, rn, raw, normJ, errs, dupId, dupReason, res, commId)
  }

  private val batchSelect =
    fr"""select id, target_domain, filename, headers, column_mapping, status, summary_report,
                idempotency_key, created_by, committed_at::text, undone_at::text, created_at::text
         from bulk_import_batches"""

  private val rowSelect =
    fr"""select id, batch_id, row_number, raw_data, normalized_data, validation_errors,
                duplicate_of_id, duplicate_reason, resolution, committed_entity_id
         from bulk_import_rows"""

  def listBatches(tenantId: UUID, limit: Int = 30): ConnectionIO[List[ImportBatchRecord]] =
    (batchSelect ++ fr"where tenant_id = $tenantId order by created_at desc limit $limit")
      .query[BatchRow]
      .to[List]
      .map(_.map(toBatch))

  def getBatch(batchId: UUID, tenantId: UUID): ConnectionIO[Option[ImportBatchRecord]] =
    (batchSelect ++ fr"where id = $batchId and tenant_id = $tenantId")
      .query[BatchRow]
      .option
      .map(_.map(toBatch))

  def findBatchByIdempotency(idempotencyKey: String, tenantId: UUID): ConnectionIO[Option[ImportBatchRecord]] =
    (batchSelect ++ fr"where tenant_id = $tenantId and idempotency_key = $idempotencyKey")
      .query[BatchRow]
      .option
      .map(_.map(toBatch))

  def listRows(batchId: UUID, tenantId: UUID): ConnectionIO[List[ImportRowRecord]] =
    (rowSelect ++ fr"where batch_id = $batchId and tenant_id = $tenantId order by row_number asc")
      .query[StagedRowTuple]
      .to[List]
      .map(_.map(toRow))

  def getRow(batchId: UUID, rowId: UUID, tenantId: UUID): ConnectionIO[Option[ImportRowRecord]] =
    (rowSelect ++ fr"where id = $rowId and batch_id = $batchId and tenant_id = $tenantId")
      .query[StagedRowTuple]
      .option
      .map(_.map(toRow))

  def stageBatch(
      tenantId: UUID,
      createdBy: UUID,
      targetDomain: String,
      filename: String,
      parsed: CsvParser.ParsedCsv,
      idempotencyKey: Option[String]
  ): ConnectionIO[ImportBatchRecord] = {
    val cleanKey = idempotencyKey.map(_.trim).filter(_.nonEmpty)
    cleanKey
      .fold(Option.empty[ImportBatchRecord].pure[ConnectionIO])(k => findBatchByIdempotency(k, tenantId))
      .flatMap {
        case Some(existing) => existing.pure[ConnectionIO]
        case None =>
          val suggested = CsvParser.suggestMapping(targetDomain, parsed.headers)
          val headersJson = parsed.headers.asJson
          val mapJson = suggested.asJson
          for {
            batchId <-
              sql"""insert into bulk_import_batches
                    (tenant_id, target_domain, filename, headers, column_mapping, status, idempotency_key, created_by)
                  values
                    ($tenantId, $targetDomain, $filename, $headersJson, $mapJson, 'staged', $cleanKey, $createdBy)
                  returning id""".query[UUID].unique
            _ <- parsed.rows.traverse_ { case (rowNum, rawMap) =>
              val rawJson = rawMap.asJson
              sql"""insert into bulk_import_rows (tenant_id, batch_id, row_number, raw_data)
                  values ($tenantId, $batchId, $rowNum, $rawJson)""".update.run
            }
            created <- getBatch(batchId, tenantId).map(_.get)
          } yield created
      }
  }

  private final case class ValidationContext(
      tenantId: UUID,
      scopedPropertyIds: Set[UUID],
      propertiesByName: Map[String, UUID],
      allPropertyIdsInTenant: Set[UUID],
      locationsById: Map[UUID, UUID], // locationId -> propertyId
      locationsByName: Map[String, (UUID, UUID)], // lowerName -> (locationId, propertyId)
      categoriesById: Set[UUID],
      categoriesByName: Map[String, UUID],
      templateSchemas: Map[String, List[com.kanzen.asset.FieldDef]],
      customFieldDefs: List[CustomFieldDef],
      existingAssets: List[(UUID, String, Option[String], Json)],
      existingVendors: List[(UUID, String)],
      existingProducts: List[(UUID, String, Option[String])],
      existingPeople: List[(UUID, String, Option[String], Option[String])]
  )

  private def singularEntityType(targetDomain: String): String = targetDomain match {
    case "assets" => "asset"
    case "vendors" => "vendor"
    case "products" => "product"
    case "people" => "person"
    case other => other
  }

  private def loadValidationContext(
      tenantId: UUID,
      userId: UUID,
      targetDomain: String
  ): ConnectionIO[ValidationContext] =
    for {
      scopedProps <- PropertyRepo.listForPrincipal(tenantId, userId)
      scopedIds = scopedProps.map(_.id).toSet
      allProps <-
        sql"select id, name from properties where tenant_id = $tenantId and status <> 'archived'"
          .query[(UUID, String)]
          .to[List]
      allPropIds = allProps.map(_._1).toSet
      propsByName = allProps.map { case (id, n) => n.trim.toLowerCase -> id }.toMap

      locs <-
        sql"select id, property_id, name from locations where tenant_id = $tenantId and deleted_at is null"
          .query[(UUID, UUID, String)]
          .to[List]
      locsById = locs.map { case (id, pid, _) => id -> pid }.toMap
      locsByName = locs.map { case (id, pid, n) => n.trim.toLowerCase -> (id, pid) }.toMap

      cats <-
        sql"select id, name from categories where tenant_id = $tenantId and deleted_at is null"
          .query[(UUID, String)]
          .to[List]
      catsById = cats.map(_._1).toSet
      catsByName = cats.map { case (id, n) => n.trim.toLowerCase -> id }.toMap

      tplRecords <-
        if (targetDomain == "assets") TemplateRepo.listEffective(tenantId)
        else List.empty[com.kanzen.asset.TemplateRecord].pure[ConnectionIO]
      tplMap = tplRecords.map(r => r.verticalKey -> TemplateService.parseSchema(r.schema)).toMap

      cfDefs <- CustomFieldRepo.listFor(singularEntityType(targetDomain), tenantId)

      assets <-
        if (targetDomain == "assets")
          sql"""select id, title, maker, attributes from assets
                where tenant_id = $tenantId and deleted_at is null and superseded_at is null"""
            .query[(UUID, String, Option[String], Json)]
            .to[List]
        else List.empty[(UUID, String, Option[String], Json)].pure[ConnectionIO]

      vendors <-
        if (targetDomain == "vendors")
          sql"select id, name from vendors where tenant_id = $tenantId and deleted_at is null"
            .query[(UUID, String)]
            .to[List]
        else List.empty[(UUID, String)].pure[ConnectionIO]

      products <-
        if (targetDomain == "products")
          sql"select id, name, preferred_spec from products where tenant_id = $tenantId and deleted_at is null"
            .query[(UUID, String, Option[String])]
            .to[List]
        else List.empty[(UUID, String, Option[String])].pure[ConnectionIO]

      people <-
        if (targetDomain == "people")
          sql"select id, name, role, payroll_ref from employment_records where tenant_id = $tenantId and deleted_at is null"
            .query[(UUID, String, Option[String], Option[String])]
            .to[List]
        else List.empty[(UUID, String, Option[String], Option[String])].pure[ConnectionIO]
    } yield ValidationContext(
      tenantId = tenantId,
      scopedPropertyIds = scopedIds,
      propertiesByName = propsByName,
      allPropertyIdsInTenant = allPropIds,
      locationsById = locsById,
      locationsByName = locsByName,
      categoriesById = catsById,
      categoriesByName = catsByName,
      templateSchemas = tplMap,
      customFieldDefs = cfDefs,
      existingAssets = assets,
      existingVendors = vendors,
      existingProducts = products,
      existingPeople = people
    )

  private def evaluateRow(
      targetDomain: String,
      rawData: Map[String, String],
      columnMapping: Map[String, String],
      ctx: ValidationContext
  ): (Json, List[String], Option[UUID], Option[String]) = {
    val errs = scala.collection.mutable.ListBuffer.empty[String]
    val canonical = scala.collection.mutable.Map.empty[String, String]
    val customAttrs = scala.collection.mutable.Map.empty[String, String]

    columnMapping.foreach { case (csvCol, targetFieldRaw) =>
      val targetField = targetFieldRaw.trim
      if (targetField.nonEmpty && targetField != "_ignore") {
        val v = rawData.getOrElse(csvCol, "").trim
        if (v.nonEmpty) {
          if (targetField.startsWith("attr:")) {
            val attrKey = targetField.stripPrefix("attr:").trim
            if (attrKey.nonEmpty) customAttrs.put(attrKey, v)
          } else {
            canonical.put(targetField, v)
          }
        }
      }
    }

    // Build typed custom attributes JSON object according to CustomFieldDef / Template types
    def typedAttrValue(key: String, rawVal: String, expectedTypeOpt: Option[String]): Json =
      expectedTypeOpt match {
        case Some("number") | Some("money") =>
          Try(BigDecimal(rawVal)).toOption.fold(Json.fromString(rawVal))(Json.fromBigDecimal)
        case Some("bool") =>
          rawVal.toLowerCase match {
            case "true" | "1" | "yes" => Json.fromBoolean(true)
            case "false" | "0" | "no" => Json.fromBoolean(false)
            case _ => Json.fromString(rawVal)
          }
        case _ => Json.fromString(rawVal)
      }

    def resolveOptionalProperty(rawProp: Option[String]): Option[UUID] =
      rawProp.filter(_.nonEmpty).flatMap { pStr =>
        val idOpt = Try(UUID.fromString(pStr)).toOption match {
          case Some(uid) if ctx.allPropertyIdsInTenant.contains(uid) => Some(uid)
          case Some(_) =>
            errs += s"property '$pStr' not found in tenant"
            None
          case None =>
            ctx.propertiesByName.get(pStr.toLowerCase) match {
              case some @ Some(_) => some
              case None =>
                errs += s"property '$pStr' not found"
                None
            }
        }
        idOpt.filter { pid =>
          if (ctx.scopedPropertyIds.contains(pid)) true
          else {
            errs += s"property '$pStr' is outside your authorized property scope"
            false
          }
        }
      }

    def parseOptionalDate(fieldLabel: String, rawDate: Option[String]): Option[LocalDate] =
      rawDate.filter(_.nonEmpty).flatMap { d =>
        Try(LocalDate.parse(d)).toOption match {
          case some @ Some(_) => some
          case None =>
            errs += s"$fieldLabel '$d' must be an ISO date (YYYY-MM-DD)"
            None
        }
      }

    targetDomain match {
      case "assets" =>
        val title = canonical.getOrElse("title", "")
        if (title.isEmpty) errs += "title is required"
        val maker = canonical.get("maker").filter(_.nonEmpty)
        val vertical = canonical.get("vertical").filter(_.nonEmpty)
        val mode = canonical.getOrElse("tracking_mode", "unique")
        if (!Set("unique", "grouped_quantity", "structured_set").contains(mode))
          errs += s"tracking_mode '$mode' must be unique, grouped_quantity, or structured_set"

        val qty: Int = canonical.get("quantity") match {
          case None => 1
          case Some(qStr) =>
            Try(qStr.toInt).toOption match {
              case Some(q) if q >= 1 =>
                if (mode == "unique" && q != 1) errs += "unique tracking_mode requires quantity = 1"
                q
              case _ =>
                errs += s"quantity '$qStr' must be an integer >= 1"
                1
            }
        }

        val catIdOpt: Option[UUID] = canonical.get("category").filter(_.nonEmpty).flatMap { cStr =>
          Try(UUID.fromString(cStr)).toOption match {
            case Some(cid) if ctx.categoriesById.contains(cid) => Some(cid)
            case Some(_) =>
              errs += s"category '$cStr' not found in tenant"
              None
            case None =>
              ctx.categoriesByName.get(cStr.toLowerCase) match {
                case some @ Some(_) => some
                case None =>
                  errs += s"category '$cStr' not found"
                  None
              }
          }
        }

        val locIdOpt: Option[UUID] = canonical.get("location").filter(_.nonEmpty).flatMap { lStr =>
          val resolved = Try(UUID.fromString(lStr)).toOption match {
            case Some(lid) =>
              ctx.locationsById.get(lid) match {
                case Some(pid) => Some((lid, pid))
                case None =>
                  errs += s"location '$lStr' not found in tenant"
                  None
              }
            case None =>
              ctx.locationsByName.get(lStr.toLowerCase) match {
                case some @ Some(_) => some
                case None =>
                  errs += s"location '$lStr' not found"
                  None
              }
          }
          resolved.flatMap { case (lid, pid) =>
            if (ctx.scopedPropertyIds.contains(pid)) Some(lid)
            else {
              errs += s"location '$lStr' belongs to a property outside your scope"
              None
            }
          }
        }

        val costMinorOpt: Option[Long] = (canonical.get("cost_minor"), canonical.get("cost_major")) match {
          case (Some(cm), _) =>
            CsvParser.parseMinorUnits(cm) match {
              case Right(v) => Some(v)
              case Left(e) => errs += e; None
            }
          case (None, Some(maj)) =>
            CsvParser.parseMajorToMinorUnits(maj) match {
              case Right(v) => Some(v)
              case Left(e) => errs += e; None
            }
          case (None, None) => None
        }

        val currencyOpt: Option[String] = canonical.get("currency").map(_.toUpperCase) match {
          case Some(ccy) if ccy.matches("^[A-Z]{3}$") => Some(ccy)
          case Some(bad) =>
            errs += s"currency '$bad' must be a 3-letter ISO currency code"
            None
          case None =>
            if (costMinorOpt.exists(_ > 0L)) {
              errs += "currency is required when cost is greater than 0"
            }
            None
        }

        val acqDateOpt = parseOptionalDate("acquisition_date", canonical.get("acquisition_date"))
        val noteOpt = canonical.get("uncertainty_note").filter(_.nonEmpty)

        val tplFields = vertical.flatMap(ctx.templateSchemas.get).getOrElse(Nil)
        val expectedTypes: Map[String, String] =
          tplFields.map(f => f.key -> f.fieldType).toMap ++ ctx.customFieldDefs.map(d => d.key -> d.`type`).toMap
        val attrsJson = Json.fromJsonObject(
          JsonObject.fromIterable(
            customAttrs.toList.map { case (k, v) => k -> typedAttrValue(k, v, expectedTypes.get(k)) }
          )
        )

        if (tplFields.nonEmpty) {
          errs ++= TemplateService.validate(attrsJson, tplFields)
        }
        errs ++= CustomFieldValidator.validate(attrsJson, ctx.customFieldDefs)

        // Duplicate check against existing tenant assets
        val normTitle = CompletenessService.normalizeToken(title)
        val normMaker = maker.map(CompletenessService.normalizeToken).filter(_.nonEmpty)
        val serialOpt = customAttrs.get("serial").map(_.toUpperCase.replaceAll("[^A-Z0-9]+", "")).filter(_.length >= 4)
        val dupMatch: Option[(UUID, String)] = ctx.existingAssets.flatMap { case (eid, eTitle, eMaker, eAttrs) =>
          val eSerial = eAttrs.hcursor
            .get[String]("serial")
            .toOption
            .map(_.toUpperCase.replaceAll("[^A-Z0-9]+", ""))
            .filter(_.length >= 4)
          if (serialOpt.isDefined && serialOpt == eSerial)
            Some((eid, s"Matches existing asset '$eTitle' on serial"))
          else if (
            normTitle.length >= 3 &&
            CompletenessService.normalizeToken(eTitle) == normTitle &&
            eMaker.map(CompletenessService.normalizeToken).filter(_.nonEmpty) == normMaker
          )
            Some((eid, s"Matches existing asset '$eTitle' on normalized title/maker"))
          else None
        }.headOption

        val normalized = Json.obj(
          "title" -> title.asJson,
          "maker" -> maker.asJson,
          "categoryId" -> catIdOpt.asJson,
          "vertical" -> vertical.asJson,
          "trackingMode" -> mode.asJson,
          "quantity" -> qty.asJson,
          "costMinor" -> costMinorOpt.asJson,
          "currency" -> currencyOpt.asJson,
          "acquisitionDate" -> acqDateOpt.map(_.toString).asJson,
          "locationId" -> locIdOpt.asJson,
          "uncertaintyNote" -> noteOpt.asJson,
          "attributes" -> attrsJson
        )
        (normalized, errs.toList, dupMatch.map(_._1), dupMatch.map(_._2))

      case "vendors" =>
        val name = canonical.getOrElse("name", "")
        if (name.isEmpty) errs += "name is required"
        val vType = canonical.getOrElse("type", "business").toLowerCase
        if (!Set("business", "individual").contains(vType))
          errs += s"type '$vType' must be business or individual"
        val trade = canonical.get("trade").filter(_.nonEmpty)
        val nda = parseOptionalDate("nda_until", canonical.get("nda_until"))
        val ins = parseOptionalDate("insurance_until", canonical.get("insurance_until"))
        val ratingOpt = canonical.get("rating").flatMap { rStr =>
          Try(BigDecimal(rStr)).toOption match {
            case Some(bd) if bd >= 0 && bd <= 5 => Some(bd)
            case _ =>
              errs += s"rating '$rStr' must be between 0 and 5"
              None
          }
        }
        val propOpt = resolveOptionalProperty(canonical.get("property"))
        val expectedTypes = ctx.customFieldDefs.map(d => d.key -> d.`type`).toMap
        val attrsJson = Json.fromJsonObject(
          JsonObject.fromIterable(
            customAttrs.toList.map { case (k, v) => k -> typedAttrValue(k, v, expectedTypes.get(k)) }
          )
        )
        errs ++= CustomFieldValidator.validate(attrsJson, ctx.customFieldDefs)

        val normName = CompletenessService.normalizeToken(name)
        val dupMatch =
          if (normName.isEmpty) None
          else
            ctx.existingVendors
              .find { case (_, en) => CompletenessService.normalizeToken(en) == normName }
              .map { case (eid, en) => (eid, s"Matches existing vendor '$en' on normalized name") }

        val normalized = Json.obj(
          "name" -> name.asJson,
          "type" -> vType.asJson,
          "trade" -> trade.asJson,
          "ndaUntil" -> nda.map(_.toString).asJson,
          "insuranceUntil" -> ins.map(_.toString).asJson,
          "rating" -> ratingOpt.asJson,
          "propertyId" -> propOpt.asJson,
          "attributes" -> attrsJson
        )
        (normalized, errs.toList, dupMatch.map(_._1), dupMatch.map(_._2))

      case "products" =>
        val name = canonical.getOrElse("name", "")
        if (name.isEmpty) errs += "name is required"
        val spec = canonical.get("preferred_spec").filter(_.nonEmpty)
        val unit = canonical.get("unit").filter(_.nonEmpty)
        val stock = canonical.getOrElse("stock_status", "in_stock").toLowerCase
        if (!Set("in_stock", "low", "out").contains(stock))
          errs += s"stock_status '$stock' must be in_stock, low, or out"
        val propOpt = resolveOptionalProperty(canonical.get("property"))
        val expectedTypes = ctx.customFieldDefs.map(d => d.key -> d.`type`).toMap
        val attrsJson = Json.fromJsonObject(
          JsonObject.fromIterable(
            customAttrs.toList.map { case (k, v) => k -> typedAttrValue(k, v, expectedTypes.get(k)) }
          )
        )
        errs ++= CustomFieldValidator.validate(attrsJson, ctx.customFieldDefs)

        val normName = CompletenessService.normalizeToken(name)
        val normSpec = spec.map(CompletenessService.normalizeToken).filter(_.nonEmpty)
        val dupMatch =
          if (normName.isEmpty) None
          else
            ctx.existingProducts
              .find { case (_, en, es) =>
                CompletenessService.normalizeToken(en) == normName &&
                es.map(CompletenessService.normalizeToken).filter(_.nonEmpty) == normSpec
              }
              .map { case (eid, en, _) => (eid, s"Matches existing product '$en'") }

        val normalized = Json.obj(
          "name" -> name.asJson,
          "preferredSpec" -> spec.asJson,
          "unit" -> unit.asJson,
          "stockStatus" -> stock.asJson,
          "propertyId" -> propOpt.asJson,
          "attributes" -> attrsJson
        )
        (normalized, errs.toList, dupMatch.map(_._1), dupMatch.map(_._2))

      case "people" =>
        val name = canonical.getOrElse("name", "")
        if (name.isEmpty) errs += "name is required"
        val role = canonical.get("role").filter(_.nonEmpty)
        val jur = canonical.get("jurisdiction").filter(_.nonEmpty)
        val propOpt = resolveOptionalProperty(canonical.get("property"))
        val contractType = canonical.get("contract_type").filter(_.nonEmpty)
        val startDate = parseOptionalDate("start_date", canonical.get("start_date"))
        val permitExp = parseOptionalDate("permit_expiry", canonical.get("permit_expiry"))
        val reviewDue = parseOptionalDate("review_due", canonical.get("review_due"))
        val payrollRef = canonical.get("payroll_ref").filter(_.nonEmpty)
        val notes = canonical.get("notes").filter(_.nonEmpty)

        val normName = CompletenessService.normalizeToken(name)
        val normRole = role.map(CompletenessService.normalizeToken).filter(_.nonEmpty)
        val dupMatch = ctx.existingPeople.flatMap { case (eid, en, er, ep) =>
          if (payrollRef.isDefined && ep.map(_.trim.toLowerCase) == payrollRef.map(_.trim.toLowerCase))
            Some((eid, s"Matches existing person '$en' on payroll_ref"))
          else if (
            normName.nonEmpty &&
            CompletenessService.normalizeToken(en) == normName &&
            er.map(CompletenessService.normalizeToken).filter(_.nonEmpty) == normRole
          )
            Some((eid, s"Matches existing person '$en' on normalized name/role"))
          else None
        }.headOption

        val normalized = Json.obj(
          "name" -> name.asJson,
          "role" -> role.asJson,
          "jurisdiction" -> jur.asJson,
          "propertyId" -> propOpt.asJson,
          "contractType" -> contractType.asJson,
          "startDate" -> startDate.map(_.toString).asJson,
          "permitExpiry" -> permitExp.map(_.toString).asJson,
          "reviewDue" -> reviewDue.map(_.toString).asJson,
          "payrollRef" -> payrollRef.asJson,
          "notes" -> notes.asJson
        )
        (normalized, errs.toList, dupMatch.map(_._1), dupMatch.map(_._2))

      case _ =>
        (Json.obj(), List(s"unsupported target_domain '$targetDomain'"), None, None)
    }
  }

  def applyMappingAndValidate(
      batchId: UUID,
      columnMapping: Map[String, String],
      userId: UUID,
      tenantId: UUID
  ): ConnectionIO[Option[(ImportBatchRecord, List[ImportRowRecord])]] =
    getBatch(batchId, tenantId).flatMap {
      case None => Option.empty[(ImportBatchRecord, List[ImportRowRecord])].pure[ConnectionIO]
      case Some(batch) =>
        for {
          ctx <- loadValidationContext(tenantId, userId, batch.targetDomain)
          rows <- listRows(batchId, tenantId)
          seenInBatch = scala.collection.mutable.Map.empty[String, Int]
          _ <- rows.traverse_ { r =>
            val (norm, baseErrs, dupId, dupReason) =
              evaluateRow(batch.targetDomain, r.rawData, columnMapping, ctx)
            val primaryKey = batch.targetDomain match {
              case "assets" =>
                val t = norm.hcursor.get[String]("title").toOption.getOrElse("")
                val m = norm.hcursor.get[Option[String]]("maker").toOption.flatten.getOrElse("")
                s"${CompletenessService.normalizeToken(t)}|${CompletenessService.normalizeToken(m)}"
              case _ =>
                val n = norm.hcursor.get[String]("name").toOption.getOrElse("")
                CompletenessService.normalizeToken(n)
            }
            val intraBatchDupReason =
              if (primaryKey.replace("|", "").nonEmpty) {
                seenInBatch.get(primaryKey) match {
                  case Some(prevRowNum) => Some(s"Duplicate of earlier CSV row #$prevRowNum in this batch")
                  case None =>
                    seenInBatch.put(primaryKey, r.rowNumber)
                    None
                }
              } else None
            val finalDupReason = dupReason.orElse(intraBatchDupReason)
            // Default duplicate rows without committed_entity_id to 'skip' only if user hasn't explicitly chosen 'update_existing'
            val nextRes =
              if (r.committedEntityId.isDefined) r.resolution
              else if (r.resolution == "update_existing" && dupId.isEmpty) "import"
              else r.resolution
            val errsJson = baseErrs.asJson
            sql"""update bulk_import_rows
                  set normalized_data = $norm,
                      validation_errors = $errsJson,
                      duplicate_of_id = $dupId,
                      duplicate_reason = $finalDupReason,
                      resolution = $nextRes,
                      updated_at = now()
                  where id = ${r.id} and batch_id = $batchId and tenant_id = $tenantId""".update.run
          }
          mapJson = columnMapping.asJson
          nextStatus = if (batch.status == "committed" || batch.status == "undone") batch.status else "validated"
          _ <-
            sql"""update bulk_import_batches
                  set column_mapping = $mapJson, status = $nextStatus, updated_at = now()
                  where id = $batchId and tenant_id = $tenantId""".update.run
          updatedBatch <- getBatch(batchId, tenantId).map(_.get)
          updatedRows <- listRows(batchId, tenantId)
        } yield Some((updatedBatch, updatedRows))
    }

  def updateRow(
      batchId: UUID,
      rowId: UUID,
      rawDataOpt: Option[Map[String, String]],
      resolutionOpt: Option[String],
      userId: UUID,
      tenantId: UUID
  ): ConnectionIO[Option[ImportRowRecord]] =
    (getBatch(batchId, tenantId), getRow(batchId, rowId, tenantId)).tupled.flatMap {
      case (Some(batch), Some(curRow)) =>
        val mergedRaw = rawDataOpt.fold(curRow.rawData)(patch => curRow.rawData ++ patch)
        val requestedRes = resolutionOpt.getOrElse(curRow.resolution)
        for {
          ctx <- loadValidationContext(tenantId, userId, batch.targetDomain)
          (norm, errs, dupId, dupReason) = evaluateRow(batch.targetDomain, mergedRaw, batch.columnMapping, ctx)
          finalErrs =
            if (requestedRes == "update_existing" && dupId.isEmpty)
              errs :+ "resolution 'update_existing' requires an existing duplicate match"
            else errs
          rawJson = mergedRaw.asJson
          errJson = finalErrs.asJson
          _ <-
            sql"""update bulk_import_rows
                  set raw_data = $rawJson,
                      normalized_data = $norm,
                      validation_errors = $errJson,
                      duplicate_of_id = $dupId,
                      duplicate_reason = $dupReason,
                      resolution = $requestedRes,
                      updated_at = now()
                  where id = $rowId and batch_id = $batchId and tenant_id = $tenantId""".update.run
          after <- getRow(batchId, rowId, tenantId)
        } yield after
      case _ =>
        Option.empty[ImportRowRecord].pure[ConnectionIO]
    }

  /** Commit a validated batch (resumable & idempotent: rows that already carry `committed_entity_id` are skipped,
    * integer minor-unit provenance is preserved, `previous_snapshot` is recorded for `update_existing`, and a durable
    * `summary_report` artifact is persisted).
    */
  def commitBatch(
      batchId: UUID,
      actorId: UUID,
      tenantId: UUID
  ): ConnectionIO[Either[String, (ImportBatchRecord, Boolean)]] =
    getBatch(batchId, tenantId).flatMap {
      case None => (Left("not_found"): Either[String, (ImportBatchRecord, Boolean)]).pure[ConnectionIO]
      case Some(batch) if batch.status == "committed" =>
        (Right((batch, true)): Either[String, (ImportBatchRecord, Boolean)]).pure[ConnectionIO]
      case Some(batch) if batch.status == "undone" =>
        (Left("conflict:batch has been undone; upload a fresh batch to re-import"): Either[
          String,
          (ImportBatchRecord, Boolean)
        ]).pure[ConnectionIO]
      case Some(batch) =>
        val ensureValidated: ConnectionIO[List[ImportRowRecord]] =
          if (batch.status == "staged")
            applyMappingAndValidate(batchId, batch.columnMapping, actorId, tenantId).map(_.map(_._2).getOrElse(Nil))
          else
            listRows(batchId, tenantId)

        ensureValidated.flatMap { rows =>
          val blockingRows =
            rows.filter(r => r.committedEntityId.isEmpty && r.resolution != "skip" && r.validationErrors.nonEmpty)
          val badUpdateRows = rows.filter(r =>
            r.committedEntityId.isEmpty && r.resolution == "update_existing" && r.duplicateOfId.isEmpty
          )
          if (blockingRows.nonEmpty) {
            val nums = blockingRows.map(r => s"#${r.rowNumber}").mkString(", ")
            (Left(s"bad_request:Cannot commit while row(s) $nums have validation errors; fix or mark skip."): Either[
              String,
              (ImportBatchRecord, Boolean)
            ]).pure[ConnectionIO]
          } else if (badUpdateRows.nonEmpty) {
            val nums = badUpdateRows.map(r => s"#${r.rowNumber}").mkString(", ")
            (Left(s"bad_request:Row(s) $nums set update_existing without a matching existing entity."): Either[
              String,
              (ImportBatchRecord, Boolean)
            ]).pure[ConnectionIO]
          } else {
            var importedCount = 0
            var updatedCount = 0
            var skippedCount = 0
            var alreadyCommittedCount = 0
            val costTotalsByCurrency = scala.collection.mutable.Map.empty[String, Long]
            val committedIds = scala.collection.mutable.ListBuffer.empty[UUID]

            val runRows = rows.traverse_ { r =>
              if (r.committedEntityId.isDefined) {
                alreadyCommittedCount += 1
                committedIds ++= r.committedEntityId
                doobie.free.connection.unit
              } else if (r.resolution == "skip") {
                skippedCount += 1
                doobie.free.connection.unit
              } else {
                commitSingleRow(batch.id, batch.filename, batch.targetDomain, r, actorId, tenantId).map {
                  case (entId, wasUpdate, costOpt, ccyOpt) =>
                    if (wasUpdate) updatedCount += 1 else importedCount += 1
                    committedIds += entId
                    for {
                      cm <- costOpt if cm > 0L
                      ccy <- ccyOpt
                    } {
                      costTotalsByCurrency.update(ccy, costTotalsByCurrency.getOrElse(ccy, 0L) + cm)
                    }
                }
              }
            }

            for {
              _ <- runRows
              report = Json.obj(
                "batchId" -> batch.id.asJson,
                "filename" -> batch.filename.asJson,
                "targetDomain" -> batch.targetDomain.asJson,
                "totalRows" -> rows.size.asJson,
                "importedCount" -> importedCount.asJson,
                "updatedCount" -> updatedCount.asJson,
                "skippedCount" -> skippedCount.asJson,
                "alreadyCommittedCount" -> alreadyCommittedCount.asJson,
                "totalCostMinorByCurrency" -> costTotalsByCurrency.toMap.asJson,
                "committedEntityIds" -> committedIds.toList.asJson,
                "committedBy" -> actorId.asJson
              )
              _ <-
                sql"""update bulk_import_batches
                      set status = 'committed',
                          summary_report = $report,
                          committed_at = now(),
                          updated_at = now()
                      where id = $batchId and tenant_id = $tenantId""".update.run
              after <- getBatch(batchId, tenantId).map(_.get)
            } yield Right((after, false)): Either[String, (ImportBatchRecord, Boolean)]
          }
        }
    }

  private def commitSingleRow(
      batchId: UUID,
      filename: String,
      targetDomain: String,
      row: ImportRowRecord,
      actorId: UUID,
      tenantId: UUID
  ): ConnectionIO[(UUID, Boolean, Option[Long], Option[String])] = {
    val c = row.normalizedData.hcursor
    val isUpdate = row.resolution == "update_existing" && row.duplicateOfId.isDefined

    targetDomain match {
      case "assets" =>
        val title = c.get[String]("title").getOrElse("Untitled")
        val maker = c.get[Option[String]]("maker").toOption.flatten
        val catId = c.get[Option[UUID]]("categoryId").toOption.flatten
        val vertical = c.get[Option[String]]("vertical").toOption.flatten
        val mode = c.get[String]("trackingMode").getOrElse("unique")
        val qty = c.get[Int]("quantity").getOrElse(1)
        val costMinor = c.get[Option[Long]]("costMinor").toOption.flatten
        val currency = c.get[Option[String]]("currency").toOption.flatten
        val acqDate =
          c.get[Option[String]]("acquisitionDate").toOption.flatten.flatMap(s => Try(LocalDate.parse(s)).toOption)
        val locId = c.get[Option[UUID]]("locationId").toOption.flatten
        val note = c.get[Option[String]]("uncertaintyNote").toOption.flatten
        val attrs = c.downField("attributes").focus.getOrElse(Json.obj())
        val importLineage = Json.arr(
          Json.obj(
            "source" -> "bulk_csv_import".asJson,
            "batchId" -> batchId.asJson,
            "filename" -> filename.asJson,
            "rowNumber" -> row.rowNumber.asJson
          )
        )

        if (isUpdate) {
          val targetId = row.duplicateOfId.get
          for {
            prev <-
              sql"""select title, maker, category_id, vertical, tracking_mode, quantity,
                           acquisition_cost_minor, acquisition_currency, acquisition_date::text,
                           location_id, uncertainty_note, attributes
                    from assets where id = $targetId and tenant_id = $tenantId"""
                .query[
                  (
                      String,
                      Option[String],
                      Option[UUID],
                      Option[String],
                      String,
                      Int,
                      Option[Long],
                      Option[String],
                      Option[String],
                      Option[UUID],
                      Option[String],
                      Json
                  )
                ]
                .option
            snapJson = prev.map { case (t, m, cat, v, tm, q, cm, cc, ad, lid, un, at) =>
              Json.obj(
                "title" -> t.asJson,
                "maker" -> m.asJson,
                "categoryId" -> cat.asJson,
                "vertical" -> v.asJson,
                "trackingMode" -> tm.asJson,
                "quantity" -> q.asJson,
                "costMinor" -> cm.asJson,
                "currency" -> cc.asJson,
                "acquisitionDate" -> ad.asJson,
                "locationId" -> lid.asJson,
                "uncertaintyNote" -> un.asJson,
                "attributes" -> at
              )
            }
            _ <-
              sql"""update assets
                    set title = $title,
                        maker = coalesce($maker, maker),
                        category_id = coalesce($catId, category_id),
                        vertical = coalesce($vertical, vertical),
                        tracking_mode = $mode,
                        quantity = $qty,
                        acquisition_cost_minor = coalesce($costMinor, acquisition_cost_minor),
                        acquisition_currency = coalesce($currency, acquisition_currency),
                        acquisition_date = coalesce($acqDate, acquisition_date),
                        location_id = coalesce($locId, location_id),
                        uncertainty_note = coalesce($note, uncertainty_note),
                        attributes = attributes || $attrs,
                        updated_at = now()
                    where id = $targetId and tenant_id = $tenantId""".update.run
            _ <-
              sql"""update bulk_import_rows
                    set committed_entity_id = $targetId, previous_snapshot = $snapJson, updated_at = now()
                    where id = ${row.id} and tenant_id = $tenantId""".update.run
          } yield (targetId, true, costMinor, currency)
        } else {
          for {
            newId <-
              sql"""insert into assets
                      (tenant_id, owner_id, title, maker, category_id, vertical, tracking_mode, quantity,
                       acquisition_cost_minor, acquisition_currency, acquisition_date, location_id,
                       uncertainty_note, attributes, restructured_from)
                    values
                      ($tenantId, $actorId, $title, $maker, $catId, $vertical, $mode, $qty,
                       $costMinor, $currency, $acqDate, $locId, $note, $attrs, $importLineage)
                    returning id""".query[UUID].unique
            _ <-
              sql"""update bulk_import_rows
                    set committed_entity_id = $newId, updated_at = now()
                    where id = ${row.id} and tenant_id = $tenantId""".update.run
          } yield (newId, false, costMinor, currency)
        }

      case "vendors" =>
        val name = c.get[String]("name").getOrElse("Vendor")
        val vType = c.get[String]("type").getOrElse("business")
        val trade = c.get[Option[String]]("trade").toOption.flatten
        val nda = c.get[Option[String]]("ndaUntil").toOption.flatten.flatMap(s => Try(LocalDate.parse(s)).toOption)
        val ins =
          c.get[Option[String]]("insuranceUntil").toOption.flatten.flatMap(s => Try(LocalDate.parse(s)).toOption)
        val rating = c.get[Option[BigDecimal]]("rating").toOption.flatten
        val propId = c.get[Option[UUID]]("propertyId").toOption.flatten
        val attrs = c.downField("attributes").focus.getOrElse(Json.obj())

        if (isUpdate) {
          val targetId = row.duplicateOfId.get
          for {
            prev <-
              sql"""select name, type, trade, nda_until::text, insurance_until::text, rating, attributes
                    from vendors where id = $targetId and tenant_id = $tenantId"""
                .query[(String, String, Option[String], Option[String], Option[String], Option[BigDecimal], Json)]
                .option
            snapJson = prev.map { case (n, t, tr, nd, in, rt, at) =>
              Json.obj(
                "name" -> n.asJson,
                "type" -> t.asJson,
                "trade" -> tr.asJson,
                "ndaUntil" -> nd.asJson,
                "insuranceUntil" -> in.asJson,
                "rating" -> rt.asJson,
                "attributes" -> at
              )
            }
            _ <-
              sql"""update vendors
                    set name = $name,
                        type = $vType,
                        trade = coalesce($trade, trade),
                        nda_until = coalesce($nda, nda_until),
                        insurance_until = coalesce($ins, insurance_until),
                        rating = coalesce($rating, rating),
                        attributes = attributes || $attrs
                    where id = $targetId and tenant_id = $tenantId""".update.run
            _ <- propId.traverse_ { pid =>
              sql"""insert into vendor_property_link (tenant_id, vendor_id, property_id)
                    values ($tenantId, $targetId, $pid) on conflict do nothing""".update.run
            }
            _ <-
              sql"""update bulk_import_rows
                    set committed_entity_id = $targetId, previous_snapshot = $snapJson, updated_at = now()
                    where id = ${row.id} and tenant_id = $tenantId""".update.run
          } yield (targetId, true, None, None)
        } else {
          for {
            newId <-
              sql"""insert into vendors (tenant_id, owner_id, name, type, trade, nda_until, insurance_until, rating, attributes)
                    values ($tenantId, $actorId, $name, $vType, $trade, $nda, $ins, $rating, $attrs)
                    returning id""".query[UUID].unique
            _ <- propId.traverse_ { pid =>
              sql"""insert into vendor_property_link (tenant_id, vendor_id, property_id)
                    values ($tenantId, $newId, $pid) on conflict do nothing""".update.run
            }
            _ <-
              sql"""update bulk_import_rows
                    set committed_entity_id = $newId, updated_at = now()
                    where id = ${row.id} and tenant_id = $tenantId""".update.run
          } yield (newId, false, None, None)
        }

      case "products" =>
        val name = c.get[String]("name").getOrElse("Product")
        val spec = c.get[Option[String]]("preferredSpec").toOption.flatten
        val unit = c.get[Option[String]]("unit").toOption.flatten
        val stock = c.get[String]("stockStatus").getOrElse("in_stock")
        val propId = c.get[Option[UUID]]("propertyId").toOption.flatten
        val attrs = c.downField("attributes").focus.getOrElse(Json.obj())

        if (isUpdate) {
          val targetId = row.duplicateOfId.get
          for {
            prev <-
              sql"""select name, preferred_spec, unit, stock_status, property_id, attributes
                    from products where id = $targetId and tenant_id = $tenantId"""
                .query[(String, Option[String], Option[String], String, Option[UUID], Json)]
                .option
            snapJson = prev.map { case (n, sp, u, st, pid, at) =>
              Json.obj(
                "name" -> n.asJson,
                "preferredSpec" -> sp.asJson,
                "unit" -> u.asJson,
                "stockStatus" -> st.asJson,
                "propertyId" -> pid.asJson,
                "attributes" -> at
              )
            }
            _ <-
              sql"""update products
                    set name = $name,
                        preferred_spec = coalesce($spec, preferred_spec),
                        unit = coalesce($unit, unit),
                        stock_status = $stock,
                        property_id = coalesce($propId, property_id),
                        attributes = attributes || $attrs
                    where id = $targetId and tenant_id = $tenantId""".update.run
            _ <-
              sql"""update bulk_import_rows
                    set committed_entity_id = $targetId, previous_snapshot = $snapJson, updated_at = now()
                    where id = ${row.id} and tenant_id = $tenantId""".update.run
          } yield (targetId, true, None, None)
        } else {
          for {
            newId <-
              sql"""insert into products (tenant_id, owner_id, property_id, name, preferred_spec, unit, stock_status, attributes)
                    values ($tenantId, $actorId, $propId, $name, $spec, $unit, $stock, $attrs)
                    returning id""".query[UUID].unique
            _ <-
              sql"""update bulk_import_rows
                    set committed_entity_id = $newId, updated_at = now()
                    where id = ${row.id} and tenant_id = $tenantId""".update.run
          } yield (newId, false, None, None)
        }

      case _ => // "people"
        val name = c.get[String]("name").getOrElse("Person")
        val role = c.get[Option[String]]("role").toOption.flatten
        val jur = c.get[Option[String]]("jurisdiction").toOption.flatten
        val propId = c.get[Option[UUID]]("propertyId").toOption.flatten
        val contract = c.get[Option[String]]("contractType").toOption.flatten
        val startDate =
          c.get[Option[String]]("startDate").toOption.flatten.flatMap(s => Try(LocalDate.parse(s)).toOption)
        val permitExp =
          c.get[Option[String]]("permitExpiry").toOption.flatten.flatMap(s => Try(LocalDate.parse(s)).toOption)
        val reviewDue =
          c.get[Option[String]]("reviewDue").toOption.flatten.flatMap(s => Try(LocalDate.parse(s)).toOption)
        val payroll = c.get[Option[String]]("payrollRef").toOption.flatten
        val notes = c.get[Option[String]]("notes").toOption.flatten

        if (isUpdate) {
          val targetId = row.duplicateOfId.get
          for {
            prev <-
              sql"""select name, role, jurisdiction, property_id, contract_type, start_date::text,
                           permit_expiry::text, review_due::text, payroll_ref, notes
                    from employment_records where id = $targetId and tenant_id = $tenantId"""
                .query[
                  (
                      String,
                      Option[String],
                      Option[String],
                      Option[UUID],
                      Option[String],
                      Option[String],
                      Option[String],
                      Option[String],
                      Option[String],
                      Option[String]
                  )
                ]
                .option
            snapJson = prev.map { case (n, rl, jr, pid, ct, sd, pe, rd, pr, nt) =>
              Json.obj(
                "name" -> n.asJson,
                "role" -> rl.asJson,
                "jurisdiction" -> jr.asJson,
                "propertyId" -> pid.asJson,
                "contractType" -> ct.asJson,
                "startDate" -> sd.asJson,
                "permitExpiry" -> pe.asJson,
                "reviewDue" -> rd.asJson,
                "payrollRef" -> pr.asJson,
                "notes" -> nt.asJson
              )
            }
            _ <-
              sql"""update employment_records
                    set name = $name,
                        role = coalesce($role, role),
                        jurisdiction = coalesce($jur, jurisdiction),
                        property_id = coalesce($propId, property_id),
                        contract_type = coalesce($contract, contract_type),
                        start_date = coalesce($startDate, start_date),
                        permit_expiry = coalesce($permitExp, permit_expiry),
                        review_due = coalesce($reviewDue, review_due),
                        payroll_ref = coalesce($payroll, payroll_ref),
                        notes = coalesce($notes, notes)
                    where id = $targetId and tenant_id = $tenantId""".update.run
            _ <-
              sql"""update bulk_import_rows
                    set committed_entity_id = $targetId, previous_snapshot = $snapJson, updated_at = now()
                    where id = ${row.id} and tenant_id = $tenantId""".update.run
          } yield (targetId, true, None, None)
        } else {
          for {
            newId <-
              sql"""insert into employment_records
                      (tenant_id, owner_id, name, role, jurisdiction, property_id, contract_type,
                       start_date, permit_expiry, review_due, payroll_ref, notes)
                    values
                      ($tenantId, $actorId, $name, $role, $jur, $propId, $contract,
                       $startDate, $permitExp, $reviewDue, $payroll, $notes)
                    returning id""".query[UUID].unique
            _ <-
              sql"""update bulk_import_rows
                    set committed_entity_id = $newId, updated_at = now()
                    where id = ${row.id} and tenant_id = $tenantId""".update.run
          } yield (newId, false, None, None)
        }
    }
  }

  /** Undo a committed import batch within `tenantId` without leaving partial or cross-tenant state:
    *   - Newly imported rows (`resolution = 'import'`) are soft-deleted (`deleted_at = now()`) in `tenantId`.
    *   - Updated existing rows (`resolution = 'update_existing'`) are restored from `previous_snapshot` in `tenantId`.
    */
  def undoBatch(
      batchId: UUID,
      actorId: UUID,
      tenantId: UUID
  ): ConnectionIO[Either[String, (ImportBatchRecord, Int)]] =
    getBatch(batchId, tenantId).flatMap {
      case None => (Left("not_found"): Either[String, (ImportBatchRecord, Int)]).pure[ConnectionIO]
      case Some(batch) if batch.status != "committed" =>
        (Left(s"conflict:Can only undo a committed batch (current status: ${batch.status})"): Either[
          String,
          (ImportBatchRecord, Int)
        ]).pure[ConnectionIO]
      case Some(batch) =>
        for {
          rowsWithSnapshots <-
            sql"""select id, resolution, committed_entity_id, previous_snapshot
                  from bulk_import_rows
                  where batch_id = $batchId and tenant_id = $tenantId and committed_entity_id is not null
                  order by row_number desc"""
              .query[(UUID, String, UUID, Option[Json])]
              .to[List]
          revertedCounts <- rowsWithSnapshots.traverse { case (rowId, res, entId, prevSnapOpt) =>
            val undoDomain =
              if (res == "update_existing" && prevSnapOpt.isDefined)
                restoreSnapshot(batch.targetDomain, entId, prevSnapOpt.get, tenantId)
              else
                softDeleteImported(batch.targetDomain, entId, tenantId)
            undoDomain.flatTap { _ =>
              sql"""update bulk_import_rows
                    set committed_entity_id = null, updated_at = now()
                    where id = $rowId and tenant_id = $tenantId""".update.run
            }
          }
          totalReverted = revertedCounts.sum
          updatedReport = batch.summaryReport.deepMerge(
            Json.obj(
              "undoneBy" -> actorId.asJson,
              "revertedEntityCount" -> totalReverted.asJson
            )
          )
          _ <-
            sql"""update bulk_import_batches
                  set status = 'undone',
                      summary_report = $updatedReport,
                      undone_at = now(),
                      updated_at = now()
                  where id = $batchId and tenant_id = $tenantId""".update.run
          after <- getBatch(batchId, tenantId).map(_.get)
        } yield Right((after, totalReverted)): Either[String, (ImportBatchRecord, Int)]
    }

  private def softDeleteImported(targetDomain: String, entityId: UUID, tenantId: UUID): ConnectionIO[Int] =
    targetDomain match {
      case "assets" =>
        sql"update assets set deleted_at = now(), updated_at = now() where id = $entityId and tenant_id = $tenantId".update.run
      case "vendors" =>
        sql"update vendors set deleted_at = now() where id = $entityId and tenant_id = $tenantId".update.run
      case "products" =>
        sql"update products set deleted_at = now() where id = $entityId and tenant_id = $tenantId".update.run
      case "people" =>
        sql"update employment_records set deleted_at = now() where id = $entityId and tenant_id = $tenantId".update.run
      case _ => 0.pure[ConnectionIO]
    }

  private def restoreSnapshot(
      targetDomain: String,
      entityId: UUID,
      snap: Json,
      tenantId: UUID
  ): ConnectionIO[Int] = {
    val c = snap.hcursor
    targetDomain match {
      case "assets" =>
        val title = c.get[String]("title").getOrElse("Untitled")
        val maker = c.get[Option[String]]("maker").toOption.flatten
        val catId = c.get[Option[UUID]]("categoryId").toOption.flatten
        val vert = c.get[Option[String]]("vertical").toOption.flatten
        val mode = c.get[String]("trackingMode").getOrElse("unique")
        val qty = c.get[Int]("quantity").getOrElse(1)
        val costMinor = c.get[Option[Long]]("costMinor").toOption.flatten
        val ccy = c.get[Option[String]]("currency").toOption.flatten
        val acqDate =
          c.get[Option[String]]("acquisitionDate").toOption.flatten.flatMap(s => Try(LocalDate.parse(s)).toOption)
        val locId = c.get[Option[UUID]]("locationId").toOption.flatten
        val note = c.get[Option[String]]("uncertaintyNote").toOption.flatten
        val attrs = c.downField("attributes").focus.getOrElse(Json.obj())
        sql"""update assets
              set title = $title, maker = $maker, category_id = $catId, vertical = $vert,
                  tracking_mode = $mode, quantity = $qty, acquisition_cost_minor = $costMinor,
                  acquisition_currency = $ccy, acquisition_date = $acqDate, location_id = $locId,
                  uncertainty_note = $note, attributes = $attrs, updated_at = now()
              where id = $entityId and tenant_id = $tenantId""".update.run
      case "vendors" =>
        val name = c.get[String]("name").getOrElse("Vendor")
        val vType = c.get[String]("type").getOrElse("business")
        val trade = c.get[Option[String]]("trade").toOption.flatten
        val nda = c.get[Option[String]]("ndaUntil").toOption.flatten.flatMap(s => Try(LocalDate.parse(s)).toOption)
        val ins =
          c.get[Option[String]]("insuranceUntil").toOption.flatten.flatMap(s => Try(LocalDate.parse(s)).toOption)
        val rating = c.get[Option[BigDecimal]]("rating").toOption.flatten
        val attrs = c.downField("attributes").focus.getOrElse(Json.obj())
        sql"""update vendors
              set name = $name, type = $vType, trade = $trade, nda_until = $nda,
                  insurance_until = $ins, rating = $rating, attributes = $attrs
              where id = $entityId and tenant_id = $tenantId""".update.run
      case "products" =>
        val name = c.get[String]("name").getOrElse("Product")
        val spec = c.get[Option[String]]("preferredSpec").toOption.flatten
        val unit = c.get[Option[String]]("unit").toOption.flatten
        val stock = c.get[String]("stockStatus").getOrElse("in_stock")
        val propId = c.get[Option[UUID]]("propertyId").toOption.flatten
        val attrs = c.downField("attributes").focus.getOrElse(Json.obj())
        sql"""update products
              set name = $name, preferred_spec = $spec, unit = $unit,
                  stock_status = $stock, property_id = $propId, attributes = $attrs
              where id = $entityId and tenant_id = $tenantId""".update.run
      case "people" =>
        val name = c.get[String]("name").getOrElse("Person")
        val role = c.get[Option[String]]("role").toOption.flatten
        val jur = c.get[Option[String]]("jurisdiction").toOption.flatten
        val propId = c.get[Option[UUID]]("propertyId").toOption.flatten
        val ct = c.get[Option[String]]("contractType").toOption.flatten
        val sd = c.get[Option[String]]("startDate").toOption.flatten.flatMap(s => Try(LocalDate.parse(s)).toOption)
        val pe = c.get[Option[String]]("permitExpiry").toOption.flatten.flatMap(s => Try(LocalDate.parse(s)).toOption)
        val rd = c.get[Option[String]]("reviewDue").toOption.flatten.flatMap(s => Try(LocalDate.parse(s)).toOption)
        val pr = c.get[Option[String]]("payrollRef").toOption.flatten
        val nt = c.get[Option[String]]("notes").toOption.flatten
        sql"""update employment_records
              set name = $name, role = $role, jurisdiction = $jur, property_id = $propId,
                  contract_type = $ct, start_date = $sd, permit_expiry = $pe, review_due = $rd,
                  payroll_ref = $pr, notes = $nt
              where id = $entityId and tenant_id = $tenantId""".update.run
      case _ => 0.pure[ConnectionIO]
    }
  }
}
