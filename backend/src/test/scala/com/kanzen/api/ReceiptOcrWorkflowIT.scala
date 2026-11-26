package com.kanzen.api

import cats.effect.{IO, Resource}
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.finance.ExpenseRepo
import com.kanzen.identity.UserRepo
import com.kanzen.receipt.{HttpBedrockReceiptOcr, ReceiptRepo}
import com.kanzen.s3.ObjectStore
import com.kanzen.tenant.TenantRepo
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import doobie.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.util.{Base64, UUID}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._

/** Issue #14 — End-to-end Receipt Upload -> Write-Once Source Document -> Versioned OCR Parse Runs -> Human Review &
  * Tenant-Scoped Merchant Learning (#19) -> Idempotent Expense Posting suite.
  */
object ReceiptOcrWorkflowIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private def withOcrServer[A](run: (String, AtomicInteger, AtomicInteger) => IO[A]): IO[A] = {
    val calls = new AtomicInteger(0)
    val failCount = new AtomicInteger(1) // fail first call with 503 to verify retry
    val acquire = IO.blocking {
      val srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      srv.createContext(
        "/v1/receipts/extract",
        (ex: HttpExchange) => {
          val c = calls.incrementAndGet()
          if (failCount.getAndDecrement() > 0) {
            val err = """{"error":"throttled"}""".getBytes(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(503, err.length.toLong)
            ex.getResponseBody.write(err)
            ex.getResponseBody.close()
          } else {
            val body =
              s"""{
                 |  "modelVersion": "bedrock-claude-3-5-v$c",
                 |  "schemaVersion": "2026-11-v1",
                 |  "merchant": "Fortnum & Mason",
                 |  "receiptDate": "2026-11-19",
                 |  "totalMinor": 14850,
                 |  "taxMinor": 2475,
                 |  "currency": "GBP",
                 |  "lines": [
                 |    { "description": "Royal Blend Tea 250g", "quantity": 1.0, "totalMinor": 9850, "currency": "GBP" },
                 |    { "description": "Piccadilly Biscuits 200g", "quantity": 1.0, "totalMinor": 5000, "currency": "GBP" }
                 |  ],
                 |  "fieldConfidences": {
                 |    "merchant": 0.97,
                 |    "receiptDate": 0.94,
                 |    "totalMinor": 0.96,
                 |    "taxMinor": 0.72,
                 |    "currency": 0.99,
                 |    "category": 0.55
                 |  }
                 |}""".stripMargin
            val bytes = body.getBytes(StandardCharsets.UTF_8)
            ex.getResponseHeaders.set("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.length.toLong)
            ex.getResponseBody.write(bytes)
            ex.getResponseBody.close()
          }
        }
      )
      srv.start()
      srv
    }
    Resource
      .make(acquire)(srv => IO.blocking(srv.stop(0)))
      .use(srv => run(s"http://127.0.0.1:${srv.getAddress.getPort}", calls, failCount))
  }

  private def mkPrincipal(xa: Transactor[IO], prefix: String): IO[Principal] =
    for {
      tid <- TenantRepo.create(s"$prefix-${UUID.randomUUID().toString.take(8)}", s"Tenant $prefix").transact(xa)
      u <- UserRepo
        .createInTenant(s"Owner $prefix", s"$prefix-${tid.toString.take(6)}@rcpt.test", "principal", tid)
        .transact(xa)
    } yield Principal(u.id, u.id.toString, u.email, "principal", None, tid)

  test(
    "Upload stores write-once original, retries OCR, flags low-confidence fields, preserves superseded parse runs, learns tenant hints, and posts expense idempotently"
  ) { xa =>
    withOcrServer { (baseUrl, calls, _) =>
      val ocr = new HttpBedrockReceiptOcr(
        baseUrlOpt = Some(baseUrl),
        apiKeyOpt = Some("ocr-test-key"),
        maxRetries = 2,
        retryBackoff = 10.millis
      )
      val pdfBytes = "%PDF-1.4 Fortnum Receipt Fixture".getBytes(StandardCharsets.UTF_8)
      val b64 = Base64.getEncoder.encodeToString(pdfBytes)

      for {
        store <- ObjectStore.inMemory
        pA <- mkPrincipal(xa, "rcptA")
        pB <- mkPrincipal(xa, "rcptB")

        // 1. Upload triggers 1 retry on 503, stores write-once source doc, creates parse run #1, flags low confidence (< 0.80)
        uploaded <- Receipts
          .upload(
            xa,
            store,
            pA,
            Receipts.UploadReceiptReq("fortnum-2026-11-19.pdf", "application/pdf", b64),
            ocr
          )
          .map(_.toOption.get)

        // Cross-tenant isolation on detail, reparse, update, and post-expense
        bDetail <- Receipts.detail(xa, pB, uploaded.receipt.id, Some(store))
        bReparse <- Receipts.reparse(xa, store, pB, uploaded.receipt.id, ocr)
        bPost <- Receipts.postExpense(xa, pB, uploaded.receipt.id, Receipts.PostExpenseReq())

        // 2. Re-parse creates Run #2 and marks Run #1 superseded_by_run_id = Run #2 without overwriting Run #1
        reparsed <- Receipts.reparse(xa, store, pA, uploaded.receipt.id, ocr).map(_.toOption.get)

        // 3. Human review & edit updates fields + lines and seeds tenant-scoped merchant_category_hints
        reviewed <- Receipts
          .update(
            xa,
            pA,
            uploaded.receipt.id,
            Receipts.PatchReceiptReq(
              merchant = Some("Fortnum & Mason"),
              receiptDate = Some(LocalDate.of(2026, 11, 20)),
              totalMinor = Some(15200L),
              taxMinor = Some(2533L),
              currency = Some("GBP"),
              category = Some("Entertaining & Gifts"),
              lineItems = Some(
                List(
                  Receipts
                    .PatchLineReq("Royal Blend Caddy 250g", Some(10200L), Some("GBP"), Some("Entertaining & Gifts")),
                  Receipts
                    .PatchLineReq("Piccadilly Biscuits 200g", Some(5000L), Some("GBP"), Some("Entertaining & Gifts"))
                )
              )
            ),
            Some(store)
          )
          .map(_.toOption.get)

        hintA <- ReceiptRepo.lookupMerchantHint(pA.tenantId, "Fortnum & Mason").transact(xa)
        hintB <- ReceiptRepo.lookupMerchantHint(pB.tenantId, "Fortnum & Mason").transact(xa)

        // Subsequent upload in Tenant A for same merchant auto-applies learned category hint; Tenant B does not
        secondBytes = "%PDF-1.4 Fortnum Second Receipt".getBytes(StandardCharsets.UTF_8)
        secondUploadA <- Receipts
          .upload(
            xa,
            store,
            pA,
            Receipts
              .UploadReceiptReq("fortnum-second.pdf", "application/pdf", Base64.getEncoder.encodeToString(secondBytes)),
            ocr
          )
          .map(_.toOption.get)
        uploadB <- Receipts
          .upload(
            xa,
            store,
            pB,
            Receipts
              .UploadReceiptReq("fortnum-b.pdf", "application/pdf", Base64.getEncoder.encodeToString(secondBytes)),
            ocr
          )
          .map(_.toOption.get)

        // 4. Post to expenses TWICE -> idempotent (returns identical expenseId, single expense row in DB)
        post1 <- Receipts
          .postExpense(
            xa,
            pA,
            reviewed.receipt.id,
            Receipts.PostExpenseReq(deductible = Some(true), vatReclaimable = Some(true))
          )
          .map(_.toOption.get)
        post2 <- Receipts
          .postExpense(
            xa,
            pA,
            reviewed.receipt.id,
            Receipts.PostExpenseReq(deductible = Some(true), vatReclaimable = Some(true))
          )
          .map(_.toOption.get)
        allTenantExpenses <- ExpenseRepo.list(pA.tenantId, None).transact(xa)
      } yield {
        val run1 = reparsed.parseRuns.find(_.runNumber == 1).get
        val run2 = reparsed.parseRuns.find(_.runNumber == 2).get
        expect(calls.get() >= 2) and
          expect(uploaded.document.exists(d => d.immutable && d.downloadUrl.isDefined)) and
          expect(uploaded.receipt.status == "needs_review") and
          expect(uploaded.lowConfidenceFields.toSet == Set("category", "taxMinor")) and
          expect(bDetail.left.exists(_._1.code == 404)) and
          expect(bReparse.left.exists(_._1.code == 404)) and
          expect(bPost.left.exists(_._1.code == 404)) and
          expect(reparsed.parseRuns.size == 2) and
          expect(run1.supersededByRunId.contains(run2.id)) and
          expect(run2.supersededByRunId.isEmpty) and
          expect(reviewed.receipt.status == "confirmed") and
          expect(reviewed.receipt.totalMinor.contains(15200L)) and
          expect(reviewed.lines.exists(_.brandNorm.contains("royal-blend-caddy"))) and
          expect(hintA.exists(_.category == "Entertaining & Gifts")) and
          expect(hintB.isEmpty) and
          expect(secondUploadA.receipt.category.contains("Entertaining & Gifts")) and
          expect(uploadB.receipt.category.isEmpty) and
          expect(!post1.alreadyPosted) and
          expect(post2.alreadyPosted) and
          expect(post1.expenseId == post2.expenseId) and
          expect(allTenantExpenses.size == 1) and
          expect(allTenantExpenses.head.amountMinor == 15200L)
      }
    }
  }
}
