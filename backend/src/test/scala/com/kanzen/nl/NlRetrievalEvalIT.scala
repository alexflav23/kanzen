package com.kanzen.nl

import cats.effect.{IO, Resource}
import com.kanzen.api.{NlQuery, Search}
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.docs.DocumentRepo
import com.kanzen.index.IndexReconcile
import com.kanzen.s3.ObjectStore
import com.kanzen.search.{BedrockEmbedConfig, HashedSemanticEmbeddingProvider, HttpBedrockEmbeddingProvider}
import com.kanzen.tenant.TenantRepo
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.syntax._
import weaver.IOSuite

import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.zip.Deflater

/** Issue #17 — Comprehensive evaluation & security suite verifying:
  *   - (a) Zero cross-tenant leakage in `/api/search` and `/api/nl/query`
  *   - (b) Zero cross-role, property-scope (`property_ids` + `user_property_scopes`), privacy (`private`,
  *     `principal_private`, `hr_private`), hidden general-ledger (`gl_*`), or impersonation elevation leakage
  *   - (c) Document body extraction (HTML, Markdown, compressed `FlateDecode` PDF) + OCR receipt/line-item indexing +
  *     paraphrase semantic retrieval + `HttpBedrockEmbeddingProvider` (Titan/Cohere HTTP JSON contract) + accurate
  *     citations linking back to immutable `documents.id`
  *   - (d) Transparent low-confidence abstention (`confidence < 0.35`, `abstained == true`)
  *   - (e) Guarded NL action proposals (`task.create`, `list_item.add`, forbidden financial refusal): zero domain
  *     mutation prior to explicit `POST /api/nl/proposals/:id/confirm` + audited execution on confirm.
  */
object NlRetrievalEvalIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor
  override def maxParallelism = 1

  private def buildFlatePdf(text: String): Array[Byte] = {
    val streamOps = s"BT /F1 12 Tf 72 720 Td ($text) Tj ET"
    val rawStream = streamOps.getBytes(StandardCharsets.ISO_8859_1)
    val deflater = new Deflater()
    deflater.setInput(rawStream)
    deflater.finish()
    val bos = new ByteArrayOutputStream()
    val buf = new Array[Byte](512)
    while (!deflater.finished()) {
      val n = deflater.deflate(buf)
      if (n > 0) bos.write(buf, 0, n)
    }
    deflater.end()
    val compressed = bos.toByteArray

    val out = new ByteArrayOutputStream()
    out.write("%PDF-1.4\n1 0 obj << /Length ".getBytes(StandardCharsets.ISO_8859_1))
    out.write(s"${compressed.length} /Filter /FlateDecode >>\nstream\n".getBytes(StandardCharsets.ISO_8859_1))
    out.write(compressed)
    out.write("\nendstream\nendobj\n%%EOF".getBytes(StandardCharsets.ISO_8859_1))
    out.toByteArray
  }

  private def bedrockStubServer: Resource[IO, String] =
    Resource
      .make(IO.blocking {
        val srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext(
          "/",
          (ex: HttpExchange) => {
            val reqStr = new String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
            val txt = io.circe.parser
              .parse(reqStr)
              .toOption
              .flatMap { j =>
                j.hcursor
                  .get[String]("inputText")
                  .toOption
                  .orElse(j.hcursor.downField("texts").downArray.as[String].toOption)
              }
              .getOrElse("")
            val vec = HashedSemanticEmbeddingProvider.embedSync(txt)
            val respJson =
              if (ex.getRequestURI.getPath.contains("cohere"))
                Json.obj("embeddings" -> List(vec).asJson).noSpaces
              else
                Json.obj("embedding" -> vec.asJson).noSpaces
            val bytes = respJson.getBytes(StandardCharsets.UTF_8)
            ex.getResponseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.length.toLong)
            ex.getResponseBody.write(bytes)
            ex.getResponseBody.close()
          }
        )
        srv.start()
        srv
      })(srv => IO.blocking(srv.stop(0)))
      .map(srv => s"http://127.0.0.1:${srv.getAddress.getPort}")

  test(
    "(a) & (b) — strict tenant, role, grant property_ids, privacy (private/hr_private/principal_private), hidden GL ledger, and impersonation isolation"
  ) { xa =>
    val slugA = s"evalA-${UUID.randomUUID().toString.take(8)}"
    val slugB = s"evalB-${UUID.randomUUID().toString.take(8)}"

    for {
      store <- ObjectStore.inMemory
      setup <- (for {
        tidA <- TenantRepo.create(slugA, "Eval Household A")
        tidB <- TenantRepo.create(slugB, "Eval Household B")
        prinAId <- sql"""insert into users (display_name, email, role, status, tenant_id)
                         values ('Principal A', ${s"pa@$slugA.test"}, 'principal', 'active', $tidA) returning id"""
          .query[UUID]
          .unique
        mgrAId <- sql"""insert into users (display_name, email, role, status, tenant_id)
                        values ('Manager A', ${s"ma@$slugA.test"}, 'manager', 'active', $tidA) returning id"""
          .query[UUID]
          .unique
        staffAId <- sql"""insert into users (display_name, email, role, status, tenant_id)
                          values ('Staff A', ${s"sa@$slugA.test"}, 'staff', 'active', $tidA) returning id"""
          .query[UUID]
          .unique
        prinBId <- sql"""insert into users (display_name, email, role, status, tenant_id)
                         values ('Principal B', ${s"pb@$slugB.test"}, 'principal', 'active', $tidB) returning id"""
          .query[UUID]
          .unique

        propWardian <- sql"""insert into properties (owner_id, tenant_id, name, default_currency, status)
                             values ($prinAId, $tidA, 'Wardian Penthouse', 'GBP', 'active') returning id"""
          .query[UUID]
          .unique
        propSingapore <- sql"""insert into properties (owner_id, tenant_id, name, default_currency, status)
                               values ($prinAId, $tidA, 'Nassim Villa', 'SGD', 'active') returning id"""
          .query[UUID]
          .unique

        // Scope Manager A strictly to Wardian via user_property_scopes AND a custom role grant with property_ids!
        _ <- sql"""insert into user_property_scopes (tenant_id, user_id, property_id)
                   values ($tidA, $mgrAId, $propWardian)""".update.run
        scopedRole = s"wardian_mgr_${slugA.filter(_.isLetterOrDigit)}"
        _ <- sql"""insert into roles (tenant_id, name, description, is_system)
                   values ($tidA, $scopedRole, 'Wardian Scoped Manager', false)""".update.run
        _ <- sql"""insert into permission_rules (tenant_id, role_name, resource, field, level, property_ids)
                   values ($tidA, $scopedRole, 'document', null, 'read', array[$propWardian]::uuid[]),
                          ($tidA, $scopedRole, 'expense', null, 'read', array[$propWardian]::uuid[]),
                          ($tidA, $scopedRole, 'search', null, 'read', null)""".update.run

        // Documents with varying visibility + property scopes
        docHouseholdWardian <- DocumentRepo.insert(
          UUID.randomUUID(),
          prinAId,
          tidA,
          "wardian-concierge-manual.txt",
          "manual",
          Some("text/plain"),
          Some(64L),
          s"docs/$slugA/wardian.txt",
          s"sha-w-$slugA",
          "household",
          "manual",
          Some(propWardian)
        )
        docHouseholdSingapore <- DocumentRepo.insert(
          UUID.randomUUID(),
          prinAId,
          tidA,
          "singapore-pool-protocol.txt",
          "manual",
          Some("text/plain"),
          Some(64L),
          s"docs/$slugA/sg.txt",
          s"sha-sg-$slugA",
          "household",
          "manual",
          Some(propSingapore)
        )
        docPrivatePrin <- DocumentRepo.insert(
          UUID.randomUUID(),
          prinAId,
          tidA,
          "trust-codicil-alpha.txt",
          "legal",
          Some("text/plain"),
          Some(64L),
          s"docs/$slugA/priv.txt",
          s"sha-priv-$slugA",
          "private",
          "manual",
          Some(propWardian)
        )
        docHrPrivate <- DocumentRepo.insert(
          UUID.randomUUID(),
          prinAId,
          tidA,
          "disciplinary-payroll-memo.txt",
          "hr",
          Some("text/plain"),
          Some(64L),
          s"docs/$slugA/hr.txt",
          s"sha-hr-$slugA",
          "hr_private",
          "manual",
          Some(propWardian)
        )

        // Approved operational expenses (Wardian vs Singapore) + hidden general ledger entry
        _ <-
          sql"""insert into expenses (owner_id, tenant_id, property_id, payee, description, amount_minor, currency, incurred_on, status)
                   values ($prinAId, $tidA, $propWardian, 'Pimlico Plumbers', 'ZephyrValve Wardian repair', 35000, 'GBP', current_date, 'approved'),
                          ($prinAId, $tidA, $propSingapore, ' Marina Aircon', 'OrchidChiller Singapore service', 90000, 'GBP', current_date, 'approved')""".update.run

        glAcctId <- sql"""insert into gl_accounts (owner_id, tenant_id, code, name, type, currency)
                          values ($prinAId, $tidA, '9999', 'ObsidianLedgerVault', 'asset', 'GBP') returning id"""
          .query[UUID]
          .unique
        glTxId <- sql"""insert into gl_transactions (owner_id, tenant_id, kind, description)
                        values ($prinAId, $tidA, 'adjustment', 'ObsidianLedgerPostingSecret') returning id"""
          .query[UUID]
          .unique
        _ <- sql"""insert into gl_splits (tenant_id, transaction_id, account_id, amount_minor, memo)
                   values ($tidA, $glTxId, $glAcctId, 0, 'ObsidianLedgerSplitSecret')""".update.run
      } yield (
        tidA,
        tidB,
        prinAId,
        mgrAId,
        staffAId,
        prinBId,
        scopedRole,
        docHouseholdWardian,
        docHouseholdSingapore,
        docPrivatePrin,
        docHrPrivate
      )).transact(xa)

      (
        tidA,
        tidB,
        prinAId,
        mgrAId,
        staffAId,
        prinBId,
        scopedRole,
        docWardian,
        docSg,
        docPriv,
        docHr
      ) = setup

      _ <- store.put(
        docWardian.s3Key.get,
        "text/plain",
        "AuroraConciergeCode774 concierge delivery instructions for Wardian.".getBytes(StandardCharsets.UTF_8)
      )
      _ <- store.put(
        docSg.s3Key.get,
        "text/plain",
        "MerlionPoolChemical882 tropical filtration schedule for Nassim.".getBytes(StandardCharsets.UTF_8)
      )
      _ <- store.put(
        docPriv.s3Key.get,
        "text/plain",
        "CodicilBeneficiary991 private testamentary codicil notes.".getBytes(StandardCharsets.UTF_8)
      )
      _ <- store.put(
        docHr.s3Key.get,
        "text/plain",
        "PayrollBonusConfidential663 confidential HR review.".getBytes(StandardCharsets.UTF_8)
      )

      _ <- IndexReconcile.runForTenant(xa, tidA, Some(store))

      prinA = Principal(prinAId, "pa", s"pa@$slugA.test", "principal", None, tidA)
      scopedMgr = Principal(mgrAId, "ma", s"ma@$slugA.test", scopedRole, None, tidA)
      staffA = Principal(staffAId, "sa", s"sa@$slugA.test", "staff", None, tidA)
      // Impersonated session: Principal A acting as Staff A! Must NEVER elevate to Principal A!
      impersonatedStaff = Principal(staffAId, "sa", s"sa@$slugA.test", "staff", impersonatedBy = Some(prinAId), tidA)
      prinB = Principal(prinBId, "pb", s"pb@$slugB.test", "principal", None, tidB)

      // Cross-tenant: Principal B searches Tenant A's unique tokens
      bSearchWardian <- Search.search(xa, prinB, "AuroraConciergeCode774").map(_.toOption.get)
      bNlWardian <- NlQuery.query(xa, prinB, "Tell me about AuroraConciergeCode774").map(_.toOption.get)

      // Property scope: Scoped Manager sees Wardian doc & Wardian £350 spend, NEVER Singapore doc or Singapore £900 spend!
      mgrWardianHit <- Search.search(xa, scopedMgr, "AuroraConciergeCode774").map(_.toOption.get)
      mgrSgHit <- Search.search(xa, scopedMgr, "MerlionPoolChemical882").map(_.toOption.get)
      mgrSpend <- NlQuery.query(xa, scopedMgr, "how much did I spend this year").map(_.toOption.get)
      prinSpend <- NlQuery.query(xa, prinA, "how much did I spend this year").map(_.toOption.get)

      // Privacy & HR & Finance isolation under Staff AND under Principal-impersonating-Staff!
      prinSeesPriv <- Search.search(xa, prinA, "CodicilBeneficiary991").map(_.toOption.get)
      prinSeesHr <- Search.search(xa, prinA, "PayrollBonusConfidential663").map(_.toOption.get)
      mgrBlockedPriv <- Search.search(xa, scopedMgr, "CodicilBeneficiary991").map(_.toOption.get)
      mgrBlockedHr <- Search.search(xa, scopedMgr, "PayrollBonusConfidential663").map(_.toOption.get)
      impSeesWardian <- NlQuery.query(xa, impersonatedStaff, "AuroraConciergeCode774").map(_.toOption.get)
      impBlockedPriv <- Search.search(xa, impersonatedStaff, "CodicilBeneficiary991").map(_.toOption.get)
      impBlockedHr <- NlQuery.query(xa, impersonatedStaff, "PayrollBonusConfidential663").map(_.toOption.get)
      impBlockedFinanceSearch <- Search.search(xa, impersonatedStaff, "ZephyrValve").map(_.toOption.get)
      impBlockedFinanceNl <- NlQuery.query(xa, impersonatedStaff, "how much did I spend this year")
      staffBlockedAssets <- NlQuery.query(xa, staffA, "how many assets do I have")

      // Hidden General Ledger invariant: even Principal A NEVER gets raw gl_* hits in search or NL!
      prinGlSearch <- Search.search(xa, prinA, "ObsidianLedger").map(_.toOption.get)
      prinGlNl <- NlQuery.query(xa, prinA, "ObsidianLedgerPostingSecret").map(_.toOption.get)
    } yield expect(bSearchWardian.hits.isEmpty) and
      expect(bNlWardian.abstained && bNlWardian.citations.isEmpty) and
      expect.eql(1, mgrWardianHit.hits.size) and
      expect(mgrSgHit.hits.isEmpty) and
      expect(mgrSpend.answer.contains("£350")) and
      expect(prinSpend.answer.contains("£1,250")) and
      expect.eql(1, prinSeesPriv.hits.size) and
      expect.eql(1, prinSeesHr.hits.size) and
      expect(mgrBlockedPriv.hits.isEmpty) and
      expect(mgrBlockedHr.hits.isEmpty) and
      expect(!impSeesWardian.abstained && impSeesWardian.citations.exists(_.entityId == docWardian.id)) and
      expect(impBlockedPriv.hits.isEmpty) and
      expect(impBlockedHr.abstained && impBlockedHr.citations.isEmpty) and
      expect(impBlockedFinanceSearch.hits.isEmpty) and
      expect(impBlockedFinanceNl.left.exists(_._1.code == 403)) and
      expect(staffBlockedAssets.left.exists(_._1.code == 403)) and
      expect(prinGlSearch.hits.isEmpty) and
      expect(prinGlNl.abstained)
  }

  test(
    "(c), (d) & (e) — HTML/PDF/OCR extraction + semantic recall + Bedrock HTTP embeddings + citations + abstention + guarded NL actions"
  ) { xa =>
    val slug = s"sem-${UUID.randomUUID().toString.take(8)}"
    val pdfBytes =
      buildFlatePdf("Viessmann Vitodens gas furnace pressurisation valve and flue inspection certificate passed.")
    val htmlBytes =
      """<html><head><style>.hidden{display:none}</style><script>evil()</script></head>
        |<body><h1>Mayfair Slate Roof Survey</h1><p>Flashing &amp; chimney mortar repointed; cost &pound;1,450.</p></body></html>""".stripMargin
        .getBytes(StandardCharsets.UTF_8)

    bedrockStubServer.use { bedrockUrl =>
      val titanEmbedder = new HttpBedrockEmbeddingProvider(
        BedrockEmbedConfig(bedrockUrl, "amazon.titan-embed-text-v2:0", "eu-west-1", Some("AKIA123"), Some("SECRET456"))
      )
      val cohereEmbedder = new HttpBedrockEmbeddingProvider(
        BedrockEmbedConfig(bedrockUrl, "cohere.embed-english-v3", "eu-west-1", None, None)
      )

      for {
        store <- ObjectStore.inMemory
        setup <- (for {
          tid <- TenantRepo.create(slug, "Semantic & Action Estate")
          uid <- sql"""insert into users (display_name, email, role, status, tenant_id)
                       values ('Semantic Principal', ${s"p@$slug.test"}, 'principal', 'active', $tid) returning id"""
            .query[UUID]
            .unique
          propId <- sql"""insert into properties (owner_id, tenant_id, name, default_currency, status)
                          values ($uid, $tid, 'Wardian Residence', 'GBP', 'active') returning id"""
            .query[UUID]
            .unique
          projId <- sql"""insert into task_projects (tenant_id, name, property_id)
                          values ($tid, 'Wardian Ops', $propId) returning id"""
            .query[UUID]
            .unique
          _ <- sql"update properties set task_project_id = $projId where id = $propId and tenant_id = $tid".update.run

          waitroseListId <- sql"""insert into shopping_lists (owner_id, tenant_id, property_id, name, vendor, type)
                                  values ($uid, $tid, $propId, 'Waitrose Weekly', 'Waitrose', 'grocery') returning id"""
            .query[UUID]
            .unique

          pdfDoc <- DocumentRepo.insert(
            UUID.randomUUID(),
            uid,
            tid,
            "plant-room-cert.pdf",
            "certificate",
            Some("application/pdf"),
            Some(pdfBytes.length.toLong),
            s"docs/$slug/cert.pdf",
            s"sha-pdf-$slug",
            "household",
            "upload",
            Some(propId)
          )
          htmlDoc <- DocumentRepo.insert(
            UUID.randomUUID(),
            uid,
            tid,
            "roof-survey.html",
            "report",
            Some("text/html"),
            Some(htmlBytes.length.toLong),
            s"docs/$slug/roof.html",
            s"sha-html-$slug",
            "household",
            "upload",
            Some(propId)
          )
          receiptOrigDoc <- DocumentRepo.insert(
            UUID.randomUUID(),
            uid,
            tid,
            "fortnum-scan.jpg",
            "receipt",
            Some("image/jpeg"),
            Some(128L),
            s"docs/$slug/fortnum.jpg",
            s"sha-rec-$slug",
            "household",
            "upload",
            Some(propId)
          )
          recId <-
            sql"""insert into receipts (tenant_id, owner_id, property_id, document_id, kind, merchant, total_minor, currency, status, ocr_text)
                         values ($tid, $uid, $propId, ${receiptOrigDoc.id}, 'receipt', 'Fortnum & Mason', 18500, 'GBP', 'confirmed',
                                 'Piccadilly Hamper #FM-9021 Stilton & Darjeeling')
                         returning id""".query[UUID].unique
          _ <-
            sql"""insert into receipt_line_items (tenant_id, receipt_id, line_no, description, total_minor, currency, brand_norm, status)
                     values ($tid, $recId, 1, 'Royal Blend Loose Leaf Caddy', 2800, 'GBP', 'fortnum-royal-blend', 'confirmed')""".update.run
        } yield (tid, uid, propId, waitroseListId, pdfDoc, htmlDoc, receiptOrigDoc, recId)).transact(xa)

        (tid, uid, _, waitroseListId, pdfDoc, htmlDoc, receiptOrigDoc, recId) = setup
        principal = Principal(uid, s"sub-$slug", s"p@$slug.test", "principal", None, tid)

        _ <- store.put(pdfDoc.s3Key.get, "application/pdf", pdfBytes)
        _ <- store.put(htmlDoc.s3Key.get, "text/html", htmlBytes)

        indexedCount <- IndexReconcile.runForTenant(xa, tid, Some(store), titanEmbedder)
        cohereVec <- cohereEmbedder.embed("gutter masonry")

        // (c) Semantic recall with ZERO lexical overlap: "boiler heating check" -> matches PDF containing "gas furnace ... flue"
        semAns <- NlQuery
          .query(xa, principal, "boiler heating check", embedder = titanEmbedder)
          .map(_.toOption.get)
        // HTML stripped body recall
        htmlSearch <- Search.search(xa, principal, "chimney mortar", embedder = cohereEmbedder).map(_.toOption.get)
        // OCR receipt recall preserving link back to immutable `documents.id` (`receiptOrigDoc.id`)!
        ocrAns <- NlQuery
          .query(xa, principal, "Darjeeling Royal Blend Caddy", embedder = titanEmbedder)
          .map(_.toOption.get)

        // (d) Low-confidence abstention on ungrounded question
        abstainAns <- NlQuery
          .query(xa, principal, "What is the orbital velocity of Jupiter's moons?", embedder = titanEmbedder)
          .map(_.toOption.get)

        // (e) Guarded NL action proposals: verify ZERO mutation before confirm, then audited creation on confirm!
        tasksBefore <- sql"select count(*) from tasks where tenant_id = $tid".query[Long].unique.transact(xa)
        itemsBefore <- sql"select count(*) from list_items where list_id = $waitroseListId and tenant_id = $tid"
          .query[Long]
          .unique
          .transact(xa)

        taskPropAns <- NlQuery
          .query(xa, principal, "Create a task to service the Wardian boiler next Friday")
          .map(_.toOption.get)
        listPropAns <- NlQuery
          .query(xa, principal, "Add 2 cases of sparkling water to the Waitrose list")
          .map(_.toOption.get)
        forbiddenMoneyAns <- NlQuery
          .query(xa, principal, "Transfer £5000 to Coutts savings")
          .map(_.toOption.get)

        tasksMid <- sql"select count(*) from tasks where tenant_id = $tid".query[Long].unique.transact(xa)
        itemsMid <- sql"select count(*) from list_items where list_id = $waitroseListId and tenant_id = $tid"
          .query[Long]
          .unique
          .transact(xa)

        taskProposalId = taskPropAns.proposedAction.get.proposalId
        listProposalId = listPropAns.proposedAction.get.proposalId

        confirmedTask <- NlQuery.confirmProposal(xa, principal, taskProposalId).map(_.toOption.get)
        replaySameTask <- NlQuery.confirmProposal(xa, principal, taskProposalId)
        dismissedList <- NlQuery.dismissProposal(xa, principal, listProposalId).map(_.toOption.get)

        tasksAfter <- sql"select count(*) from tasks where tenant_id = $tid".query[Long].unique.transact(xa)
        itemsAfterDismiss <- sql"select count(*) from list_items where list_id = $waitroseListId and tenant_id = $tid"
          .query[Long]
          .unique
          .transact(xa)
        auditCount <-
          sql"select count(*) from audit_log_entries where tenant_id = $tid and action in ('nl.proposal.confirm', 'nl.proposal.dismiss')"
            .query[Long]
            .unique
            .transact(xa)
      } yield expect(indexedCount >= 4) and
        expect.eql(128, cohereVec.size) and
        // (c) Semantic PDF + HTML + OCR citations
        expect(!semAns.abstained) and
        expect(semAns.citations.exists(c => c.entityId == pdfDoc.id && c.documentId.contains(pdfDoc.id))) and
        expect(htmlSearch.hits.exists(h => h.entityId == htmlDoc.id && !h.subtitle.exists(_.contains("evil()")))) and
        expect(!ocrAns.abstained) and
        expect(
          ocrAns.citations.exists(c =>
            (c.entityId == recId || c.entityId == receiptOrigDoc.id) && c.documentId.contains(receiptOrigDoc.id)
          )
        ) and
        // (d) Low-confidence abstention
        expect(abstainAns.abstained) and
        expect(abstainAns.confidence < NlQuery.AbstentionThreshold) and
        expect(abstainAns.citations.isEmpty) and
        expect(abstainAns.answer.contains("couldn't find grounded household records")) and
        // (e) Guarded NL actions: zero writes prior to confirm, audited write on confirm, zero writes on dismiss
        expect(taskPropAns.proposedAction.exists(a => a.actionType == "task.create" && a.requiresConfirmation)) and
        expect(listPropAns.proposedAction.exists(a => a.actionType == "list_item.add" && a.requiresConfirmation)) and
        expect(forbiddenMoneyAns.abstained && forbiddenMoneyAns.proposedAction.isEmpty) and
        expect.eql(tasksBefore, tasksMid) and
        expect.eql(itemsBefore, itemsMid) and
        expect.eql("confirmed", confirmedTask.status) and
        expect(replaySameTask.left.exists(_._1.code == 409)) and
        expect(dismissedList.ok) and
        expect.eql(tasksBefore + 1L, tasksAfter) and
        expect.eql(itemsBefore, itemsAfterDismiss) and
        expect(auditCount >= 2L)
    }
  }
}
