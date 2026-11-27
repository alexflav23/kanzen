package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authorizer, Authz}
import com.kanzen.docs.{Document, DocumentAttachmentView, DocumentRepo}
import com.kanzen.media.Thumbnails
import com.kanzen.property.PropertyRepo
import com.kanzen.s3.ObjectStore
import doobie.ConnectionIO
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.time.{Instant, LocalDate}
import java.util.{Base64, UUID}
import scala.util.Try

/** F05 / Issues #20 & #28 — the in-house evidence store, strictly tenant-scoped, visibility-enforced (`household`,
  * `private`, `hr_private`, `principal_private`), with `Thumbnailator` variant generation (`small`/`medium`/`large`),
  * resolved backlinks, and audited mutations via `MutationBoundary`.
  */
object Documents {
  private type Out[A] = Either[(StatusCode, ApiError), A]
  private val PRESIGN_TTL = 300

  private val viewA = Actions.byKey("document:view")
  private val uploadA = Actions.byKey("document:upload")
  private val downloadA = Actions.byKey("document:download")
  private val editA = Actions.byKey("document:edit")

  private val ValidVisibilities: Set[String] =
    Set("household", "private", "hr_private", "principal_private", "public")

  final case class DocumentView(
      id: UUID,
      name: String,
      category: String,
      contentType: Option[String],
      sizeBytes: Option[Long],
      sha256: Option[String],
      visibility: String,
      source: String,
      propertyId: Option[UUID],
      immutable: Boolean,
      createdAt: Instant,
      thumbStatus: String = "not_applicable",
      thumbError: Option[String] = None,
      thumbAttempts: Int = 0,
      thumbnailUrl: Option[String] = None,
      attachments: List[DocumentAttachmentView] = Nil
  )
  final case class UploadReq(
      name: String,
      category: String,
      contentType: String,
      contentBase64: String,
      visibility: Option[String],
      source: Option[String],
      propertyId: Option[UUID]
  )
  final case class UploadResult(document: DocumentView, deduped: Boolean)
  final case class LinkReq(targetType: String, targetId: UUID, role: Option[String])
  final case class PresignResult(url: String, expiresInSeconds: Int)
  final case class OkResult(ok: Boolean)

  final case class LinkedDoc(
      id: UUID,
      name: String,
      contentType: Option[String],
      sizeBytes: Option[Long],
      url: String,
      expiresInSeconds: Int,
      role: Option[String] = None,
      visibility: String = "household",
      category: String = "general",
      thumbnailUrl: Option[String] = None,
      largeUrl: Option[String] = None,
      originalUrl: Option[String] = None,
      thumbStatus: String = "not_applicable"
  )

  private def view(
      d: Document,
      thumbnailUrl: Option[String] = None,
      attachments: List[DocumentAttachmentView] = Nil
  ): DocumentView =
    DocumentView(
      id = d.id,
      name = d.name,
      category = d.category,
      contentType = d.contentType,
      sizeBytes = d.sizeBytes,
      sha256 = d.sha256,
      visibility = d.visibility,
      source = d.source,
      propertyId = d.propertyId,
      immutable = d.immutable,
      createdAt = d.createdAt,
      thumbStatus = d.thumbStatus,
      thumbError = d.thumbError,
      thumbAttempts = d.thumbAttempts,
      thumbnailUrl = thumbnailUrl,
      attachments = attachments
    )

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "not permitted on document"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "No such document."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))

  private def visibleTo(p: Principal, authz: Authorizer, d: Document, scoped: Set[UUID]): Boolean =
    DocumentRepo.canAccessDocument(p, authz, scoped, d)

  private def canCreateVisibility(p: Principal, authz: Authorizer, visibility: String): Boolean =
    visibility match {
      case "household" | "public" | "private" => true
      case "principal_private" => p.role == "principal"
      case "hr_private" => DocumentRepo.canAccessHrPrivate(p, authz)
      case _ => false
    }

  private def extOf(name: String): String = {
    val i = name.lastIndexOf('.')
    if (i > 0 && i < name.length - 1) name.substring(i + 1).toLowerCase.take(8) else "bin"
  }

  private def isImageContentType(ct: Option[String]): Boolean =
    ct.exists(_.trim.toLowerCase.startsWith("image/"))

  private def mintMediumThumbUrl(storeOpt: Option[ObjectStore], d: Document): IO[Option[String]] =
    (storeOpt, d.s3Key.filter(_.nonEmpty)) match {
      case (Some(st), Some(k)) if isImageContentType(d.contentType) =>
        st.exists(k).flatMap {
          case true => st.presignGet(k, PRESIGN_TTL).map(u => Some(Thumbnails.appendSizeParam(u, "medium")))
          case false => IO.pure(None)
        }
      case _ => IO.pure(None)
    }

  private[api] def toLinkedDoc(store: ObjectStore, d: Document, linkRole: Option[String]): IO[Option[LinkedDoc]] =
    d.s3Key match {
      case Some(k) if k.nonEmpty =>
        store.exists(k).flatMap {
          case true =>
            store.presignGet(k, PRESIGN_TTL).map { base =>
              val isImg = isImageContentType(d.contentType)
              val med = if (isImg) Some(Thumbnails.appendSizeParam(base, "medium")) else None
              val lrg = if (isImg) Some(Thumbnails.appendSizeParam(base, "large")) else None
              val orig = Some(Thumbnails.appendSizeParam(base, "original", download = true))
              Some(
                LinkedDoc(
                  id = d.id,
                  name = d.name,
                  contentType = d.contentType,
                  sizeBytes = d.sizeBytes,
                  url = base,
                  expiresInSeconds = PRESIGN_TTL,
                  role = linkRole,
                  visibility = d.visibility,
                  category = d.category,
                  thumbnailUrl = med,
                  largeUrl = lrg,
                  originalUrl = orig,
                  thumbStatus = d.thumbStatus
                )
              )
            }
          case false => IO.pure(None)
        }
      case _ => IO.pure(None)
    }

  def upload(store: ObjectStore, xa: Transactor[IO], p: Principal, req: UploadReq): IO[Out[UploadResult]] = {
    val visibility = req.visibility.map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("household")
    if (!ValidVisibilities.contains(visibility))
      IO.pure(Left(badReq(s"visibility must be one of ${ValidVisibilities.toList.sorted.mkString(", ")}")))
    else
      Try(Base64.getDecoder.decode(req.contentBase64)).toEither match {
        case Left(_) => IO.pure(Left(badReq("contentBase64 is not valid base64")))
        case Right(bytes) =>
          val sha = ObjectStore.sha256Hex(bytes)
          val source = req.source.getOrElse("manual")
          val id = UUID.randomUUID()
          val key = s"documents/${p.userId}/$id/original.${extOf(req.name)}"
          val detail = Json.obj(
            "name" -> (if (visibility == "hr_private") "hr_private_document" else req.name).asJson,
            "category" -> req.category.asJson,
            "visibility" -> visibility.asJson,
            "sha256" -> sha.asJson
          )

          val pre: ConnectionIO[Out[Either[Document, Unit]]] = for {
            authz <- Authz.forUser(p.userId, p.role, p.tenantId)
            scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
            dup <- DocumentRepo.findBySha256AndVisibility(sha, visibility, p.tenantId)
            res <-
              if (!authz.can(uploadA) || !canCreateVisibility(p, authz, visibility))
                MutationBoundary.deny[ApiError, Either[Document, Unit]](
                  p,
                  "document.upload",
                  "document",
                  detail = detail,
                  err = forbidden
                )
              else if (req.propertyId.exists(pid => !scoped.contains(pid)))
                (Left(notFound): Out[Either[Document, Unit]]).pure[ConnectionIO]
              else
                dup.filter(d => visibleTo(p, authz, d, scoped)) match {
                  case Some(d) => (Right(Left(d)): Out[Either[Document, Unit]]).pure[ConnectionIO]
                  case None => (Right(Right(())): Out[Either[Document, Unit]]).pure[ConnectionIO]
                }
          } yield res

          pre.transact(xa).flatMap {
            case Left(err) => IO.pure(Left(err))
            case Right(Left(existing)) =>
              mintMediumThumbUrl(Some(store), existing)
                .map(tUrl => Right(UploadResult(view(existing, tUrl), deduped = true)))
            case Right(Right(())) =>
              for {
                _ <- store.put(key, req.contentType, bytes)
                variantOut <- Thumbnails.generateAndStore(store, p.tenantId, id, Some(req.contentType), bytes)
                doc <- MutationBoundary
                  .auditedResult(p, "document.upload", "document")(
                    DocumentRepo.insert(
                      id = id,
                      ownerId = p.userId,
                      tenantId = p.tenantId,
                      name = req.name,
                      category = req.category,
                      contentType = Some(req.contentType),
                      sizeBytes = Some(bytes.length.toLong),
                      s3Key = key,
                      sha256 = sha,
                      visibility = visibility,
                      source = source,
                      propertyId = req.propertyId,
                      thumbs = variantOut.thumbs,
                      thumbStatus = variantOut.status,
                      thumbError = variantOut.error,
                      thumbAttempts = variantOut.attemptsDelta
                    )
                  )(
                    targetIdOf = d => Some(d.id),
                    detailOf = d => detail.deepMerge(Json.obj("thumbStatus" -> d.thumbStatus.asJson))
                  )
                  .transact(xa)
                thumbUrl <- mintMediumThumbUrl(Some(store), doc)
              } yield Right(UploadResult(view(doc, thumbUrl), deduped = false))
          }
      }
  }

  def regenerateThumbs(store: ObjectStore, xa: Transactor[IO], p: Principal, id: UUID): IO[Out[DocumentView]] =
    writableTx(p, id, "document.regenerate_thumbs").transact(xa).flatMap {
      case Left(err) => IO.pure(Left(err))
      case Right(doc) =>
        doc.s3Key.filter(_.nonEmpty) match {
          case None => IO.pure(Left(notFound))
          case Some(origKey) =>
            store.get(origKey).flatMap {
              case None => IO.pure(Left(notFound))
              case Some(bytes) =>
                for {
                  out <- Thumbnails.generateAndStore(store, p.tenantId, doc.id, doc.contentType, bytes)
                  updatedOpt <- MutationBoundary
                    .audited(
                      p,
                      "document.regenerate_thumbs",
                      "document",
                      Some(doc.id),
                      Json.obj("thumbStatus" -> out.status.asJson, "thumbError" -> out.error.asJson)
                    )(
                      DocumentRepo.updateThumbState(
                        doc.id,
                        p.tenantId,
                        out.thumbs,
                        out.status,
                        out.error,
                        out.attemptsDelta
                      )
                    )
                    .transact(xa)
                  res <- updatedOpt match {
                    case None => IO.pure(Left(notFound): Out[DocumentView])
                    case Some(updated) =>
                      mintMediumThumbUrl(Some(store), updated)
                        .map(tUrl => Right(view(updated, tUrl)): Out[DocumentView])
                  }
                } yield res
            }
        }
    }

  def list(
      xa: Transactor[IO],
      p: Principal,
      category: Option[String],
      q: Option[String],
      from: Option[LocalDate] = None,
      to: Option[LocalDate] = None,
      storeOpt: Option[ObjectStore] = None
  ): IO[Out[List[DocumentView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
      docs <-
        if (authz.can(viewA)) DocumentRepo.list(p.tenantId, category, q, from, to)
        else List.empty[Document].pure[ConnectionIO]
      visibleDocs = docs.filter(d => visibleTo(p, authz, d, scoped))
      attsByDoc <-
        if (authz.can(viewA)) DocumentRepo.attachmentsForDocuments(p, authz, scoped, visibleDocs)
        else Map.empty[UUID, List[DocumentAttachmentView]].pure[ConnectionIO]
    } yield
      if (!authz.can(viewA)) Left(forbidden)
      else Right((visibleDocs, attsByDoc))

    tx.transact(xa).flatMap {
      case Left(err) => IO.pure(Left(err))
      case Right((visibleDocs, attsByDoc)) =>
        visibleDocs
          .traverse { d =>
            mintMediumThumbUrl(storeOpt, d).map(tUrl => view(d, tUrl, attsByDoc.getOrElse(d.id, Nil)))
          }
          .map(Right(_): Out[List[DocumentView]])
    }
  }

  private def readable(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      action: com.kanzen.authz.Action = viewA
  ): IO[Out[(Document, List[DocumentAttachmentView])]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
      docOpt <- DocumentRepo.find(id, p.tenantId)
      visibleOpt = docOpt.filter(d => visibleTo(p, authz, d, scoped))
      atts <- visibleOpt match {
        case Some(d) if authz.can(action) =>
          DocumentRepo.attachmentsForDocuments(p, authz, scoped, List(d)).map(_.getOrElse(d.id, Nil))
        case _ => List.empty[DocumentAttachmentView].pure[ConnectionIO]
      }
    } yield
      if (!authz.can(action)) Left(forbidden)
      else visibleOpt.map(d => (d, atts)).toRight(notFound)
    tx.transact(xa)
  }

  def detail(xa: Transactor[IO], p: Principal, id: UUID, storeOpt: Option[ObjectStore] = None): IO[Out[DocumentView]] =
    readable(xa, p, id).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right((d, atts)) => mintMediumThumbUrl(storeOpt, d).map(tUrl => Right(view(d, tUrl, atts)))
    }

  def download(
      store: ObjectStore,
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      sizeOpt: Option[String] = None,
      downloadOpt: Option[Boolean] = None
  ): IO[Out[PresignResult]] = {
    val normSize = sizeOpt.map(_.trim.toLowerCase).filter(_.nonEmpty)
    if (normSize.exists(s => !Thumbnails.ValidSizes.contains(s)))
      IO.pure(Left(badReq("size must be one of small, medium, large, original")))
    else
      readable(xa, p, id, downloadA).flatMap {
        case Left(e) => IO.pure(Left(e))
        case Right((doc, _)) =>
          doc.s3Key match {
            case None => IO.pure(Left(notFound))
            case Some(k) =>
              store.exists(k).flatMap {
                case true =>
                  store.presignGet(k, PRESIGN_TTL).map { rawUrl =>
                    val finalUrl = (normSize, downloadOpt.contains(true)) match {
                      case (None, false) => rawUrl
                      case (Some(sz), dl) => Thumbnails.appendSizeParam(rawUrl, sz, dl)
                      case (None, true) => Thumbnails.appendSizeParam(rawUrl, "original", download = true)
                    }
                    Right(PresignResult(finalUrl, PRESIGN_TTL))
                  }
                case false => IO.pure(Left(notFound))
              }
          }
      }
  }

  private def writableTx(p: Principal, id: UUID, actionName: String): ConnectionIO[Out[Document]] =
    for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
      doc <- DocumentRepo.find(id, p.tenantId)
      res <- doc.filter(d => visibleTo(p, authz, d, scoped)) match {
        case None => (Left(notFound): Out[Document]).pure[ConnectionIO]
        case Some(d) =>
          if (authz.can(editA)) (Right(d): Out[Document]).pure[ConnectionIO]
          else MutationBoundary.deny[ApiError, Document](p, actionName, "document", Some(id), err = forbidden)
      }
    } yield res

  def addLink(xa: Transactor[IO], p: Principal, id: UUID, req: LinkReq): IO[Out[OkResult]] = {
    val detail =
      Json.obj("targetType" -> req.targetType.asJson, "targetId" -> req.targetId.asJson, "role" -> req.role.asJson)
    writableTx(p, id, "document.link")
      .flatMap {
        case Left(e) => (Left(e): Out[OkResult]).pure[ConnectionIO]
        case Right(_) =>
          MutationBoundary
            .audited(p, "document.link", "document", Some(id), detail)(
              DocumentRepo.link(id, req.targetType, req.targetId, req.role, p.tenantId)
            )
            .as(Right(OkResult(true)): Out[OkResult])
      }
      .transact(xa)
  }

  def unlink(xa: Transactor[IO], p: Principal, id: UUID, targetType: String, targetId: UUID): IO[Out[OkResult]] = {
    val detail = Json.obj("targetType" -> targetType.asJson, "targetId" -> targetId.asJson)
    writableTx(p, id, "document.unlink")
      .flatMap {
        case Left(e) => (Left(e): Out[OkResult]).pure[ConnectionIO]
        case Right(_) =>
          MutationBoundary
            .audited(p, "document.unlink", "document", Some(id), detail)(
              DocumentRepo.unlink(id, targetType, targetId, p.tenantId)
            )
            .as(Right(OkResult(true)): Out[OkResult])
      }
      .transact(xa)
  }

  def forTarget(
      store: ObjectStore,
      xa: Transactor[IO],
      p: Principal,
      targetType: String,
      targetId: UUID
  ): IO[Out[List[LinkedDoc]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
      targetInScope = targetType != "property" || scoped.contains(targetId)
      docs <-
        if (!authz.can(viewA) || !targetInScope) List.empty[(Document, Option[String])].pure[ConnectionIO]
        else if (targetType == "property") DocumentRepo.documentsForProperty(targetId, p.tenantId)
        else DocumentRepo.documentsForWithRole(targetType, targetId, p.tenantId)
    } yield
      if (!authz.can(viewA)) Left(forbidden)
      else if (!targetInScope) Left(notFound)
      else Right(docs.filter { case (d, _) => visibleTo(p, authz, d, scoped) })
    tx.transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right(docs) =>
        docs
          .traverse { case (d, linkRole) => toLinkedDoc(store, d, linkRole) }
          .map(xs => Right(xs.flatten))
    }
  }

  def removeFrom(xa: Transactor[IO], p: Principal, id: UUID, targetType: String, targetId: UUID): IO[Out[OkResult]] = {
    val detail = Json.obj("targetType" -> targetType.asJson, "targetId" -> targetId.asJson)
    writableTx(p, id, "document.remove_from")
      .flatMap {
        case Left(e) => (Left(e): Out[OkResult]).pure[ConnectionIO]
        case Right(_) =>
          MutationBoundary
            .audited(p, "document.remove_from", "document", Some(id), detail)(
              for {
                _ <- DocumentRepo.unlink(id, targetType, targetId, p.tenantId)
                remaining <- DocumentRepo.targetsOf(id, p.tenantId)
                _ <- if (remaining.isEmpty) DocumentRepo.softDelete(id, p.tenantId).void else ().pure[ConnectionIO]
              } yield ()
            )
            .as(Right(OkResult(true)): Out[OkResult])
      }
      .transact(xa)
  }

  def softDelete(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[OkResult]] =
    writableTx(p, id, "document.delete")
      .flatMap {
        case Left(e) => (Left(e): Out[OkResult]).pure[ConnectionIO]
        case Right(_) =>
          MutationBoundary
            .audited(p, "document.delete", "document", Some(id))(
              DocumentRepo.softDelete(id, p.tenantId)
            )
            .as(Right(OkResult(true)): Out[OkResult])
      }
      .transact(xa)

  private val err = statusCode.and(jsonBody[ApiError])

  val uploadEndpoint: Endpoint[String, UploadReq, (StatusCode, ApiError), UploadResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "documents")
      .in(jsonBody[UploadReq])
      .errorOut(err)
      .out(jsonBody[UploadResult])
      .summary("Upload a document (write-once original + sha256 + Thumbnailator image variants)")

  val regenerateThumbsEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), DocumentView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "documents" / path[UUID]("id") / "regenerate-thumbs")
      .errorOut(err)
      .out(jsonBody[DocumentView])
      .summary("Regenerate small/medium/large image variants from the immutable original")

  val listEndpoint: Endpoint[
    String,
    (Option[String], Option[String], Option[LocalDate], Option[LocalDate]),
    (StatusCode, ApiError),
    List[DocumentView],
    Any
  ] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "documents")
      .in(query[Option[String]]("category"))
      .in(query[Option[String]]("q"))
      .in(query[Option[LocalDate]]("from"))
      .in(query[Option[LocalDate]]("to"))
      .errorOut(err)
      .out(jsonBody[List[DocumentView]])
      .summary("List documents (visibility + scope + uploaded-date filtered + resolved backlinks)")

  val detailEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), DocumentView, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "documents" / path[UUID]("id"))
      .errorOut(err)
      .out(jsonBody[DocumentView])
      .summary("Document metadata + attached-to backlinks")

  val downloadEndpoint: Endpoint[
    String,
    (UUID, Option[String], Option[Boolean]),
    (StatusCode, ApiError),
    PresignResult,
    Any
  ] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "documents" / path[UUID]("id") / "download")
      .in(query[Option[String]]("size"))
      .in(query[Option[Boolean]]("download"))
      .errorOut(err)
      .out(jsonBody[PresignResult])
      .summary("A short-lived presigned capability URL (supports ?size=small|medium|large|original&download=true)")

  val linkEndpoint: Endpoint[String, (UUID, LinkReq), (StatusCode, ApiError), OkResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "documents" / path[UUID]("id") / "links")
      .in(jsonBody[LinkReq])
      .errorOut(err)
      .out(jsonBody[OkResult])
      .summary("Attach a document to a target (polymorphic, incl. asset_event)")

  val deleteEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), OkResult, Any] =
    sttp.tapir.endpoint.delete
      .securityIn(auth.bearer[String]())
      .in("api" / "documents" / path[UUID]("id"))
      .errorOut(err)
      .out(jsonBody[OkResult])
      .summary("Soft-delete (metadata only; the original is retained)")

  val forTargetEndpoint: Endpoint[String, (String, UUID), (StatusCode, ApiError), List[LinkedDoc], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "documents" / "for" / path[String]("targetType") / path[UUID]("targetId"))
      .errorOut(err)
      .out(jsonBody[List[LinkedDoc]])
      .summary("Privacy-filtered documents attached to a target, with sized capability URLs")

  val unlinkEndpoint: Endpoint[String, (UUID, String, UUID), (StatusCode, ApiError), OkResult, Any] =
    sttp.tapir.endpoint.delete
      .securityIn(auth.bearer[String]())
      .in("api" / "documents" / path[UUID]("id") / "links" / path[String]("targetType") / path[UUID]("targetId"))
      .errorOut(err)
      .out(jsonBody[OkResult])
      .summary("Detach a document from a target (the original is retained)")

  val removeFromEndpoint: Endpoint[String, (UUID, String, UUID), (StatusCode, ApiError), OkResult, Any] =
    sttp.tapir.endpoint.delete
      .securityIn(auth.bearer[String]())
      .in("api" / "documents" / path[UUID]("id") / "from" / path[String]("targetType") / path[UUID]("targetId"))
      .errorOut(err)
      .out(jsonBody[OkResult])
      .summary("Remove a document from a target; soft-delete it if no links remain (dedup-safe)")

  def serverEndpoints(a: Auth, xa: Transactor[IO], store: ObjectStore): List[ServerEndpoint[Any, IO]] = List(
    uploadEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: UploadReq) => upload(store, xa, p, r)),
    regenerateThumbsEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => regenerateThumbs(store, xa, p, id)),
    listEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (c, q, from, to) => list(xa, p, c, q, from, to, Some(store)) }),
    detailEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => detail(xa, p, id, Some(store))),
    downloadEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, sz, dl) => download(store, xa, p, id, sz, dl) }),
    linkEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => addLink(xa, p, id, r) }),
    deleteEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => softDelete(xa, p, id)),
    forTargetEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (t, tid) => forTarget(store, xa, p, t, tid) }),
    unlinkEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, t, tid) => unlink(xa, p, id, t, tid) }),
    removeFromEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, t, tid) => removeFrom(xa, p, id, t, tid) })
  )

  val endpoints: List[AnyEndpoint] =
    List(
      uploadEndpoint,
      regenerateThumbsEndpoint,
      listEndpoint,
      detailEndpoint,
      downloadEndpoint,
      linkEndpoint,
      deleteEndpoint,
      forTargetEndpoint,
      unlinkEndpoint,
      removeFromEndpoint
    )
}
