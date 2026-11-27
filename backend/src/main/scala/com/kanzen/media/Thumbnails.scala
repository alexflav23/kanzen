package com.kanzen.media

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.docs.DocumentRepo
import com.kanzen.s3.ObjectStore
import doobie.implicits._
import doobie.util.transactor.Transactor
import net.coobird.thumbnailator.{Thumbnails => JThumbnails}

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.util.UUID
import javax.imageio.ImageIO

/** W9.4b-iii / Issue #28 — Deterministic image variant pipeline (`Thumbnailator`) & URL sizing helpers.
  *
  * Source originals (`documents.s3_key`) remain write-once immutable. Raster uploads (`jpeg`, `png`, `gif`, `webp`)
  * generate `small` (96px), `medium` (320px), and `large` (1080px) JPEG (`q=0.82`) variants stored alongside the
  * original under `documents/<tenantId>/<docId>/thumb-<tier>.jpg`. Non-images and `image/svg+xml` record `thumb_status
  * \= 'not_applicable'`. Corrupt raster inputs record `thumb_status = 'failed'` without failing the source upload.
  */
object Thumbnails {

  val SupportedRasterTypes: Set[String] = Set(
    "image/jpeg",
    "image/jpg",
    "image/png",
    "image/gif",
    "image/webp"
  )

  val ValidSizes: Set[String] = Set("small", "medium", "large", "original")

  val Tiers: List[(String, Int)] = List(
    "small" -> 96,
    "medium" -> 320,
    "large" -> 1080
  )

  val OutputQuality: Double = 0.82

  final case class VariantOutcome(
      thumbs: Map[String, String],
      status: String,
      error: Option[String],
      attemptsDelta: Int
  )

  def normalizeContentType(contentType: Option[String]): String =
    contentType
      .map(_.takeWhile(_ != ';').trim.toLowerCase)
      .getOrElse("")

  def isSupportedRaster(contentType: Option[String]): Boolean =
    SupportedRasterTypes.contains(normalizeContentType(contentType))

  def variantKey(tenantId: UUID, docId: UUID, tier: String): String =
    s"documents/$tenantId/$docId/thumb-$tier.jpg"

  /** Append or replace `size` (and optional `download=true`) query parameters on a capability URL. */
  def appendSizeParam(url: String, size: String, download: Boolean = false): String = {
    val (base, rawQuery) = url.indexOf('?') match {
      case -1 => (url, "")
      case idx => (url.substring(0, idx), url.substring(idx + 1))
    }
    val preserved = rawQuery
      .split("&")
      .filter(_.nonEmpty)
      .filterNot(p => p.startsWith("size=") || p.startsWith("download="))
      .toList
    val extra = List(Some(s"size=$size"), if (download) Some("download=true") else None).flatten
    val allParams = preserved ++ extra
    if (allParams.isEmpty) base else s"$base?${allParams.mkString("&")}"
  }

  /** Render JPEG (`q=0.82`) bytes for all 3 tiers (`small`, `medium`, `large`) from source raster bytes. */
  def renderVariants(bytes: Array[Byte]): IO[Map[String, Array[Byte]]] =
    IO.blocking {
      if (bytes == null || bytes.isEmpty) {
        throw new IllegalArgumentException("Empty image payload")
      }
      val raw = ImageIO.read(new ByteArrayInputStream(bytes))
      if (raw == null || raw.getWidth <= 0 || raw.getHeight <= 0) {
        throw new IllegalArgumentException("Unreadable or corrupt raster image")
      }
      // Composite onto opaque RGB canvas so ARGB/palette PNG/GIF/WebP encode cleanly to baseline JPEG on every JVM.
      val rgb = new BufferedImage(raw.getWidth, raw.getHeight, BufferedImage.TYPE_INT_RGB)
      val g = rgb.createGraphics()
      try {
        g.setColor(Color.WHITE)
        g.fillRect(0, 0, raw.getWidth, raw.getHeight)
        g.drawImage(raw, 0, 0, null)
      } finally {
        g.dispose()
      }

      Tiers.map { case (tier, maxEdge) =>
        val out = new ByteArrayOutputStream(8192)
        val builder =
          if (rgb.getWidth <= maxEdge && rgb.getHeight <= maxEdge)
            JThumbnails.of(rgb).scale(1.0)
          else
            JThumbnails.of(rgb).size(maxEdge, maxEdge).keepAspectRatio(true)
        builder
          .outputFormat("jpg")
          .outputQuality(OutputQuality)
          .toOutputStream(out)
        tier -> out.toByteArray
      }.toMap
    }

  /** Generate and store all 3 variants alongside the immutable original without failing on corrupt images. */
  def generateAndStore(
      store: ObjectStore,
      tenantId: UUID,
      docId: UUID,
      contentType: Option[String],
      bytes: Array[Byte]
  ): IO[VariantOutcome] =
    if (!isSupportedRaster(contentType)) {
      IO.pure(VariantOutcome(Map.empty, "not_applicable", None, 0))
    } else {
      renderVariants(bytes)
        .flatMap { rendered =>
          rendered.toList
            .traverse { case (tier, jpgBytes) =>
              val key = variantKey(tenantId, docId, tier)
              store.exists(key).flatMap {
                case true => IO.pure(tier -> key)
                case false => store.put(key, "image/jpeg", jpgBytes).as(tier -> key)
              }
            }
            .map(pairs => VariantOutcome(pairs.toMap, "ready", None, 1))
        }
        .handleError { ex =>
          val msg = Option(ex.getMessage).filter(_.trim.nonEmpty).getOrElse(ex.getClass.getSimpleName).take(300)
          VariantOutcome(Map.empty, "failed", Some(msg), 1)
        }
    }
}

final case class BackfillSummary(
    scanned: Int,
    ready: Int,
    failed: Int,
    skippedMissingBlob: Int
)

/** Resumable, idempotent backfill job generating missing/failed raster thumbnails across `documents`. */
object ThumbnailBackfill {
  def run(
      xa: Transactor[IO],
      store: ObjectStore,
      tenantIdOpt: Option[UUID] = None,
      limit: Int = 200
  ): IO[BackfillSummary] =
    DocumentRepo.listNeedsThumbnailBackfill(tenantIdOpt, limit).transact(xa).flatMap { candidates =>
      candidates
        .foldLeftM(BackfillSummary(0, 0, 0, 0)) { case (acc, doc) =>
          doc.s3Key.filter(_.nonEmpty) match {
            case None => IO.pure(acc.copy(scanned = acc.scanned + 1, skippedMissingBlob = acc.skippedMissingBlob + 1))
            case Some(origKey) =>
              store.get(origKey).flatMap {
                case None =>
                  IO.pure(acc.copy(scanned = acc.scanned + 1, skippedMissingBlob = acc.skippedMissingBlob + 1))
                case Some(bytes) =>
                  Thumbnails.generateAndStore(store, doc.tenantId, doc.id, doc.contentType, bytes).flatMap { out =>
                    DocumentRepo
                      .updateThumbState(doc.id, doc.tenantId, out.thumbs, out.status, out.error, out.attemptsDelta)
                      .transact(xa)
                      .as(
                        acc.copy(
                          scanned = acc.scanned + 1,
                          ready = acc.ready + (if (out.status == "ready") 1 else 0),
                          failed = acc.failed + (if (out.status == "failed") 1 else 0)
                        )
                      )
                  }
              }
          }
        }
    }
}
