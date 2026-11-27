package com.kanzen.drive

import cats.effect.IO
import com.kanzen.api.{Documents, Drive}
import com.kanzen.auth.Principal
import com.kanzen.db.TestDb
import com.kanzen.s3.ObjectStore
import com.kanzen.workspace.{StubWorkspaceAuth, WorkspaceAuth, WorkspaceRepo}
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import weaver.IOSuite

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.{Base64, UUID}
import java.util.concurrent.atomic.AtomicInteger

/** Issue #27 — Google Drive browse, immutable import provenance, idempotent versioned export, tenant/RBAC/visibility
  * enforcement, and `401`/`403`/`404`/`429` upstream error & retry handling.
  */
object DriveApiIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private val principalId = UUID.fromString("10000000-0000-0000-0000-000000000001")
  private val managerId = UUID.fromString("10000000-0000-0000-0000-000000000002")
  private val staffId = UUID.fromString("10000000-0000-0000-0000-000000000003")

  private def withHttpServer[A](handler: HttpExchange => Unit)(use: String => IO[A]): IO[A] =
    IO.blocking {
      val srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      srv.createContext("/", (ex: HttpExchange) => handler(ex))
      srv.start()
      srv
    }.bracket(srv => use(s"http://127.0.0.1:${srv.getAddress.getPort}"))(srv => IO.blocking(srv.stop(0)))

  private def respond(
      ex: HttpExchange,
      status: Int,
      body: Array[Byte],
      ct: String = "application/json",
      retryAfter: Option[Int] = None
  ): Unit = {
    ex.getResponseHeaders.set("Content-Type", ct)
    retryAfter.foreach(s => ex.getResponseHeaders.set("Retry-After", s.toString))
    ex.sendResponseHeaders(status, body.length.toLong)
    val os = ex.getResponseBody
    os.write(body)
    os.close()
  }

  test(
    "minimized scopes, immutable S3 import with provenance deduplication, idempotent v1/v2 export, and 403/404/429 failure recovery"
  ) { xa =>
    val requestedScopes = scala.collection.mutable.ListBuffer.empty[String]
    val uploadCalls = new AtomicInteger(0)
    @volatile var exportMode: String = "ok" // "ok" | "429" | "403" | "404"

    val recordingAuth = new WorkspaceAuth {
      private val under = new StubWorkspaceAuth(xa)
      def tokenFor(tenantId: UUID, userEmail: String, scopes: List[String]): IO[String] =
        IO(requestedScopes.synchronized(requestedScopes ++= scopes)) *> under.tokenFor(tenantId, userEmail, scopes)
    }

    withHttpServer { ex =>
      val method = ex.getRequestMethod
      val path = ex.getRequestURI.getPath
      val query = Option(ex.getRequestURI.getRawQuery).getOrElse("")

      if (method == "GET" && path == "/drive/v3/files") {
        val json =
          """{
              |  "files":[
              |    {
              |      "id":"df-100",
              |      "name":"Mayfair Title Register.pdf",
              |      "mimeType":"application/pdf",
              |      "size":"42",
              |      "headRevisionId":"rev-77",
              |      "webViewLink":"https://drive.google.com/file/d/df-100/view",
              |      "modifiedTime":"2026-06-10T09:00:00Z"
              |    }
              |  ]
              |}""".stripMargin
        respond(ex, 200, json.getBytes(StandardCharsets.UTF_8))
      } else if (method == "GET" && path == "/drive/v3/files/df-100" && query.contains("alt=media")) {
        respond(
          ex,
          200,
          "%PDF-1.4\n% Mayfair Title Register\n%%EOF".getBytes(StandardCharsets.UTF_8),
          "application/pdf"
        )
      } else if (method == "GET" && path == "/drive/v3/files/df-100") {
        val json =
          """{
              |  "id":"df-100",
              |  "name":"Mayfair Title Register.pdf",
              |  "mimeType":"application/pdf",
              |  "size":"39",
              |  "headRevisionId":"rev-77",
              |  "webViewLink":"https://drive.google.com/file/d/df-100/view"
              |}""".stripMargin
        respond(ex, 200, json.getBytes(StandardCharsets.UTF_8))
      } else if (method == "POST" && path == "/upload/drive/v3/files") {
        exportMode match {
          case "429" =>
            respond(
              ex,
              429,
              """{"error":{"message":"User Rate Limit Exceeded"}}""".getBytes(StandardCharsets.UTF_8),
              retryAfter = Some(30)
            )
          case "403" =>
            respond(
              ex,
              403,
              """{"error":{"message":"The user has not granted the app write access"}}""".getBytes(
                StandardCharsets.UTF_8
              )
            )
          case "404" =>
            respond(
              ex,
              404,
              """{"error":{"message":"File not found: missing-folder"}}""".getBytes(StandardCharsets.UTF_8)
            )
          case _ =>
            val n = uploadCalls.incrementAndGet()
            val reqStr = new String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
            val nameRx = """"name"\s*:\s*"([^"]+)"""".r
            val uploadedName = nameRx.findFirstMatchIn(reqStr).map(_.group(1)).getOrElse("exported.pdf")
            respond(
              ex,
              200,
              s"""{"id":"gexp-$n","name":"$uploadedName","webViewLink":"https://drive.google.com/file/d/gexp-$n/view"}"""
                .getBytes(StandardCharsets.UTF_8)
            )
        }
      } else {
        respond(ex, 404, """{"error":{"message":"not found"}}""".getBytes(StandardCharsets.UTF_8))
      }
    } { baseUrl =>
      for {
        store <- ObjectStore.inMemory
        tid <- sql"insert into tenants (slug, name) values (${"drv-" + UUID.randomUUID()}, 'Drive Estate') returning id"
          .query[UUID]
          .unique
          .transact(xa)
        otherTid <- sql"insert into tenants (slug, name) values (${"drv-other-" + UUID.randomUUID()}, 'Other Estate') returning id"
          .query[UUID]
          .unique
          .transact(xa)
        _ <- WorkspaceRepo
          .connect(tid, "estate.test", "sa@estate.test", s"dev:$tid", List("drive"), principalId)
          .transact(xa)
        _ <- WorkspaceRepo
          .connect(otherTid, "other.test", "sa@other.test", s"dev:$otherTid", List("drive"), principalId)
          .transact(xa)

        principal = Principal(principalId, "p", "principal@estate.test", "principal", None, tid)
        manager = Principal(managerId, "m", "manager@estate.test", "manager", None, tid)
        staff = Principal(staffId, "s", "staff@estate.test", "staff", None, tid)
        outsider = Principal(principalId, "o", "outsider@other.test", "principal", None, otherTid)

        driveClient = new HttpDriveClient(recordingAuth, apiBaseUrl = baseUrl)

        // 1. Browse files uses strictly drive.readonly
        listed <- Drive.listFiles(xa, driveClient, principal, Some("Mayfair")).map(_.toOption.get)

        // 2. Import stores immutable original in S3 + records full provenance; second import deduplicates!
        imp1 <- Drive
          .importFile(xa, store, driveClient, principal, Drive.ImportDriveReq("df-100", Some("legal")))
          .map(_.toOption.get)
        imp2 <- Drive
          .importFile(xa, store, driveClient, principal, Drive.ImportDriveReq("df-100", Some("legal")))
          .map(_.toOption.get)

        // 3. Principal-private upload cannot be exported by Manager or cross-tenant Outsider!
        privDoc <- Documents
          .upload(
            store,
            xa,
            principal,
            Documents.UploadReq(
              "Trust Deed.pdf",
              "legal",
              "application/pdf",
              Base64.getEncoder.encodeToString("%PDF-1.4\n% Trust\n%%EOF".getBytes(StandardCharsets.UTF_8)),
              Some("principal_private"),
              Some("manual"),
              None
            )
          )
          .map(_.toOption.get.document)
        mgrDeniedPriv <- Drive.exportDocument(
          xa,
          store,
          driveClient,
          manager,
          Drive.ExportDriveReq(privDoc.id, "folder-1")
        )
        outsiderDenied <- Drive.exportDocument(
          xa,
          store,
          driveClient,
          outsider,
          Drive.ExportDriveReq(imp1.document.id, "folder-1")
        )
        staffDeniedImport <- Drive.importFile(xa, store, driveClient, staff, Drive.ImportDriveReq("df-100"))

        // 4. Rate limit (429), revocation (403), missing folder (404) fail visibly and record retry metadata
        _ <- IO { exportMode = "429" }
        rateLimited <- Drive.exportDocument(
          xa,
          store,
          driveClient,
          principal,
          Drive.ExportDriveReq(imp1.document.id, "folder-mayfair")
        )
        _ <- IO { exportMode = "403" }
        revoked <- Drive.exportDocument(
          xa,
          store,
          driveClient,
          principal,
          Drive.ExportDriveReq(imp1.document.id, "folder-revoked")
        )
        _ <- IO { exportMode = "404" }
        missingDest <- Drive.exportDocument(
          xa,
          store,
          driveClient,
          principal,
          Drive.ExportDriveReq(imp1.document.id, "missing-folder")
        )

        // 5. Retry after 429 succeeds cleanly on v1; repeat export is idempotent; forceNewVersion creates (v2)!
        _ <- IO { exportMode = "ok" }
        expV1 <- Drive
          .exportDocument(xa, store, driveClient, principal, Drive.ExportDriveReq(imp1.document.id, "folder-mayfair"))
          .map(_.toOption.get)
        expV1Dup <- Drive
          .exportDocument(xa, store, driveClient, principal, Drive.ExportDriveReq(imp1.document.id, "folder-mayfair"))
          .map(_.toOption.get)
        expV2 <- Drive
          .exportDocument(
            xa,
            store,
            driveClient,
            principal,
            Drive.ExportDriveReq(imp1.document.id, "folder-mayfair", Some(true))
          )
          .map(_.toOption.get)
      } yield {
        val scopesUsed = requestedScopes.toSet
        expect(listed.files.exists(_.id == "df-100")) and
          expect(scopesUsed == Set(DriveScopes.Readonly, DriveScopes.PerFileExport)) and
          expect(!scopesUsed.contains("https://www.googleapis.com/auth/drive")) and
          expect(!imp1.deduped && imp2.deduped && imp1.document.id == imp2.document.id) and
          expect(
            imp1.provenance.driveRevision == "rev-77" && imp1.provenance.sourceAccount == "principal@estate.test"
          ) and
          expect(mgrDeniedPriv.left.exists(_._1.code == 404)) and
          expect(outsiderDenied.left.exists(_._1.code == 404)) and
          expect(staffDeniedImport.left.exists(_._1.code == 403)) and
          expect(rateLimited.left.exists(e => e._1.code == 429 && e._2.detail.contains("30s"))) and
          expect(revoked.left.exists(_._1.code == 403)) and
          expect(missingDest.left.exists(_._1.code == 404)) and
          expect(
            !expV1.deduped && expV1.exportRecord.versionNo == 1 && expV1.exportRecord.exportName == "Mayfair Title Register.pdf"
          ) and
          expect(expV1Dup.deduped && uploadCalls.get() == 2) and
          expect(
            !expV2.deduped && expV2.exportRecord.versionNo == 2 && expV2.exportRecord.exportName == "Mayfair Title Register (v2).pdf"
          )
      }
    }
  }
}
