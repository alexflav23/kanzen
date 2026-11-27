package com.kanzen.notify

import cats.effect.IO
import com.kanzen.api.{Lists, Notifications, Products}
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.events.{Actor, Envelope, EventRepo, NotificationFanout, PurchaseRequestConsumer, Subject}
import com.kanzen.identity.UserRepo
import com.kanzen.tenant.TenantRepo
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import weaver.IOSuite

import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Milestone 4 Issue #36 — End-to-end PostgreSQL integration suite covering:
  *   1. Administrator `tenant_notification_policies` (`PUT /api/notifications/policy`, Principal-only + audited) &
  *      per-user `user_notification_preferences` (`PUT /api/notifications/preferences`) enforcing allowed channels and
  *      mandatory event types. 2. Timezone-aware quiet hours (`Europe/London` UK BST spring-forward night &
  *      `Asia/Singapore`), urgent-event immediate bypass (`security.alert`), idempotent `deferred_notifications`
  *      deduplication, and single-delivery release after the quiet window. 3. Mid-queue edge cases on `releaseDue`:
  *      - Preference change mid-queue (`cancelled_by_preference`)
  *      - Push device token revoked mid-queue (`skipped_revoked_device`)
  *      - Transient transport failure -> bounded retry -> single successful delivery (`attempts = 2`, zero duplicates).
  *        4. `PurchaseRequestConsumer` turning `product.out_of_stock` / `product.low` / `replenishment.suggested` into
  *        idempotent, audited, tenant-scoped **reviewable shopping-list items (`status = 'proposed'`)** — NEVER
  *        auto-purchasing — and notifying subscribed managers/principals.
  */
object NotificationPreferencesAndConsumerM4IT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private def setupHousehold(xa: Transactor[IO], label: String): IO[(UUID, Principal, Principal, Principal)] = {
    val slug = s"m4-not-$label-${UUID.randomUUID().toString.take(8)}"
    (for {
      tid <- TenantRepo.create(slug, s"Household $label")
      pr <- UserRepo.createInTenant(s"Principal $label", s"principal@$slug.test", "principal", tid)
      mg <- UserRepo.createInTenant(s"Manager $label", s"manager@$slug.test", "manager", tid)
      st <- UserRepo.createInTenant(s"Staff $label", s"staff@$slug.test", "staff", tid)
    } yield (
      tid,
      Principal(pr.id, s"p-$slug", pr.email, "principal", None, tid),
      Principal(mg.id, s"m-$slug", mg.email, "manager", None, tid),
      Principal(st.id, s"s-$slug", st.email, "staff", None, tid)
    )).transact(xa)
  }

  private def emitAndFanoutAt(xa: Transactor[IO], env: Envelope, at: Instant): IO[EventRepo.OutboxRow] =
    for {
      eid <- EventRepo.emit(env).transact(xa)
      rows <- EventRepo.unpublishedRows.transact(xa)
      row = rows.find(_.id == eid).get
      _ <- NotificationFanout.handleAt(row, at).transact(xa)
    } yield row

  test(
    "Issue #36 — admin policy locks mandatory events & allowed channels; DST quiet hours defer non-urgent & bypass urgent"
  ) { xa =>
    // 2026-03-28T23:30:00Z is Saturday night 23:30 GMT in Europe/London.
    // Clocks spring forward on 2026-03-29 at 01:00 GMT -> 02:00 BST, so 07:00 Europe/London on Mar 29 is 06:00:00Z!
    val duringUkSpringQuiet = Instant.parse("2026-03-28T23:30:00Z")
    val expectedDeliverAfter = Instant.parse("2026-03-29T06:00:00Z")

    for {
      hh <- setupHousehold(xa, "policy")
      (tid, principal, manager, _) = hh

      // Manager cannot update admin policy (403 + audited deny)
      mgrPolicyAttempt <- Notifications.updatePolicy(
        xa,
        manager,
        Notifications.UpdatePolicyReq(List("in_app"), List("security.alert"), List("security.alert"))
      )

      // Principal updates policy: allows in_app + email + push, marks security.alert mandatory & urgent
      _ <- Notifications
        .updatePolicy(
          xa,
          principal,
          Notifications.UpdatePolicyReq(
            allowedChannels = List("in_app", "email", "push"),
            mandatoryEventTypes = List("security.alert"),
            urgentEventTypes = List("security.alert")
          )
        )
        .map(_.toOption.get)

      // Manager tries to completely disable mandatory security.alert -> 400 BadRequest
      badMandatoryDisable <- Notifications.updatePreferences(
        xa,
        manager,
        Notifications.UpdatePreferencesReq(
          timeZone = "Europe/London",
          quietHoursEnabled = true,
          quietStartLocal = "22:00",
          quietEndLocal = "07:00",
          channelMatrix = Map("security.alert" -> Nil)
        )
      )

      // Manager enables Europe/London quiet hours 22:00 -> 07:00 and subscribes to * across in_app + email + push
      _ <- Notifications.createSub(xa, manager, Notifications.CreateSubReq("*", List("in_app", "email", "push")))
      _ <- Notifications.registerDevice(xa, manager, Notifications.DeviceReq("apns", s"tok-${UUID.randomUUID()}"))
      _ <- Notifications
        .updatePreferences(
          xa,
          manager,
          Notifications.UpdatePreferencesReq(
            timeZone = "Europe/London",
            quietHoursEnabled = true,
            quietStartLocal = "22:00",
            quietEndLocal = "07:00",
            channelMatrix = Map("task.completed" -> List("in_app", "email", "push"))
          )
        )
        .map(_.toOption.get)

      // 1) Non-urgent event during quiet hours -> queued in deferred_notifications with DST-aware 06:00Z, ZERO immediate inbox items!
      nonUrgentRow <- emitAndFanoutAt(
        xa,
        Envelope(
          "task.completed",
          Actor.system,
          Subject("task", UUID.randomUUID()),
          manager.userId,
          None,
          Json.obj(),
          tenantId = tid
        ),
        duringUkSpringQuiet
      )
      // Redelivering the exact same outbox event during quiet hours adds ZERO duplicate deferred rows!
      _ <- NotificationFanout.handleAt(nonUrgentRow, duringUkSpringQuiet).transact(xa)

      inboxDuringQuiet <- Notifications.inbox(xa, manager).map(_.toOption.get)
      queuedRows <- DeferredNotificationRepo.listForUser(tid, manager.userId).transact(xa)

      // 2) Urgent event (`security.alert`) during quiet hours -> bypasses quiet hours and lands immediately!
      _ <- emitAndFanoutAt(
        xa,
        Envelope(
          "security.alert",
          Actor.system,
          Subject("tenant", tid),
          manager.userId,
          None,
          Json.obj(),
          tenantId = tid
        ),
        duringUkSpringQuiet
      )
      inboxAfterUrgent <- Notifications.inbox(xa, manager).map(_.toOption.get)
    } yield expect(mgrPolicyAttempt.left.exists(_._1.code == 403)) and
      expect(badMandatoryDisable.left.exists(_._1.code == 400)) and
      expect(inboxDuringQuiet.items.isEmpty) and
      expect.eql(3, queuedRows.size) and // in_app, email, push — once each
      expect(queuedRows.forall(_.deliverAfter == expectedDeliverAfter)) and
      expect(inboxAfterUrgent.items.exists(_.`type` == "security.alert"))
  }

  test("Issue #36 — mid-queue preference opt-out, revoked push token, transient retry, and single-delivery dedupe") {
    xa =>
      val quietNow = Instant.parse("2026-07-10T16:30:00Z") // 00:30 local in Asia/Singapore (quiet 23:00 -> 07:00)
      val afterQuiet = Instant.parse("2026-07-10T23:05:00Z") // 07:05 local in Asia/Singapore

      val pushCalls = new AtomicInteger(0)
      val flakyPush = new PushTransport {
        def push(p: NotificationRepo.PushPending): IO[Unit] = IO.unit
        override def pushWithResult(p: NotificationRepo.PushPending): IO[PushDeliveryResult] =
          IO {
            val n = pushCalls.incrementAndGet()
            if (n == 1) throw PushTransportException(503, "APNs temporary 503", retryable = true)
            else PushDeliveryResult(Some("apns-msg-ok"), Nil)
          }
      }

      for {
        hh <- setupHousehold(xa, "edge")
        (tid, _, manager, staff) = hh

        devTokMgr = s"apns-mgr-${UUID.randomUUID()}"
        devTokStaff = s"fcm-staff-${UUID.randomUUID()}"

        // Both manager & staff enable Asia/Singapore quiet hours 23:00 -> 07:00
        _ <- Notifications.createSub(
          xa,
          manager,
          Notifications.CreateSubReq("task.completed", List("in_app", "email", "push"))
        )
        _ <- Notifications.registerDevice(xa, manager, Notifications.DeviceReq("apns", devTokMgr))
        _ <- Notifications.updatePreferences(
          xa,
          manager,
          Notifications.UpdatePreferencesReq(
            "Asia/Singapore",
            quietHoursEnabled = true,
            "23:00",
            "07:00",
            Map("task.completed" -> List("in_app", "email", "push"))
          )
        )

        _ <- Notifications.createSub(xa, staff, Notifications.CreateSubReq("task.assigned", List("push")))
        _ <- Notifications.registerDevice(xa, staff, Notifications.DeviceReq("fcm", devTokStaff))
        _ <- Notifications.updatePreferences(
          xa,
          staff,
          Notifications.UpdatePreferencesReq(
            "Asia/Singapore",
            quietHoursEnabled = true,
            "23:00",
            "07:00",
            Map("task.assigned" -> List("push"))
          )
        )

        // Enqueue during quiet hours for both users
        _ <- emitAndFanoutAt(
          xa,
          Envelope(
            "task.completed",
            Actor.system,
            Subject("task", UUID.randomUUID()),
            manager.userId,
            None,
            Json.obj(),
            tenantId = tid
          ),
          quietNow
        )
        _ <- emitAndFanoutAt(
          xa,
          Envelope(
            "task.assigned",
            Actor.system,
            Subject("task", UUID.randomUUID()),
            staff.userId,
            None,
            Json.obj(),
            tenantId = tid
          ),
          quietNow
        )

        // MID-QUEUE CHANGE 1: Manager disables `email` for `task.completed` before quiet window ends!
        _ <- Notifications.updatePreferences(
          xa,
          manager,
          Notifications.UpdatePreferencesReq(
            "Asia/Singapore",
            quietHoursEnabled = true,
            "23:00",
            "07:00",
            Map("task.completed" -> List("in_app", "push"))
          )
        )

        // MID-QUEUE CHANGE 2: Staff revokes their push device before quiet window ends!
        _ <- Notifications.revokeDevice(xa, staff, devTokStaff)

        // Release pass 1 after quiet hours:
        // - Manager in_app -> delivered
        // - Manager email -> cancelled_by_preference
        // - Manager push -> fails transiently (503) -> retried (remains queued with attempts = 1)
        // - Staff push -> skipped_revoked_device
        rel1 <- DeferredNotificationRepo.releaseDue(xa, afterQuiet, Some(tid), pushTransport = flakyPush)

        // Release pass 2: Manager push succeeds on retry -> delivered!
        rel2 <- DeferredNotificationRepo.releaseDue(xa, afterQuiet, Some(tid), pushTransport = flakyPush)

        // Release pass 3: nothing left queued -> 0 processed, zero duplicate deliveries!
        rel3 <- DeferredNotificationRepo.releaseDue(xa, afterQuiet, Some(tid), pushTransport = flakyPush)

        mgrNotifs <- Notifications.inbox(xa, manager).map(_.toOption.get)
        mgrEmails <- sql"select count(*) from outbound_emails where tenant_id = $tid and to_email = ${manager.email}"
          .query[Long]
          .unique
          .transact(xa)
      } yield expect.eql(1, rel1.cancelledByPreference) and
        expect.eql(1, rel1.skippedRevokedDevice) and
        expect.eql(1, rel1.retried) and
        expect.eql(1, rel1.delivered) and // in_app delivered on pass 1
        expect.eql(1, rel2.delivered) and // push delivered on pass 2
        expect.eql(0, rel3.processed) and
        expect.eql(2, pushCalls.get()) and // 1 transient failure + 1 success
        expect.eql(1, mgrNotifs.items.count(_.`type` == "task.completed")) and
        expect.eql(0L, mgrEmails) // cancelled by mid-queue preference opt-out!
  }

  test(
    "Issue #36 — PurchaseRequestConsumer creates reviewable proposed list items (never auto-orders), deduplicates, audits & isolates tenants"
  ) { xa =>
    for {
      hhA <- setupHousehold(xa, "buyA")
      (tidA, principalA, managerA, _) = hhA
      hhB <- setupHousehold(xa, "buyB")
      (tidB, _, managerB, _) = hhB

      _ <- Notifications.createSub(xa, principalA, Notifications.CreateSubReq("list.item_proposed", List("in_app")))

      prodA <- Products
        .create(
          xa,
          managerA,
          Products.CreateReq(
            name = "San Pellegrino Sparkling Water",
            preferredSpec = Some("750ml glass case"),
            unit = Some("case"),
            currentQty = Some(BigDecimal(2)),
            reorderQty = Some(BigDecimal(4))
          )
        )
        .map(_.toOption.get)
      _ <- Products.addProductVendor(
        xa,
        managerA,
        prodA.id,
        Products.ProductVendorReq(
          vendorName = Some("Ocado"),
          buyUrl = Some("https://ocado.com/san-pellegrino"),
          unitPriceMinor = Some(1800L),
          currency = Some("GBP"),
          isPreferred = true
        )
      )

      // Transition product to out_of_stock -> emits `product.out_of_stock` into event_outbox
      _ <- Products.markStockStatus(xa, managerA, prodA.id, Products.MarkStockStatusReq("out_of_stock"))
      unpublished1 <- EventRepo.unpublishedRows.transact(xa)
      stockEvt = unpublished1.find(e => e.tenantId == tidA && e.eventType == "product.out_of_stock").get

      // Run PurchaseRequestConsumer twice (simulating redelivery) + a second low_stock event while item is still open
      _ <- PurchaseRequestConsumer.handle(stockEvt).transact(xa)
      _ <- PurchaseRequestConsumer.handle(stockEvt).transact(xa)

      lowEid <- EventRepo
        .emit(
          Envelope(
            "product.low",
            Actor.user(managerA.userId),
            Subject("product", prodA.id),
            managerA.userId,
            None,
            Json.obj(),
            tenantId = tidA
          )
        )
        .transact(xa)
      lowRow <- EventRepo.unpublishedRows.map(_.find(_.id == lowEid).get).transact(xa)
      _ <- PurchaseRequestConsumer.handle(lowRow).transact(xa)

      // Cross-tenant spoof attempt: Tenant B event referencing Tenant A's productId MUST be ignored
      spoofEid <- EventRepo
        .emit(
          Envelope(
            "product.out_of_stock",
            Actor.user(managerB.userId),
            Subject("product", prodA.id),
            managerB.userId,
            None,
            Json.obj(),
            tenantId = tidB
          )
        )
        .transact(xa)
      spoofRow <- EventRepo.unpublishedRows.map(_.find(_.id == spoofEid).get).transact(xa)
      _ <- PurchaseRequestConsumer.handle(spoofRow).transact(xa)

      // Fan out the emitted `list.item_proposed` event so subscribed Principal receives notification
      proposedRows <- EventRepo.unpublishedRows
        .map(_.filter(r => r.tenantId == tidA && r.eventType == "list.item_proposed"))
        .transact(xa)
      _ <- proposedRows.headOption.fold(IO.unit)(r => NotificationFanout.handle(r).transact(xa))

      listsA <- Lists.lists(xa, managerA).map(_.toOption.get)
      itemsA <- Lists.items(xa, managerA, listsA.head.id).map(_.toOption.get)
      listsB <- Lists.lists(xa, managerB).map(_.toOption.get)
      princInbox <- Notifications.inbox(xa, principalA).map(_.toOption.get)
      auditCount <- sql"""select count(*) from audit_log_entries
                            where tenant_id = $tidA and action = 'purchase_request.proposed'
                              and detail->>'autoPurchased' = 'false'"""
        .query[Long]
        .unique
        .transact(xa)

      // Manager can review and approve the proposed item via standard Lists workflow
      _ <- Lists.approve(xa, managerA, itemsA.head.id).map(_.toOption.get)
      itemsAfterApprove <- Lists.items(xa, managerA, listsA.head.id).map(_.toOption.get)
    } yield expect.eql(1, itemsA.size) and
      expect.eql("proposed", itemsA.head.status) and // NEVER auto-ordered!
      expect.eql(4, itemsA.head.qty) and
      expect.eql(Some(7200L), itemsA.head.estPriceMinor) and // 4 * 1800 minor GBP
      expect(listsB.isEmpty) and
      expect.eql(1L, auditCount) and
      expect(princInbox.items.exists(_.`type` == "list.item_proposed")) and
      expect.eql("added", itemsAfterApprove.head.status)
  }
}
