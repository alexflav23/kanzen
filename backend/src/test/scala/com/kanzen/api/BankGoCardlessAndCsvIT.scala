package com.kanzen.api

import cats.effect.{IO, Resource}
import com.kanzen.auth.Principal
import com.kanzen.bank.{BankNormalizer, BankRepo, GoCardlessBankProvider}
import com.kanzen.db.TestDb
import com.kanzen.identity.UserRepo
import com.kanzen.tenant.TenantRepo
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.duration._

/** Issue #13 — End-to-end GoCardless AIS consent/sync/expiry/outage/disconnect + CSV mapping/preview/commit suite
  * against PostgreSQL 16 (Testcontainers) and an embedded HTTP sandbox server.
  */
object BankGoCardlessAndCsvIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private def sendJson(ex: HttpExchange, status: Int, body: String): Unit = {
    val bytes = body.getBytes(StandardCharsets.UTF_8)
    ex.getResponseHeaders.set("Content-Type", "application/json")
    ex.sendResponseHeaders(status, bytes.length.toLong)
    val os = ex.getResponseBody
    os.write(bytes)
    os.close()
  }

  private final class SandboxControl {
    val reqStatus = new AtomicReference[String]("LN")
    val txStatusOverride = new AtomicInteger(200)
    val transientFailuresRemaining = new AtomicInteger(0)
    val deleteCalled = new AtomicInteger(0)
  }

  private def withGoCardlessSandbox[A](run: (String, SandboxControl) => IO[A]): IO[A] = {
    val ctrl = new SandboxControl
    val acquire = IO.blocking {
      val srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      srv.createContext(
        "/api/v2/token/new/",
        (ex: HttpExchange) => {
          sendJson(
            ex,
            200,
            """{"access":"gc-live-secret-tok-999","refresh":"gc-live-refresh-888","access_expires":86400}"""
          )
        }
      )
      srv.createContext(
        "/api/v2/requisitions/",
        (ex: HttpExchange) => {
          val path = ex.getRequestURI.getPath
          if (ex.getRequestMethod == "POST" && path == "/api/v2/requisitions/") {
            sendJson(
              ex,
              201,
              """{"id":"req-coutts-1","status":"LN","institution_name":"Coutts & Co","link":"https://ob.gocardless.test/start/req-coutts-1","accounts":["gc-acct-coutts-1"]}"""
            )
          } else if (ex.getRequestMethod == "DELETE") {
            ctrl.deleteCalled.incrementAndGet()
            sendJson(ex, 200, """{"summary":"Deleted"}""")
          } else {
            val st = ctrl.reqStatus.get()
            sendJson(ex, 200, s"""{"id":"req-coutts-1","status":"$st","accounts":["gc-acct-coutts-1"]}""")
          }
        }
      )
      srv.createContext(
        "/api/v2/accounts/gc-acct-coutts-1/transactions/",
        (ex: HttpExchange) => {
          if (ctrl.transientFailuresRemaining.getAndDecrement() > 0) {
            sendJson(ex, 503, """{"detail":"Temporary upstream maintenance"}""")
          } else {
            val code = ctrl.txStatusOverride.get()
            if (code != 200) {
              sendJson(ex, code, s"""{"detail":"Error $code"}""")
            } else {
              sendJson(
                ex,
                200,
                """{
                  |  "transactions": {
                  |    "booked": [
                  |      {
                  |        "transactionId": "gc-tx-101",
                  |        "bookingDate": "2026-11-20",
                  |        "transactionAmount": { "amount": "-42.50", "currency": "GBP" },
                  |        "creditorName": "Waitrose",
                  |        "remittanceInformationUnstructured": "Waitrose, Canary Wharf"
                  |      },
                  |      {
                  |        "transactionId": "gc-tx-102",
                  |        "bookingDate": "2026-11-21",
                  |        "transactionAmount": { "amount": "2500.00", "currency": "GBP" },
                  |        "debtorName": "Dividend Trust",
                  |        "remittanceInformationUnstructured": "Quarterly Distribution"
                  |      }
                  |    ]
                  |  }
                  |}""".stripMargin
              )
            }
          }
        }
      )
      srv.start()
      srv
    }
    Resource
      .make(acquire)(srv => IO.blocking(srv.stop(0)))
      .use(srv => run(s"http://127.0.0.1:${srv.getAddress.getPort}", ctrl))
  }

  private def mkTenantActor(xa: Transactor[IO], role: String, prefix: String): IO[Principal] =
    for {
      tid <- TenantRepo.create(s"$prefix-${UUID.randomUUID().toString.take(8)}", s"Tenant $prefix").transact(xa)
      u <- UserRepo
        .createInTenant(s"User $prefix", s"$prefix-${tid.toString.take(6)}@bank.test", role, tid)
        .transact(xa)
    } yield Principal(u.id, u.id.toString, u.email, role, None, tid)

  test(
    "GoCardless AIS lifecycle: encrypted credentials, incremental idempotent sync, CSV dedup/preview/commit, expiry, outage retry, and disconnect"
  ) { xa =>
    withGoCardlessSandbox { (baseUrl, ctrl) =>
      val provider = new GoCardlessBankProvider(
        baseUrlOpt = Some(baseUrl),
        secretId = "sid-test",
        secretKey = "skey-test",
        maxRetries = 2,
        retryBackoff = 10.millis
      )
      for {
        pA <- mkTenantActor(xa, "principal", "bankA")
        pB <- mkTenantActor(xa, "principal", "bankB")
        staffA <- UserRepo
          .createInTenant("Staff A", s"staff-${UUID.randomUUID().toString.take(6)}@bank.test", "staff", pA.tenantId)
          .transact(xa)
          .map(u => Principal(u.id, u.id.toString, u.email, "staff", None, pA.tenantId))
        acct <- BankRepo.createAccount("Coutts Private Current", "GBP", Some("current"), pA.tenantId).transact(xa)

        // Staff denied connect (audited)
        staffDenied <- Bank.connect(xa, staffA, acct.id, Bank.ConnectReq("COUTTS_COUTGB22"), provider)

        // Connect GoCardless AIS
        connected <- Bank.connect(xa, pA, acct.id, Bank.ConnectReq("COUTTS_COUTGB22"), provider).map(_.toOption.get)
        rawEncrypted <-
          sql"select encrypted_credentials::text from bank_connections where account_id = ${acct.id} and tenant_id = ${pA.tenantId}"
            .query[String]
            .unique
            .transact(xa)

        // Cross-tenant isolation on connection inspect & sync
        bSeesAConn <- Bank.connectionStatus(xa, pB, acct.id)
        bSyncsA <- Bank.syncWithProvider(xa, pB, acct.id, provider)

        // Sync #1 with 1 transient 503 failure -> retries & succeeds
        _ = ctrl.transientFailuresRemaining.set(1)
        sync1 <- Bank.syncWithProvider(xa, pA, acct.id, provider).map(_.toOption.get)
        // Replay sync #2 -> idempotent (0 inserted)
        sync2 <- Bank.syncWithProvider(xa, pA, acct.id, provider).map(_.toOption.get)
        statusAfterSync <- Bank.connectionStatus(xa, pA, acct.id).map(_.toOption.get)

        // Overlapping CSV preview: flags Waitrose (synced via AIS) as duplicateInDb, flags intra-file duplicate, flags bad row
        csv =
          """Date,Description,Amount,Currency
            |2026-11-20,"Waitrose Canary Wharf",-42.50,GBP
            |2026-11-22,"Harrods Knightsbridge",-185.00,GBP
            |2026-11-22,"Harrods, Knightsbridge",-185.00,GBP
            |not-a-date,"Broken Entry",abc,GBP""".stripMargin
        preview <- Bank
          .previewCsv(
            xa,
            pA,
            acct.id,
            Bank.CsvPreviewReq(
              csv,
              BankNormalizer.CsvColumnMapping(
                dateCol = "Date",
                descriptionCol = "Description",
                amountCol = Some("Amount"),
                currencyCol = Some("Currency")
              )
            )
          )
          .map(_.toOption.get)

        // Commit Harrods + user-corrected row #4 -> idempotent on second commit
        commitReq = Bank.CsvCommitReq(
          List(
            Bank.CsvCommitRow(
              LocalDate.of(2026, 11, 22),
              "Harrods Knightsbridge",
              signedAmountMinor = Some(-18500L),
              currency = "GBP"
            ),
            Bank.CsvCommitRow(
              LocalDate.of(2026, 11, 23),
              "Corrected Entry",
              signedAmountMinor = Some(-1500L),
              currency = "GBP"
            )
          )
        )
        commit1 <- Bank.commitCsv(xa, pA, acct.id, commitReq).map(_.toOption.get)
        commit2 <- Bank.commitCsv(xa, pA, acct.id, commitReq).map(_.toOption.get)

        // Consent expiry -> 409 consent_expired & status becomes 'expired', then reconnect restores 'active'
        _ = ctrl.reqStatus.set("EX")
        expiredSync <- Bank.syncWithProvider(xa, pA, acct.id, provider)
        expiredStatus <- Bank.connectionStatus(xa, pA, acct.id).map(_.toOption.get)
        _ = ctrl.reqStatus.set("LN")
        reconnected <- Bank.connect(xa, pA, acct.id, Bank.ConnectReq("COUTTS_COUTGB22"), provider).map(_.toOption.get)

        // Persistent upstream 503 outage -> 502 & status 'error' while preserving existing transactions
        _ = ctrl.txStatusOverride.set(503)
        outageSync <- Bank.syncWithProvider(xa, pA, acct.id, provider)
        _ = ctrl.txStatusOverride.set(200)

        // Disconnect -> revokes upstream requisition & blocks sync until reconnected
        disc <- Bank.disconnect(xa, pA, acct.id, provider).map(_.toOption.get)
        syncWhileDisconnected <- Bank.syncWithProvider(xa, pA, acct.id, provider)
        allTxs <- Bank.transactions(xa, pA, acct.id).map(_.toOption.get)
      } yield expect(staffDenied.left.exists(_._1.code == 403)) and
        expect(connected.connected && connected.status == "active") and
        expect(rawEncrypted.contains("AES-256-GCM+PBKDF2-HMAC-SHA256")) and
        expect(!rawEncrypted.contains("gc-live-secret-tok-999")) and
        expect(bSeesAConn.left.exists(_._1.code == 404)) and
        expect(bSyncsA.left.exists(_._1.code == 404)) and
        expect(sync1.parsed == 2 && sync1.inserted == 2) and
        expect(sync2.inserted == 0) and
        expect(statusAfterSync.cursorDate.isDefined && statusAfterSync.lastSyncedAt.isDefined) and
        expect(preview.validCount == 1 && preview.duplicateCount == 2 && preview.errorCount == 1) and
        expect(preview.rows.head.duplicateInDb) and
        expect(preview.rows(2).duplicateInFile) and
        expect(commit1.inserted == 2 && commit2.inserted == 0) and
        expect(expiredSync.left.exists(e => e._1.code == 409 && e._2.code == "consent_expired")) and
        expect(expiredStatus.status == "expired") and
        expect(reconnected.status == "active") and
        expect(outageSync.left.exists(_._1.code == 502)) and
        expect(!disc.connected && disc.status == "disconnected") and
        expect(ctrl.deleteCalled.get() >= 1) and
        expect(syncWhileDisconnected.left.exists(_._1.code == 409)) and
        expect(allTxs.size == 4)
    }
  }
}
