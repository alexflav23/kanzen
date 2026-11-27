package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authorizer, Authz}
import com.kanzen.docs.{Document, DocumentRepo}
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

/** F05 / Issue #20 — the in-house evidence store, strictly tenant-scoped, visibility-enforced (`household`, `private`,
  * `hr_private`, `principal_private`), and audited via `MutationBoundary`.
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
      createdAt: Instant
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
      category: String = "general"
  )

  private def view(d: Document): DocumentView =
    DocumentView(
      d.id,
      d.name,
      d.category,
      d.contentType,
      d.sizeBytes,
      d.sha256,
      d.visibility,
      d.source,
      d.propertyId,
      d.immutable,
      d.createdAt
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
            case Right(Left(existing)) => IO.pure(Right(UploadResult(view(existing), deduped = true)))
            case Right(Right(())) =>
              store.put(key, req.contentType, bytes) *>
                MutationBoundary
                  .auditedResult(p, "document.upload", "document")(
                    DocumentRepo.insert(
                      id,
                      p.userId,
                      p.tenantId,
                      req.name,
                      req.category,
                      Some(req.contentType),
                      Some(bytes.length.toLong),
                      key,
                      sha,
                      visibility,
                      source,
                      req.propertyId
                    )
                  )(
                    targetIdOf = d => Some(d.id),
                    detailOf = _ => detail
                  )
                  .transact(xa)
                  .map(d => Right(UploadResult(view(d), deduped = false)))
          }
      }
  }

  def list(
      xa: Transactor[IO],
      p: Principal,
      category: Option[String],
      q: Option[String],
      from: Option[LocalDate] = None,
      to: Option[LocalDate] = None
  ): IO[Out[List[DocumentView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
      docs <-
        if (authz.can(viewA)) DocumentRepo.list(p.tenantId, category, q, from, to)
        else List.empty[Document].pure[ConnectionIO]
    } yield
      if (!authz.can(viewA)) Left(forbidden)
      else Right(docs.filter(d => visibleTo(p, authz, d, scoped)).map(view))
    tx.transact(xa)
  }

  private def readable(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      action: com.kanzen.authz.Action = viewA
  ): IO[Out[Document]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
      doc <- DocumentRepo.find(id, p.tenantId)
    } yield
      if (!authz.can(action)) Left(forbidden)
      else doc.filter(d => visibleTo(p, authz, d, scoped)).toRight(notFound)
    tx.transact(xa)
  }

  def detail(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[DocumentView]] =
    readable(xa, p, id).map(_.map(view))

  def download(store: ObjectStore, xa: Transactor[IO], p: Principal, id: UUID): IO[Out[PresignResult]] =
    readable(xa, p, id, downloadA).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right(doc) =>
        doc.s3Key match {
          case None => IO.pure(Left(notFound))
          case Some(k) =>
            store.exists(k).flatMap {
              case true => store.presignGet(k, PRESIGN_TTL).map(url => Right(PresignResult(url, PRESIGN_TTL)))
              case false => IO.pure(Left(notFound))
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
      docs <-
        if (authz.can(viewA)) DocumentRepo.documentsForWithRole(targetType, targetId, p.tenantId)
        else List.empty[(Document, Option[String])].pure[ConnectionIO]
    } yield
      if (!authz.can(viewA)) Left(forbidden)
      else Right(docs.filter { case (d, _) => visibleTo(p, authz, d, scoped) })
    tx.transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right(docs) =>
        docs
          .traverse { case (d, linkRole) =>
            d.s3Key match {
              case Some(k) if k.nonEmpty =>
                store.exists(k).flatMap {
                  case true =>
                    store
                      .presignGet(k, PRESIGN_TTL)
                      .map(u =>
                        Some(
                          LinkedDoc(
                            d.id,
                            d.name,
                            d.contentType,
                            d.sizeBytes,
                            u,
                            PRESIGN_TTL,
                            linkRole,
                            d.visibility,
                            d.category
                          )
                        )
                      )
                  case false => IO.pure(None)
                }
              case _ => IO.pure(None)
            }
          }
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
      .summary("Upload a document (write-once original + sha256; dedup by checksum)")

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
      .summary("List documents (visibility + scope + uploaded-date filtered)")

  val detailEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), DocumentView, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "documents" / path[UUID]("id"))
      .errorOut(err)
      .out(jsonBody[DocumentView])
      .summary("Document metadata")

  val downloadEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), PresignResult, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "documents" / path[UUID]("id") / "download")
      .errorOut(err)
      .out(jsonBody[PresignResult])
      .summary("A short-lived presigned download URL")

  val linkEndpoint: Endpoint[String, (UUID, LinkReq), (StatusCode, ApiError), OkResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "documents" / path[UUID]("id") / "links")
      .in(jsonBody[LinkReq])
      .errorOut(err)
      .out(jsonBody[OkResult])
      .summary("Attach a document to a target (polymorphic)")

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
      .summary("Documents attached to a target, each with a presigned URL (galleries)")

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
    listEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (c, q, from, to) => list(xa, p, c, q, from, to) }),
    detailEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => detail(xa, p, id)),
    downloadEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => download(store, xa, p, id)),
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
