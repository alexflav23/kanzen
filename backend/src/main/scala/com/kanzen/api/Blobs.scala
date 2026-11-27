package com.kanzen.api

import cats.effect.IO
import com.kanzen.docs.DocumentRepo
import com.kanzen.media.Thumbnails
import com.kanzen.s3.{BlobToken, ObjectStore}
import doobie.implicits._
import doobie.util.transactor.Transactor
import sttp.model.{HeaderNames, StatusCode}
import sttp.tapir._
import sttp.tapir.server.ServerEndpoint

import java.util.UUID
import scala.util.Try

/** Public **capability-URL** download for object-store blobs (`W9.4b-iii` / `#28`).
  *
  * Supports `?size=small|medium|large|original&download=true|false`:
  *   - Verifies HMAC-signed document/object token (`BlobToken`).
  *   - Resolves requested `size` tier from `documents.thumbs`, automatically falling back to `doc.s3Key` (`original`)
  *     when a variant is absent, failed, or non-image (SVG, PDF, etc.).
  *   - Emits `Cache-Control: private, max-age=300` and `Content-Disposition: attachment` when `download=true`.
  */
object Blobs {

  val DefaultCacheControl = "private, max-age=300"

  val serveEndpoint: Endpoint[
    Unit,
    (String, Option[String], Option[Boolean]),
    StatusCode,
    (String, String, Option[String], Array[Byte]),
    Any
  ] =
    sttp.tapir.endpoint.get
      .in("api" / "blobs" / path[String]("token"))
      .in(query[Option[String]]("size"))
      .in(query[Option[Boolean]]("download"))
      .out(header[String](HeaderNames.ContentType))
      .out(header[String](HeaderNames.CacheControl))
      .out(header[Option[String]](HeaderNames.ContentDisposition))
      .out(byteArrayBody)
      .errorOut(statusCode)
      .summary("Download a blob or sized image variant via a short-lived signed capability URL")

  private def sanitizeFilename(raw: String): String = {
    val clean = raw.replaceAll("""["\\\r\n]""", "_").trim
    if (clean.isEmpty) "download" else clean
  }

  private def resolveKeyAndName(
      store: ObjectStore,
      xaOpt: Option[Transactor[IO]],
      signedTarget: String,
      requestedSize: String
  ): IO[Option[(String, Option[String])]] = {
    val docLookupOpt: Option[IO[Option[com.kanzen.docs.Document]]] =
      signedTarget.split(":", 3) match {
        case Array("doc", tStr, dStr) =>
          (for {
            tid <- Try(UUID.fromString(tStr)).toOption
            did <- Try(UUID.fromString(dStr)).toOption
            xa <- xaOpt
          } yield DocumentRepo.find(did, tid).transact(xa))
        case _ =>
          xaOpt.map(xa => DocumentRepo.findByS3Key(signedTarget).transact(xa))
      }

    docLookupOpt match {
      case None =>
        if (signedTarget.startsWith("doc:")) IO.pure(None)
        else IO.pure(Some((signedTarget, None)))
      case Some(fetchDoc) =>
        fetchDoc.flatMap {
          case Some(doc) =>
            val origOpt = doc.s3Key.filter(_.nonEmpty)
            val candidateOpt =
              if (requestedSize == "original") origOpt
              else doc.thumbs.get(requestedSize).filter(_.nonEmpty).orElse(origOpt)

            (candidateOpt, origOpt) match {
              case (Some(cand), Some(orig)) if cand != orig =>
                store.exists(cand).map {
                  case true => Some((cand, Some(doc.name)))
                  case false => Some((orig, Some(doc.name)))
                }
              case (Some(cand), _) =>
                IO.pure(Some((cand, Some(doc.name))))
              case _ =>
                IO.pure(None)
            }
          case None =>
            if (signedTarget.startsWith("doc:")) IO.pure(None)
            else IO.pure(Some((signedTarget, None)))
        }
    }
  }

  def serve(
      store: ObjectStore,
      secret: String,
      token: String,
      sizeOpt: Option[String] = None,
      downloadOpt: Option[Boolean] = None,
      xaOpt: Option[Transactor[IO]] = None
  ): IO[Either[StatusCode, (String, String, Option[String], Array[Byte])]] = {
    val normSize = sizeOpt.map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("original")
    if (!Thumbnails.ValidSizes.contains(normSize)) {
      IO.pure(Left(StatusCode.BadRequest))
    } else {
      IO.realTimeInstant.flatMap { now =>
        BlobToken.verify(token, secret, now.getEpochSecond) match {
          case None => IO.pure(Left(StatusCode.NotFound))
          case Some(signedTarget) =>
            resolveKeyAndName(store, xaOpt, signedTarget, normSize).flatMap {
              case None => IO.pure(Left(StatusCode.NotFound))
              case Some((resolvedKey, docNameOpt)) =>
                store.getObject(resolvedKey).map {
                  case Some((ct, bytes)) =>
                    val disposition =
                      if (downloadOpt.contains(true)) {
                        val fallbackName = resolvedKey.split('/').lastOption.getOrElse("download")
                        val fname = sanitizeFilename(docNameOpt.getOrElse(fallbackName))
                        Some(s"""attachment; filename="$fname"""")
                      } else None
                    Right((ct, DefaultCacheControl, disposition, bytes))
                  case None =>
                    Left(StatusCode.NotFound)
                }
            }
        }
      }
    }
  }

  def serverEndpoints(
      store: ObjectStore,
      secret: String,
      xaOpt: Option[Transactor[IO]] = None
  ): List[ServerEndpoint[Any, IO]] =
    List(
      serveEndpoint.serverLogic { case (token, sizeOpt, downloadOpt) =>
        serve(store, secret, token, sizeOpt, downloadOpt, xaOpt)
      }
    )

  val endpoints: List[AnyEndpoint] = List(serveEndpoint)
}
