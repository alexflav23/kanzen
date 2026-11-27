package com.kanzen.drive

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.workspace.{PermanentIntegrationError, RetryableIntegrationError, WorkspaceAuth}
import io.circe.{Json, parser}
import io.circe.syntax._

import java.net.{URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import scala.util.Try

/** Issue #27 — Minimized Google Drive OAuth2 scopes (`F44` / `F32`):
  *   - `Readonly`: `https://www.googleapis.com/auth/drive.readonly` — strictly read-only metadata browse and file
  *     import; cannot modify or delete Drive files.
  *   - `PerFileExport`: `https://www.googleapis.com/auth/drive.file` — strictly scoped to files created/exported by
  *     Kanzen; never requests full `https://www.googleapis.com/auth/drive` write access over a user's entire Drive.
  */
object DriveScopes {
  val Readonly: String = "https://www.googleapis.com/auth/drive.readonly"
  val PerFileExport: String = "https://www.googleapis.com/auth/drive.file"
}

final case class DriveFileSummary(
    id: String,
    name: String,
    mimeType: String,
    sizeBytes: Option[Long],
    headRevisionId: String,
    webViewLink: String,
    modifiedTime: Option[String]
)

final case class DriveDownloadedFile(
    meta: DriveFileSummary,
    bytes: Array[Byte],
    resolvedContentType: String,
    resolvedFilename: String
)

final case class DriveExportOutcome(
    driveFileId: String,
    webViewLink: String,
    exportName: String
)

trait DriveClient {
  def listFiles(tenantId: UUID, actorEmail: String, query: Option[String]): IO[List[DriveFileSummary]]
  def downloadFile(tenantId: UUID, actorEmail: String, fileId: String): IO[DriveDownloadedFile]
  def exportDocument(
      tenantId: UUID,
      actorEmail: String,
      destinationFolder: String,
      exportName: String,
      contentType: String,
      bytes: Array[Byte]
  ): IO[DriveExportOutcome]
}

/** Deterministic fixture-backed Drive client for local dev & contract tests. Still traverses [[WorkspaceAuth]] with the
  * exact minimized Drive scopes (`drive.readonly` / `drive.file`) so Workspace connection, token expiry, and revocation
  * checks are enforced identically to [[HttpDriveClient]].
  */
final class FixtureDriveClient(wsAuth: WorkspaceAuth) extends DriveClient {
  private val fixtures: List[(DriveFileSummary, String)] = List(
    (
      DriveFileSummary(
        id = "gdrive-wardian-deed-001",
        name = "Wardian Leasehold Deed 2026.pdf",
        mimeType = "application/pdf",
        sizeBytes = Some(48L),
        headRevisionId = "rev-2026-05-01",
        webViewLink = "https://drive.google.com/file/d/gdrive-wardian-deed-001/view",
        modifiedTime = Some("2026-05-01T10:30:00Z")
      ),
      "%PDF-1.4\n% Wardian Leasehold Deed Fixture v1\n%%EOF"
    ),
    (
      DriveFileSummary(
        id = "gdrive-patek-appraisal-002",
        name = "Patek Philippe Valuation Schedule.pdf",
        mimeType = "application/pdf",
        sizeBytes = Some(53L),
        headRevisionId = "rev-2026-05-12",
        webViewLink = "https://drive.google.com/file/d/gdrive-patek-appraisal-002/view",
        modifiedTime = Some("2026-05-12T14:15:00Z")
      ),
      "%PDF-1.4\n% Patek Philippe Valuation Schedule\n%%EOF"
    ),
    (
      DriveFileSummary(
        id = "gdrive-sg-insurance-003",
        name = "Singapore Sentosa Insurance Certificate.pdf",
        mimeType = "application/pdf",
        sizeBytes = Some(56L),
        headRevisionId = "rev-2026-05-18",
        webViewLink = "https://drive.google.com/file/d/gdrive-sg-insurance-003/view",
        modifiedTime = Some("2026-05-18T08:00:00Z")
      ),
      "%PDF-1.4\n% Singapore Sentosa Insurance Policy\n%%EOF"
    )
  )

  def listFiles(tenantId: UUID, actorEmail: String, query: Option[String]): IO[List[DriveFileSummary]] =
    wsAuth.tokenFor(tenantId, actorEmail, List(DriveScopes.Readonly)).map { _ =>
      val q = query.map(_.trim.toLowerCase).filter(_.nonEmpty)
      fixtures.map(_._1).filter(f => q.forall(term => f.name.toLowerCase.contains(term)))
    }

  def downloadFile(tenantId: UUID, actorEmail: String, fileId: String): IO[DriveDownloadedFile] =
    wsAuth.tokenFor(tenantId, actorEmail, List(DriveScopes.Readonly)).flatMap { _ =>
      fixtures.find(_._1.id == fileId) match {
        case None =>
          IO.raiseError(PermanentIntegrationError("google-drive", 404, s"Drive file '$fileId' not found"))
        case Some((meta, content)) =>
          IO.pure(
            DriveDownloadedFile(
              meta = meta,
              bytes = content.getBytes(StandardCharsets.UTF_8),
              resolvedContentType = meta.mimeType,
              resolvedFilename = meta.name
            )
          )
      }
    }

  def exportDocument(
      tenantId: UUID,
      actorEmail: String,
      destinationFolder: String,
      exportName: String,
      contentType: String,
      bytes: Array[Byte]
  ): IO[DriveExportOutcome] =
    wsAuth.tokenFor(tenantId, actorEmail, List(DriveScopes.PerFileExport)).flatMap { _ =>
      if (destinationFolder.trim.isEmpty || destinationFolder == "missing-folder")
        IO.raiseError(
          PermanentIntegrationError("google-drive", 404, s"Destination Drive folder '$destinationFolder' not found")
        )
      else {
        val deterministicId =
          s"gdrive-exp-${UUID.nameUUIDFromBytes(s"$tenantId:$destinationFolder:$exportName".getBytes(StandardCharsets.UTF_8)).toString.take(12)}"
        IO.pure(
          DriveExportOutcome(
            driveFileId = deterministicId,
            webViewLink = s"https://drive.google.com/file/d/$deterministicId/view",
            exportName = exportName
          )
        )
      }
    }
}

/** Issue #27 — Live Google Drive v3 HTTP adapter (`java.net.http.HttpClient`, configurable `apiBaseUrl`). Supports
  * binary downloads (`?alt=media`), Google Workspace native Doc/Sheet/Slide PDF exports, and multipart upload to a
  * chosen Drive folder, surfacing `401`/`403` revocation, `404` missing files/folders, and `429`/`5xx` rate limits with
  * `Retry-After` metadata.
  */
final class HttpDriveClient(
    wsAuth: WorkspaceAuth,
    apiBaseUrl: String = "https://www.googleapis.com",
    httpClient: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
) extends DriveClient {

  private val GoogleNativeExports: Map[String, (String, String)] = Map(
    "application/vnd.google-apps.document" -> ("application/pdf", ".pdf"),
    "application/vnd.google-apps.spreadsheet" -> ("text/csv", ".csv"),
    "application/vnd.google-apps.presentation" -> ("application/pdf", ".pdf")
  )

  def listFiles(tenantId: UUID, actorEmail: String, query: Option[String]): IO[List[DriveFileSummary]] =
    wsAuth.tokenFor(tenantId, actorEmail, List(DriveScopes.Readonly)).flatMap { token =>
      val driveQuery = query.map(_.trim).filter(_.nonEmpty) match {
        case Some(q) =>
          val escaped = q.replace("\\", "\\\\").replace("'", "\\'")
          s"trashed = false and mimeType != 'application/vnd.google-apps.folder' and name contains '$escaped'"
        case None =>
          "trashed = false and mimeType != 'application/vnd.google-apps.folder'"
      }
      val fields = "files(id,name,mimeType,size,headRevisionId,md5Checksum,webViewLink,modifiedTime)"
      val path =
        s"/drive/v3/files?pageSize=50&q=${URLEncoder.encode(driveQuery, "UTF-8")}&fields=${URLEncoder.encode(fields, "UTF-8")}"
      getJson(token, path).map { json =>
        json.hcursor
          .downField("files")
          .values
          .getOrElse(Iterable.empty)
          .toList
          .flatMap(parseFileSummary)
      }
    }

  def downloadFile(tenantId: UUID, actorEmail: String, fileId: String): IO[DriveDownloadedFile] =
    wsAuth.tokenFor(tenantId, actorEmail, List(DriveScopes.Readonly)).flatMap { token =>
      val encId = URLEncoder.encode(fileId, "UTF-8")
      val fields =
        URLEncoder.encode("id,name,mimeType,size,headRevisionId,md5Checksum,webViewLink,modifiedTime", "UTF-8")
      for {
        metaJson <- getJson(token, s"/drive/v3/files/$encId?fields=$fields")
        meta <- parseFileSummary(metaJson).liftTo[IO](
          PermanentIntegrationError("google-drive", 404, s"Drive file '$fileId' metadata incomplete")
        )
        downloaded <- GoogleNativeExports.get(meta.mimeType) match {
          case Some((exportMime, ext)) =>
            getBytes(token, s"/drive/v3/files/$encId/export?mimeType=${URLEncoder.encode(exportMime, "UTF-8")}").map {
              bytes =>
                val finalName = if (meta.name.toLowerCase.endsWith(ext)) meta.name else s"${meta.name}$ext"
                DriveDownloadedFile(meta, bytes, exportMime, finalName)
            }
          case None =>
            getBytes(token, s"/drive/v3/files/$encId?alt=media").map { bytes =>
              DriveDownloadedFile(meta, bytes, meta.mimeType, meta.name)
            }
        }
      } yield downloaded
    }

  def exportDocument(
      tenantId: UUID,
      actorEmail: String,
      destinationFolder: String,
      exportName: String,
      contentType: String,
      bytes: Array[Byte]
  ): IO[DriveExportOutcome] =
    wsAuth.tokenFor(tenantId, actorEmail, List(DriveScopes.PerFileExport)).flatMap { token =>
      val boundary = s"kanzen_drive_${UUID.randomUUID().toString.replace("-", "")}"
      val metadataJson = Json
        .obj(
          "name" -> exportName.asJson,
          "parents" -> List(destinationFolder).asJson
        )
        .noSpaces
      val preamble =
        s"--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadataJson\r\n" +
          s"--$boundary\r\nContent-Type: $contentType\r\n\r\n"
      val epilogue = s"\r\n--$boundary--\r\n"
      val preBytes = preamble.getBytes(StandardCharsets.UTF_8)
      val epiBytes = epilogue.getBytes(StandardCharsets.UTF_8)
      val body = new Array[Byte](preBytes.length + bytes.length + epiBytes.length)
      System.arraycopy(preBytes, 0, body, 0, preBytes.length)
      System.arraycopy(bytes, 0, body, preBytes.length, bytes.length)
      System.arraycopy(epiBytes, 0, body, preBytes.length + bytes.length, epiBytes.length)

      IO.blocking {
        val req = HttpRequest
          .newBuilder(
            URI.create(
              s"${apiBaseUrl.stripSuffix("/")}/upload/drive/v3/files?uploadType=multipart&fields=id,name,webViewLink"
            )
          )
          .timeout(Duration.ofSeconds(15))
          .header("Authorization", s"Bearer $token")
          .header("Content-Type", s"multipart/related; boundary=$boundary")
          .POST(HttpRequest.BodyPublishers.ofByteArray(body))
          .build()
        httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
      }.redeemWith(
        ex =>
          IO.raiseError(
            RetryableIntegrationError("google-drive", None, s"network error: ${ex.getClass.getSimpleName}")
          ),
        resp => {
          val code = resp.statusCode()
          val retryAfter = extractRetryAfter(resp)
          val parsed = parser.parse(resp.body()).getOrElse(Json.Null)
          if (code >= 200 && code < 300) {
            val c = parsed.hcursor
            val id = c.get[String]("id").getOrElse("")
            if (id.isEmpty)
              IO.raiseError(
                RetryableIntegrationError("google-drive", Some(code), "missing file id in Drive upload response")
              )
            else {
              val link = c
                .get[String]("webViewLink")
                .getOrElse(s"https://drive.google.com/file/d/$id/view")
              val name = c.get[String]("name").getOrElse(exportName)
              IO.pure(DriveExportOutcome(id, link, name))
            }
          } else raiseDriveError(code, parsed, retryAfter)
        }
      )
    }

  private def parseFileSummary(json: Json): Option[DriveFileSummary] = {
    val c = json.hcursor
    for {
      id <- c.get[String]("id").toOption.filter(_.nonEmpty)
      name <- c.get[String]("name").toOption.filter(_.nonEmpty)
      mime = c.get[String]("mimeType").getOrElse("application/octet-stream")
    } yield {
      val sizeOpt = c
        .get[Long]("size")
        .toOption
        .orElse(c.get[String]("size").toOption.flatMap(s => Try(s.toLong).toOption))
      val rev = c
        .get[String]("headRevisionId")
        .toOption
        .orElse(c.get[String]("md5Checksum").toOption)
        .orElse(c.get[String]("modifiedTime").toOption)
        .getOrElse("rev-1")
      val link = c.get[String]("webViewLink").getOrElse(s"https://drive.google.com/file/d/$id/view")
      val mod = c.get[String]("modifiedTime").toOption
      DriveFileSummary(id, name, mime, sizeOpt, rev, link, mod)
    }
  }

  private def getJson(token: String, pathAndQuery: String): IO[Json] =
    IO.blocking {
      val req = HttpRequest
        .newBuilder(URI.create(s"${apiBaseUrl.stripSuffix("/")}$pathAndQuery"))
        .timeout(Duration.ofSeconds(10))
        .header("Authorization", s"Bearer $token")
        .header("Accept", "application/json")
        .GET()
        .build()
      httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
    }.redeemWith(
      ex =>
        IO.raiseError(RetryableIntegrationError("google-drive", None, s"network error: ${ex.getClass.getSimpleName}")),
      resp => {
        val code = resp.statusCode()
        val retryAfter = extractRetryAfter(resp)
        val parsed = parser.parse(resp.body()).getOrElse(Json.Null)
        if (code >= 200 && code < 300) IO.pure(parsed)
        else raiseDriveError(code, parsed, retryAfter)
      }
    )

  private def getBytes(token: String, pathAndQuery: String): IO[Array[Byte]] =
    IO.blocking {
      val req = HttpRequest
        .newBuilder(URI.create(s"${apiBaseUrl.stripSuffix("/")}$pathAndQuery"))
        .timeout(Duration.ofSeconds(15))
        .header("Authorization", s"Bearer $token")
        .GET()
        .build()
      httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray())
    }.redeemWith(
      ex =>
        IO.raiseError(RetryableIntegrationError("google-drive", None, s"network error: ${ex.getClass.getSimpleName}")),
      resp => {
        val code = resp.statusCode()
        val retryAfter = extractRetryAfter(resp)
        if (code >= 200 && code < 300) IO.pure(resp.body())
        else {
          val errJson = parser.parse(new String(resp.body(), StandardCharsets.UTF_8)).getOrElse(Json.Null)
          raiseDriveError(code, errJson, retryAfter)
        }
      }
    )

  private def extractRetryAfter(resp: HttpResponse[_]): Option[Long] =
    if (resp.headers().firstValue("Retry-After").isPresent)
      Try(resp.headers().firstValue("Retry-After").get().trim.toLong).toOption
    else None

  private def raiseDriveError[A](code: Int, json: Json, retryAfter: Option[Long]): IO[A] = {
    val msg = json.hcursor.downField("error").get[String]("message").getOrElse(s"Drive HTTP $code")
    if (code == 429 || code >= 500)
      IO.raiseError(RetryableIntegrationError("google-drive", Some(code), msg, retryAfter))
    else
      IO.raiseError(PermanentIntegrationError("google-drive", code, msg))
  }
}
