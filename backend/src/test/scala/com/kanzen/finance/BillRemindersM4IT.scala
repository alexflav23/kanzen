package com.kanzen.finance

import cats.effect.IO
import com.kanzen.api.Finance
import com.kanzen.asset.{AssetRepo, InsuranceRepo}
import com.kanzen.auth.Principal
import com.kanzen.calendar.CalendarRepo
import com.kanzen.db.TestDb
import com.kanzen.tenant.TenantRepo
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.syntax._
import weaver.IOSuite

import java.time.{Instant, LocalDate}
import java.util.UUID

/** Issue #31 integration tests — recurring bill editing (`future_only` vs `include_pending`), variance baseline
  * recalibration, skipped cycles, cancellation, property-timezone calendar reminders (`Europe/London` vs
  * `Asia/Singapore`), idempotent vehicle/asset typed due-date reminders, deduplication against native
  * `maintenance_plans` and manual `calendar_event_refs`, and strict multi-tenant isolation.
  */
object BillRemindersM4IT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private def setupEstate(xa: Transactor[IO], prefix: String): IO[(UUID, Principal, Principal, UUID, UUID)] = {
    val slug = s"$prefix-${UUID.randomUUID().toString.take(8)}"
    (for {
      tid <- TenantRepo.create(slug, s"Estate $slug")
      mgrId <-
        sql"""insert into users (display_name, email, role, status, tenant_id)
              values ('Estate Manager', ${s"mgr@$slug.test"}, 'manager', 'active', $tid)
              returning id""".query[UUID].unique
      staffId <-
        sql"""insert into users (display_name, email, role, status, tenant_id)
              values ('Estate Staff', ${s"staff@$slug.test"}, 'staff', 'active', $tid)
              returning id""".query[UUID].unique
      ukProp <-
        sql"""insert into properties (owner_id, tenant_id, name, jurisdiction, default_currency, status)
              values ($mgrId, $tid, 'Mayfair Residence', 'uk', 'GBP', 'active')
              returning id""".query[UUID].unique
      sgProp <-
        sql"""insert into properties (owner_id, tenant_id, name, jurisdiction, default_currency, status)
              values ($mgrId, $tid, 'Sentosa Villa', 'singapore', 'SGD', 'active')
              returning id""".query[UUID].unique
    } yield (
      tid,
      Principal(mgrId, s"sub-m-$slug", s"mgr@$slug.test", "manager", None, tid),
      Principal(staffId, s"sub-s-$slug", s"staff@$slug.test", "staff", None, tid),
      ukProp,
      sgProp
    )).transact(xa)
  }

  test(
    "#31 AC1/AC2/AC5 — bill edits enforce future_only vs include_pending scope, audit history, and variance recalibration"
  ) { xa =>
    val initialDue = LocalDate.of(2026, 12, 10)
    val rescheduledDue = LocalDate.of(2026, 12, 18)
    for {
      ctx <- setupEstate(xa, "bill-edit")
      (tid, mgr, staff, ukProp, _) = ctx

      bill <- Finance
        .createBill(
          xa,
          mgr,
          Finance.CreateBillReq(
            payee = "Thames Water",
            propertyId = Some(ukProp),
            category = Some("utilities"),
            amountMinor = 10000L,
            currency = "GBP",
            frequency = Some("monthly"),
            nextDueOn = Some(initialDue),
            reminderLeadDays = Some(5)
          )
        )
        .map(_.toOption.get)

      pmt <- Finance
        .schedule(xa, mgr, Finance.ScheduleReq(Some(bill.id), None, 10000L, "GBP", "manual"))
        .map(_.toOption.get)

      // Missing applyScope when editing amount/schedule is rejected (400)
      missingScope <- Finance.updateBill(
        xa,
        mgr,
        bill.id,
        Finance.UpdateBillReq(expectedAmountMinor = Some(15000L), applyScope = None)
      )

      // Staff denied (403) + audited
      staffDenied <- Finance.updateBill(
        xa,
        staff,
        bill.id,
        Finance.UpdateBillReq(expectedAmountMinor = Some(15000L), applyScope = Some("future_only"))
      )

      // 1) future_only updates recurring bill template, leaving scheduled pending payment at 10000
      futRes <- Finance
        .updateBill(
          xa,
          mgr,
          bill.id,
          Finance.UpdateBillReq(expectedAmountMinor = Some(15000L), applyScope = Some("future_only"))
        )
        .map(_.toOption.get)
      queueAfterFuture <- Finance.queue(xa, mgr).map(_.toOption.get)
      pmtAfterFuture = queueAfterFuture.find(_.id == pmt.id).get

      // 2) include_pending updates both bill template AND open scheduled payment
      incRes <- Finance
        .updateBill(
          xa,
          mgr,
          bill.id,
          Finance.UpdateBillReq(
            payee = Some("Thames Water Commercial"),
            expectedAmountMinor = Some(16500L),
            nextDueOn = Some(rescheduledDue),
            reminderLeadDays = Some(7),
            applyScope = Some("include_pending")
          )
        )
        .map(_.toOption.get)
      queueAfterInclude <- Finance.queue(xa, mgr).map(_.toOption.get)
      pmtAfterInclude = queueAfterInclude.find(_.id == pmt.id).get

      // 3) Variance baseline recalibration: next invoice at 16800 (+1.8% vs new 16500) does NOT false-alarm;
      //    whereas 21000 (+25% vs 16800) DOES flag variance!
      seenNormal <- Finance.recordSeen(xa, mgr, bill.id, 16800L).map(_.toOption.get)
      seenSpike <- Finance.recordSeen(xa, mgr, bill.id, 21000L).map(_.toOption.get)

      auditEntries <-
        sql"""select action, outcome from audit_log_entries
                where tenant_id = $tid and target_id = ${bill.id}"""
          .query[(String, String)]
          .to[List]
          .transact(xa)
    } yield expect(missingScope.left.exists(_._1.code == 400)) and
      expect(staffDenied.left.exists(_._1.code == 403)) and
      expect.eql(0, futRes.affectedPendingPayments) and
      expect(futRes.baselineRecalibrated) and
      expect.eql(10000L, pmtAfterFuture.amountMinor) and
      expect.eql(1, incRes.affectedPendingPayments) and
      expect.eql(16500L, pmtAfterInclude.amountMinor) and
      expect(pmtAfterInclude.dueDate.contains(rescheduledDue)) and
      expect(!seenNormal.varianceFlag) and
      expect(seenSpike.varianceFlag) and
      expect(auditEntries.contains(("bill.update", "denied"))) and
      expect(auditEntries.contains(("bill.update", "allow")))
  }

  test(
    "#31 AC3/AC4/AC6 — idempotent calendar reminders across rescheduling, skipped cycles, cancellation & property timezones"
  ) { xa =>
    val boundaryDue = LocalDate.of(2026, 11, 30)
    for {
      ctx <- setupEstate(xa, "bill-cal-tz")
      (tid, mgr, _, ukProp, sgProp) = ctx

      ukBill <- Finance
        .createBill(
          xa,
          mgr,
          Finance.CreateBillReq(
            payee = "Council Tax Westminster",
            propertyId = Some(ukProp),
            category = Some("tax"),
            amountMinor = 28000L,
            currency = "GBP",
            frequency = Some("monthly"),
            nextDueOn = Some(boundaryDue),
            reminderLeadDays = Some(5)
          )
        )
        .map(_.toOption.get)

      sgBill <- Finance
        .createBill(
          xa,
          mgr,
          Finance.CreateBillReq(
            payee = "SP Services Sentosa",
            propertyId = Some(sgProp),
            category = Some("utilities"),
            amountMinor = 42000L,
            currency = "SGD",
            frequency = Some("monthly"),
            nextDueOn = Some(boundaryDue),
            reminderLeadDays = Some(3)
          )
        )
        .map(_.toOption.get)

      // Retry sync twice — reminder IDs must be 100% idempotent
      rems1 <- ReminderSyncService.listActiveReminders(tid, Instant.parse("2026-11-30T22:30:00Z")).transact(xa)
      _ <- Finance.syncReminders(xa, mgr, Finance.SyncRemindersReq(Some(7)))
      _ <- Finance.syncReminders(xa, mgr, Finance.SyncRemindersReq(Some(7)))
      rems2 <- ReminderSyncService.listActiveReminders(tid, Instant.parse("2026-11-30T22:30:00Z")).transact(xa)

      ukDueRem = rems2.find(_.reminderKey == s"bill:${ukBill.id}:due").get
      ukLeadRem = rems2.find(_.reminderKey == s"bill:${ukBill.id}:lead").get
      sgDueRem = rems2.find(_.reminderKey == s"bill:${sgBill.id}:due").get

      // Merged calendar view includes both due and lead-day events with category = 'bill'
      calNov <- CalendarRepo
        .merged(tid, LocalDate.of(2026, 11, 20), LocalDate.of(2026, 12, 5))
        .transact(xa)

      // Skip cycle on ukBill -> advances 2026-11-30 to 2026-12-30 and moves the SAME reminder row in-place!
      skipped <- Finance
        .skipCycle(xa, mgr, ukBill.id, Finance.SkipCycleReq(Some("future_only")))
        .map(_.toOption.get)
      remsAfterSkip <- ReminderSyncService.listActiveReminders(tid, Instant.parse("2026-11-30T22:30:00Z")).transact(xa)
      ukDueAfterSkip = remsAfterSkip.find(_.reminderKey == s"bill:${ukBill.id}:due").get

      // Cancel sgBill with include_pending -> removes sgBill reminders from Calendar
      sgPmt <- Finance
        .schedule(xa, mgr, Finance.ScheduleReq(Some(sgBill.id), None, 42000L, "SGD", "manual"))
        .map(_.toOption.get)
      _ <- Finance
        .updateBill(
          xa,
          mgr,
          sgBill.id,
          Finance.UpdateBillReq(status = Some("cancelled"), applyScope = Some("include_pending"))
        )
        .map(_.toOption.get)
      remsAfterCancel <- ReminderSyncService.listActiveReminders(tid).transact(xa)
      qAfterCancel <- Finance.queue(xa, mgr).map(_.toOption.get)
    } yield expect(rems1.map(_.id) == rems2.map(_.id)) and
      expect.eql("Europe/London", ukDueRem.timezone) and
      expect.eql("Asia/Singapore", sgDueRem.timezone) and
      expect(ukLeadRem.startOn == LocalDate.of(2026, 11, 25)) and
      // At 2026-11-30T22:30:00Z: London is 2026-11-30 (not overdue), Singapore is 2026-12-01 (overdue!)
      expect(!ukDueRem.isOverdueInPropertyTz) and
      expect(sgDueRem.isOverdueInPropertyTz) and
      expect(calNov.exists(e => e.id == ukDueRem.id && e.category == "bill")) and
      expect(skipped.bill.nextDueOn.contains(LocalDate.of(2026, 12, 30))) and
      expect(ukDueRem.id == ukDueAfterSkip.id) and
      expect(ukDueAfterSkip.startOn == LocalDate.of(2026, 12, 30)) and
      expect(!remsAfterCancel.exists(_.linkedEntityId == sgBill.id)) and
      expect(qAfterCancel.find(_.id == sgPmt.id).exists(_.state == "cancelled"))
  }

  test(
    "#31 Vehicle/Asset typed due-date reminders deduplicate against maintenance_plans & manual calendar events + isolate tenants"
  ) { xa =>
    val motDate = LocalDate.of(2027, 1, 20)
    val taxDate = LocalDate.of(2027, 3, 15)
    val insDate = LocalDate.of(2027, 2, 10)
    val svcDate = LocalDate.of(2027, 4, 5)
    val manualMotDate = LocalDate.of(2027, 5, 12)

    for {
      ctxA <- setupEstate(xa, "veh-rem-a")
      ctxB <- setupEstate(xa, "veh-rem-b")
      (tidA, mgrA, _, _, sgPropA) = ctxA
      (_, mgrB, _, _, _) = ctxB

      setupAssets <- (for {
        catId <- AssetRepo.createCategory("Vehicles", None, tidA)
        locId <-
          sql"""insert into locations (owner_id, tenant_id, property_id, kind, name)
                  values (${mgrA.userId}, $tidA, $sgPropA, 'garage', 'Underground Garage')
                  returning id""".query[UUID].unique
        // Vehicle 1: MOT + Road Tax + relational Insurance + Service (covered by native maintenance plan!)
        v1 <- AssetRepo.insert(
          ownerId = mgrA.userId,
          tenantId = tidA,
          title = "Range Rover SV",
          maker = Some("Land Rover"),
          categoryId = catId,
          vertical = Some("vehicle"),
          trackingMode = "unique",
          quantity = 1,
          parentAssetId = None,
          acquisitionCostMinor = None,
          acquisitionCurrency = Some("SGD"),
          acquisitionDate = None,
          locationId = Some(locId),
          attributes = Json.obj(
            "registration" -> "SBA 1234A".asJson,
            "mot_due" -> motDate.toString.asJson,
            "roadTaxExpiry" -> taxDate.toString.asJson,
            "service_due" -> svcDate.toString.asJson
          )
        )
        _ <- InsuranceRepo.set(v1.id, insured = true, Some("POL-1"), None, Some(insDate), Some("Chubb"), tidA)
        // Native maintenance plan within ±7d of svcDate -> should deduplicate v1's service_due!
        _ <-
          sql"""insert into maintenance_plans (owner_id, tenant_id, property_id, asset_id, title, frequency, next_due, active)
                  values (${mgrA.userId}, $tidA, $sgPropA, ${v1.id}, 'Annual JLR Service', 'annually', ${svcDate
              .plusDays(2)}, true)""".update.run

        // Vehicle 2: MOT covered by a manually authored Calendar event -> should deduplicate!
        v2 <- AssetRepo.insert(
          ownerId = mgrA.userId,
          tenantId = tidA,
          title = "Porsche 911 GT3",
          maker = Some("Porsche"),
          categoryId = catId,
          vertical = Some("vehicle"),
          trackingMode = "unique",
          quantity = 1,
          parentAssetId = None,
          acquisitionCostMinor = None,
          acquisitionCurrency = Some("GBP"),
          acquisitionDate = None,
          locationId = None,
          attributes = Json.obj(
            "registration" -> "GT3 KZN".asJson,
            "motExpiry" -> manualMotDate.toString.asJson
          )
        )
        _ <- CalendarRepo.createNative(
          mgrA.userId,
          tidA,
          "MOT test — Porsche 911 GT3",
          manualMotDate.minusDays(1),
          "maintenance",
          None,
          "manual",
          None
        )
      } yield (v1.id, v2.id)).transact(xa)
      (v1Id, v2Id) = setupAssets

      sync1 <- Finance.syncReminders(xa, mgrA, Finance.SyncRemindersReq(Some(7))).map(_.toOption.get)
      sync2 <- Finance.syncReminders(xa, mgrA, Finance.SyncRemindersReq(Some(7))).map(_.toOption.get)
      activeA <- Finance.listReminders(xa, mgrA).map(_.toOption.get)
      activeB <- Finance.listReminders(xa, mgrB).map(_.toOption.get)
    } yield expect.eql(3, sync1.assetRemindersActive) and
      expect.eql(3, sync2.assetRemindersActive) and
      expect.eql(1, sync1.deduplicatedMaintenanceCount) and
      expect.eql(1, sync1.deduplicatedManualEventCount) and
      expect(activeA.exists(r => r.reminderKey == s"asset:$v1Id:mot" && r.timezone == "Asia/Singapore")) and
      expect(activeA.exists(r => r.reminderKey == s"asset:$v1Id:road_tax")) and
      expect(activeA.exists(r => r.reminderKey == s"asset:$v1Id:insurance" && r.startOn == insDate)) and
      expect(!activeA.exists(_.reminderKey == s"asset:$v1Id:service")) and
      expect(!activeA.exists(_.reminderKey == s"asset:$v2Id:mot")) and
      expect(activeB.isEmpty)
  }
}
