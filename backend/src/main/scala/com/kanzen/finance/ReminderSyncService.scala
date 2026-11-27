package com.kanzen.finance

import cats.syntax.all._
import com.kanzen.tenant.TenantPreferencesRepo
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.time.{Instant, LocalDate}
import java.time.temporal.ChronoUnit
import java.util.UUID
import scala.util.Try

final case class ReminderEventRow(
    id: UUID,
    reminderKey: String,
    title: String,
    startOn: LocalDate,
    timezone: String,
    category: String,
    source: String,
    linkedEntityType: String,
    linkedEntityId: UUID,
    propertyId: Option[UUID],
    isOverdueInPropertyTz: Boolean
)

final case class ReminderSyncSummary(
    billRemindersActive: Int,
    billRemindersRemoved: Int,
    assetRemindersActive: Int,
    assetRemindersRemoved: Int,
    deduplicatedMaintenanceCount: Int,
    deduplicatedManualEventCount: Int
)

/** Issue #31 — Idempotent Calendar reminder generator for:
  *   1. Recurring bills (due date + configurable lead-day advance reminder, respecting per-bill `lead_days`, tenant
  *      `bill_reminder_days`, and property timezone `Europe/London` vs `Asia/Singapore`) 2. Typed vehicle & asset
  *      due-date fields (`mot_due`/`motExpiry`, `tax_due`/`roadTaxExpiry`, `insurance_due`/`insuranceExpiry` +
  *      `asset_insurance.renewal_on`, `warranty_expiry` + `asset_warranties.ends_on`, `service_due`/`maintenance_due`)
  *      with deduplication against native `maintenance_plans` and manually authored `calendar_event_refs`.
  *
  * Writes directly to `calendar_event_refs` via `unique (tenant_id, reminder_key) where reminder_key is not null` so
  * `Calendar.scala` requires zero modifications and retries/reschedules are 100% idempotent.
  */
object ReminderSyncService {

  val DefaultDueWindowDays: Int = 7

  final case class TypedDueFieldSpec(
      fieldKind: String,
      label: String,
      jsonKeys: List[String],
      titleKeywords: List[String]
  )

  val AssetTypedFieldSpecs: List[TypedDueFieldSpec] = List(
    TypedDueFieldSpec(
      fieldKind = "mot",
      label = "MOT due",
      jsonKeys = List("mot_due", "mot_expiry", "motDue", "motExpiry"),
      titleKeywords = List("mot")
    ),
    TypedDueFieldSpec(
      fieldKind = "road_tax",
      label = "Road tax due",
      jsonKeys = List("tax_due", "tax_expiry", "road_tax_due", "roadTaxDue", "roadTaxExpiry"),
      titleKeywords = List("road tax", "vehicle tax", "tax", "ved")
    ),
    TypedDueFieldSpec(
      fieldKind = "insurance",
      label = "Insurance renewal",
      jsonKeys = List("insurance_due", "insurance_expiry", "insuranceDue", "insuranceExpiry"),
      titleKeywords = List("insurance", "policy", "renewal")
    ),
    TypedDueFieldSpec(
      fieldKind = "warranty",
      label = "Warranty expiry",
      jsonKeys = List("warranty_expiry", "warranty_due", "warrantyExpiry", "warrantyDue"),
      titleKeywords = List("warranty", "guarantee")
    ),
    TypedDueFieldSpec(
      fieldKind = "service",
      label = "Service due",
      jsonKeys = List("service_due", "next_service_due", "maintenance_due", "serviceDue", "maintenanceDue"),
      titleKeywords = List("service", "maintenance", "inspection", "annual check")
    )
  )

  def parseJsonLocalDate(attrs: Json, keys: List[String]): Option[LocalDate] =
    attrs.asObject.flatMap { obj =>
      val byLower = obj.toMap.map { case (k, v) => k.toLowerCase -> v }
      keys.iterator
        .flatMap(k => obj(k).orElse(byLower.get(k.toLowerCase)))
        .flatMap(_.asString)
        .map(_.trim)
        .filter(_.length >= 10)
        .flatMap(s => Try(LocalDate.parse(s.take(10))).toOption)
        .nextOption()
    }

  def extractRegistration(attrs: Json): Option[String] =
    attrs.asObject.flatMap { obj =>
      List("registration", "reg", "plate", "license_plate").iterator
        .flatMap(k => obj(k))
        .flatMap(_.asString)
        .map(_.trim)
        .filter(_.nonEmpty)
        .nextOption()
    }

  private def formatAmount(minor: Long, currency: String): String =
    f"${currency.trim.toUpperCase} ${minor / 100.0}%.2f"

  private def resolvePropertyTimezone(propertyId: Option[UUID], tenantId: UUID): ConnectionIO[String] =
    propertyId match {
      case None => "Europe/London".pure[ConnectionIO]
      case Some(pid) =>
        sql"select jurisdiction from properties where id = $pid and tenant_id = $tenantId"
          .query[Option[String]]
          .option
          .map(jOpt => BillService.resolveTimezoneForJurisdiction(jOpt.flatten))
    }

  private def upsertReminderRow(
      tenantId: UUID,
      ownerId: Option[UUID],
      reminderKey: String,
      title: String,
      startOn: LocalDate,
      timezone: String,
      category: String,
      source: String,
      sourceId: UUID,
      linkedEntityType: String,
      linkedEntityId: UUID,
      propertyId: Option[UUID]
  ): ConnectionIO[UUID] =
    sql"""insert into calendar_event_refs (
            owner_id, tenant_id, title, start_on, timezone, category, source, source_id,
            property_id, reminder_key, linked_entity_type, linked_entity_id, updated_at, deleted_at
          )
          values (
            $ownerId, $tenantId, $title, $startOn, $timezone, $category, $source, $sourceId,
            $propertyId, $reminderKey, $linkedEntityType, $linkedEntityId, now(), null
          )
          on conflict (tenant_id, reminder_key) where reminder_key is not null
          do update set
            title = excluded.title,
            start_on = excluded.start_on,
            timezone = excluded.timezone,
            category = excluded.category,
            source = excluded.source,
            source_id = excluded.source_id,
            property_id = excluded.property_id,
            linked_entity_type = excluded.linked_entity_type,
            linked_entity_id = excluded.linked_entity_id,
            deleted_at = null,
            updated_at = now()
          returning id""".query[UUID].unique

  /** Sync `calendar_event_refs` reminders (`due` + optional `lead` advance event) for a single bill idempotently. */
  def syncBill(
      tenantId: UUID,
      bill: Bill,
      actorId: Option[UUID] = None
  ): ConnectionIO[(Int, Int)] = {
    val dueKey = s"bill:${bill.id}:due"
    val leadKey = s"bill:${bill.id}:lead"
    if (bill.status != "active" || bill.nextDue.isEmpty) {
      sql"""update calendar_event_refs
            set deleted_at = now(), updated_at = now()
            where tenant_id = $tenantId
              and linked_entity_type = 'bill'
              and linked_entity_id = ${bill.id}
              and deleted_at is null""".update.run.map(removed => (0, removed))
    } else {
      val dueOn = bill.nextDue.get
      for {
        prefs <- TenantPreferencesRepo.get(tenantId)
        tz <- resolvePropertyTimezone(bill.propertyId, tenantId)
        effectiveLead = if (bill.leadDays >= 0) bill.leadDays else prefs.billReminderDays
        amtText = formatAmount(bill.amountMinor, bill.currency)
        _ <- upsertReminderRow(
          tenantId = tenantId,
          ownerId = actorId,
          reminderKey = dueKey,
          title = s"Bill due: ${bill.payee} ($amtText)",
          startOn = dueOn,
          timezone = tz,
          category = "bill",
          source = "bill",
          sourceId = bill.id,
          linkedEntityType = "bill",
          linkedEntityId = bill.id,
          propertyId = bill.propertyId
        )
        leadOutcome <-
          if (effectiveLead > 0) {
            val leadOn = dueOn.minusDays(effectiveLead.toLong)
            upsertReminderRow(
              tenantId = tenantId,
              ownerId = actorId,
              reminderKey = leadKey,
              title = s"Upcoming bill (${effectiveLead}d): ${bill.payee} ($amtText)",
              startOn = leadOn,
              timezone = tz,
              category = "bill",
              source = "bill_reminder",
              sourceId = bill.id,
              linkedEntityType = "bill",
              linkedEntityId = bill.id,
              propertyId = bill.propertyId
            ).as((2, 0))
          } else {
            sql"""update calendar_event_refs
                  set deleted_at = now(), updated_at = now()
                  where tenant_id = $tenantId
                    and reminder_key = $leadKey
                    and deleted_at is null""".update.run.map(removed => (1, removed))
          }
      } yield leadOutcome
    }
  }

  private final case class AssetCandidateRow(
      assetId: UUID,
      title: String,
      ownershipStatus: String,
      deletedAt: Option[Instant],
      attributes: Json,
      propertyId: Option[UUID],
      jurisdiction: Option[String]
  )

  private final case class ManualCalRow(
      id: UUID,
      title: String,
      startOn: LocalDate,
      sourceId: Option[UUID],
      linkedEntityId: Option[UUID]
  )

  def withinWindow(a: LocalDate, b: LocalDate, windowDays: Int): Boolean =
    math.abs(ChronoUnit.DAYS.between(a, b)) <= windowDays.toLong

  private def matchesManualEvent(
      ev: ManualCalRow,
      assetId: UUID,
      assetTitle: String,
      regOpt: Option[String],
      spec: TypedDueFieldSpec,
      dueDate: LocalDate,
      windowDays: Int
  ): Boolean =
    withinWindow(ev.startOn, dueDate, windowDays) && {
      val directEntityLink = ev.sourceId.contains(assetId) || ev.linkedEntityId.contains(assetId)
      if (directEntityLink) true
      else {
        val lowTitle = ev.title.toLowerCase
        val assetHit =
          (assetTitle.trim.length >= 3 && lowTitle.contains(assetTitle.trim.toLowerCase)) ||
            regOpt.exists(r => r.length >= 3 && lowTitle.contains(r.toLowerCase))
        val kindHit = spec.titleKeywords.exists(kw => lowTitle.contains(kw))
        assetHit && kindHit
      }
    }

  /** Idempotently synchronize all recurring bill reminders AND vehicle/asset typed due-date reminders for `tenantId`.
    */
  def syncTenant(
      tenantId: UUID,
      actorId: Option[UUID] = None,
      dueWindowDays: Int = DefaultDueWindowDays
  ): ConnectionIO[ReminderSyncSummary] =
    for {
      bills <- BillRepo.listAllForSync(tenantId)
      billCounts <- bills.traverse(b => syncBill(tenantId, b, actorId))
      billActive = billCounts.map(_._1).sum
      billRemoved = billCounts.map(_._2).sum

      assets <-
        sql"""select a.id, a.title, a.ownership_status, a.deleted_at, a.attributes, loc.property_id, p.jurisdiction
              from assets a
              left join locations loc on loc.id = a.location_id and loc.tenant_id = $tenantId
              left join properties p on p.id = loc.property_id and p.tenant_id = $tenantId
              where a.tenant_id = $tenantId"""
          .query[AssetCandidateRow]
          .to[List]

      insuranceRows <-
        sql"""select distinct on (asset_id) asset_id, renewal_on
              from asset_insurance
              where tenant_id = $tenantId and insured = true and renewal_on is not null
              order by asset_id, created_at desc"""
          .query[(UUID, LocalDate)]
          .to[List]
      insuranceByAsset = insuranceRows.toMap

      warrantyRows <-
        sql"""select distinct on (asset_id) asset_id, ends_on
              from asset_warranties
              where tenant_id = $tenantId and ends_on is not null
              order by asset_id, ends_on asc"""
          .query[(UUID, LocalDate)]
          .to[List]
      warrantyByAsset = warrantyRows.toMap

      maintPlans <-
        sql"""select asset_id, next_due
              from maintenance_plans
              where tenant_id = $tenantId and active = true and asset_id is not null and next_due is not null"""
          .query[(UUID, LocalDate)]
          .to[List]
      maintByAsset = maintPlans.groupMap(_._1)(_._2)

      manualEvents <-
        sql"""select id, title, start_on, source_id, linked_entity_id
              from calendar_event_refs
              where tenant_id = $tenantId
                and deleted_at is null
                and reminder_key is null
                and start_on is not null"""
          .query[ManualCalRow]
          .to[List]

      assetOutcomes <- assets.traverse { a =>
        val isLiveAsset =
          a.deletedAt.isEmpty && !Set("disposed", "sold", "lost").contains(a.ownershipStatus.toLowerCase)
        if (!isLiveAsset) {
          sql"""update calendar_event_refs
                set deleted_at = now(), updated_at = now()
                where tenant_id = $tenantId
                  and linked_entity_type = 'asset'
                  and linked_entity_id = ${a.assetId}
                  and deleted_at is null""".update.run.map(rem => (0, rem, 0, 0))
        } else {
          val regOpt = extractRegistration(a.attributes)
          val tz = BillService.resolveTimezoneForJurisdiction(a.jurisdiction)
          val assetMaintDates = maintByAsset.getOrElse(a.assetId, Nil)

          AssetTypedFieldSpecs
            .traverse { spec =>
              val remKey = s"asset:${a.assetId}:${spec.fieldKind}"
              val extractedDateOpt: Option[LocalDate] = spec.fieldKind match {
                case "insurance" =>
                  insuranceByAsset.get(a.assetId).orElse(parseJsonLocalDate(a.attributes, spec.jsonKeys))
                case "warranty" =>
                  warrantyByAsset.get(a.assetId).orElse(parseJsonLocalDate(a.attributes, spec.jsonKeys))
                case _ =>
                  parseJsonLocalDate(a.attributes, spec.jsonKeys)
              }

              extractedDateOpt match {
                case None =>
                  sql"""update calendar_event_refs
                        set deleted_at = now(), updated_at = now()
                        where tenant_id = $tenantId
                          and reminder_key = $remKey
                          and deleted_at is null""".update.run.map(rem => (0, rem, 0, 0))
                case Some(dueOn) =>
                  val dupMaint = assetMaintDates.exists(md => withinWindow(md, dueOn, dueWindowDays))
                  val dupManual =
                    manualEvents.exists(ev =>
                      matchesManualEvent(ev, a.assetId, a.title, regOpt, spec, dueOn, dueWindowDays)
                    )
                  if (dupMaint || dupManual) {
                    sql"""update calendar_event_refs
                          set deleted_at = now(), updated_at = now()
                          where tenant_id = $tenantId
                            and reminder_key = $remKey
                            and deleted_at is null""".update.run.map { rem =>
                      (0, rem, if (dupMaint) 1 else 0, if (!dupMaint && dupManual) 1 else 0)
                    }
                  } else {
                    val regSuffix = regOpt.fold("")(r => s" ($r)")
                    val title = s"${spec.label}: ${a.title}$regSuffix"
                    upsertReminderRow(
                      tenantId = tenantId,
                      ownerId = actorId,
                      reminderKey = remKey,
                      title = title,
                      startOn = dueOn,
                      timezone = tz,
                      category = "maintenance",
                      source = "asset_reminder",
                      sourceId = a.assetId,
                      linkedEntityType = "asset",
                      linkedEntityId = a.assetId,
                      propertyId = a.propertyId
                    ).as((1, 0, 0, 0))
                  }
              }
            }
            .map { list =>
              (list.map(_._1).sum, list.map(_._2).sum, list.map(_._3).sum, list.map(_._4).sum)
            }
        }
      }
    } yield ReminderSyncSummary(
      billRemindersActive = billActive,
      billRemindersRemoved = billRemoved,
      assetRemindersActive = assetOutcomes.map(_._1).sum,
      assetRemindersRemoved = assetOutcomes.map(_._2).sum,
      deduplicatedMaintenanceCount = assetOutcomes.map(_._3).sum,
      deduplicatedManualEventCount = assetOutcomes.map(_._4).sum
    )

  def listActiveReminders(tenantId: UUID, asOf: Instant = Instant.now()): ConnectionIO[List[ReminderEventRow]] =
    sql"""select id, reminder_key, title, start_on, timezone, coalesce(category, 'bill'),
                 source, coalesce(linked_entity_type, 'bill'), linked_entity_id, property_id
          from calendar_event_refs
          where tenant_id = $tenantId
            and reminder_key is not null
            and linked_entity_id is not null
            and deleted_at is null
          order by start_on asc, title asc"""
      .query[(UUID, String, String, LocalDate, String, String, String, String, UUID, Option[UUID])]
      .to[List]
      .map(_.map { case (id, rk, title, startOn, tz, cat, src, et, eid, pid) =>
        val propToday = BillService.propertyLocalDate(asOf, tz)
        ReminderEventRow(
          id = id,
          reminderKey = rk,
          title = title,
          startOn = startOn,
          timezone = tz,
          category = cat,
          source = src,
          linkedEntityType = et,
          linkedEntityId = eid,
          propertyId = pid,
          isOverdueInPropertyTz = startOn.isBefore(propToday)
        )
      })
}
