package com.kanzen.backup

import io.circe.Json
import io.circe.syntax._

import java.security.MessageDigest

/** F30 / #6 — Self-descriptive archive manifest, SHA-256 section & S3-blob integrity verification, excluded-table
  * rationale, and schema evolution compatibility checks.
  */
object BackupService {
  val exportVersion = "2.0.0"
  val schemaVersion = "2026-11"

  def checksumBytes(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map("%02x".format(_)).mkString

  def checksum(s: String): String =
    checksumBytes(s.getBytes("UTF-8"))

  def manifest(counts: Map[String, Long]): Json = {
    val canonical = counts.toList.sortBy(_._1).map { case (k, v) => s"$k=$v" }.mkString(",")
    Json.obj(
      "export_version" -> exportVersion.asJson,
      "schema_version" -> schemaVersion.asJson,
      "object_counts" -> counts.asJson,
      "checksum_algorithm" -> "sha256".asJson,
      "counts_checksum" -> checksum(canonical).asJson
    )
  }

  /** A backup restores into an installation whose schema is the same or newer (lexical YYYY-MM). */
  def restoreCompatible(manifestSchema: String, currentSchema: String): Boolean =
    manifestSchema.nonEmpty && currentSchema >= manifestSchema

  /** Normalize JSON numbers (`0.90` vs `0.9` after IEEE-754 `JSON.parse` in browsers) and sort object keys so SHA-256
    * section checksums are invariant across PostgreSQL `row_to_json`, browser V8 `JSON.stringify`, and CLI tools.
    */
  def canonicalize(j: Json): String = {
    def norm(v: Json): Json =
      v.fold(
        jsonNull = Json.Null,
        jsonBoolean = Json.fromBoolean,
        jsonNumber = n =>
          n.toBigDecimal match {
            case Some(bd) =>
              val stripped = bd.bigDecimal.stripTrailingZeros()
              if (stripped.scale() <= 0) Json.fromBigInt(stripped.toBigIntegerExact)
              else Json.fromBigDecimal(BigDecimal(stripped))
            case None => Json.fromJsonNumber(n)
          },
        jsonString = Json.fromString,
        jsonArray = arr => Json.fromValues(arr.map(norm)),
        jsonObject = obj => Json.fromFields(obj.toIterable.toSeq.sortBy(_._1).map { case (k, vv) => k -> norm(vv) })
      )
    norm(j).noSpacesSortKeys
  }

  /** Per-section sha256 over canonical JSON (tamper detection on validate, browser-safe across numeric scales). */
  def sectionChecksums(sections: Map[String, Json]): Map[String, String] =
    sections.map { case (k, v) => k -> checksum(canonicalize(v)) }

  /** Full archive manifest including relational counts/checksums, S3 blob checksums, encryption flag, and explicit
    * excluded-table rationale (#6 AC1–AC3).
    */
  def archiveManifest(
      sections: Map[String, Json],
      blobChecksums: Map[String, String] = Map.empty,
      blobBytes: Long = 0L,
      encrypted: Boolean = false,
      excludedTables: Map[String, String] = BackupRepo.excludedTables
  ): Json = {
    val counts = sections.map { case (k, v) => k -> v.asArray.map(_.size.toLong).getOrElse(0L) }
    val sums = sectionChecksums(sections)
    Json.obj(
      "export_version" -> exportVersion.asJson,
      "schema_version" -> schemaVersion.asJson,
      "checksum_algorithm" -> "sha256".asJson,
      "encrypted" -> encrypted.asJson,
      "object_counts" -> counts.asJson,
      "section_checksums" -> sums.asJson,
      "blob_count" -> blobChecksums.size.toLong.asJson,
      "blob_bytes" -> blobBytes.asJson,
      "blob_checksums" -> blobChecksums.asJson,
      "excluded_tables" -> excludedTables.asJson
    )
  }

  /** Recompute section checksums, S3 blob checksums, and schema compatibility (#6 AC2/AC4/AC6). */
  def validate(
      sections: Map[String, Json],
      manifest: Json,
      currentSchema: String,
      actualBlobChecksums: Option[Map[String, String]] = None
  ): (Boolean, List[String]) = {
    val claimed = manifest.hcursor.get[Map[String, String]]("section_checksums").getOrElse(Map.empty)
    val actual = sectionChecksums(sections)
    val mismatches =
      if (claimed.isEmpty) List("manifest is missing section_checksums")
      else
        (claimed.keySet ++ actual.keySet).toList.sorted.collect {
          case k if claimed.get(k) != actual.get(k) => s"$k: checksum mismatch (archive tampered or incomplete)"
        }

    val claimedBlobs = manifest.hcursor.get[Map[String, String]]("blob_checksums").getOrElse(Map.empty)
    val blobErrors = actualBlobChecksums match {
      case None if claimedBlobs.isEmpty => Nil
      case None => List(s"archive is missing ${claimedBlobs.size} declared S3 blob payload(s)")
      case Some(actualBlobs) =>
        (claimedBlobs.keySet ++ actualBlobs.keySet).toList.sorted.collect {
          case k if claimedBlobs.get(k) != actualBlobs.get(k) =>
            s"blob '$k': sha256 mismatch (missing or corrupted object content)"
        }
    }

    val mSchema = manifest.hcursor.get[String]("schema_version").getOrElse("")
    val schemaNote =
      if (restoreCompatible(mSchema, currentSchema)) Nil
      else List(s"schema '$mSchema' not restorable into '$currentSchema'")

    val errors = mismatches ++ blobErrors ++ schemaNote
    (errors.isEmpty, errors)
  }
}
