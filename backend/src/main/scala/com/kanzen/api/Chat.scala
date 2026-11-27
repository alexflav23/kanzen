package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.Authz
import com.kanzen.chat.{ChatRepo, ChatRow}
import com.kanzen.docs.DocumentRepo
import com.kanzen.property.PropertyRepo
import com.kanzen.s3.ObjectStore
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

import java.util.UUID

/** F48 RT.4 / Issue #35 — direct/group chat with permission-safe member avatar URLs, strictly tenant-scoped and audited
  * via `MutationBoundary`.
  */
object Chat {
  private type Out[A] = Either[(StatusCode, ApiError), A]
  private val PHOTO_TTL = 3600

  final case class CreateChatReq(memberUserIds: List[UUID])
  final case class ChatMemberView(
      userId: UUID,
      name: String,
      colour: Option[String],
      photoUrl: Option[String]
  )
  final case class ChatView(
      id: UUID,
      members: List[String],
      lastMessage: Option[String],
      lastAt: Option[String],
      memberProfiles: List[ChatMemberView] = Nil
  )

  private def view(r: ChatRow, photos: Map[UUID, String] = Map.empty): ChatView =
    ChatView(
      r.id,
      r.memberNames,
      r.lastMessage,
      r.lastAt,
      r.members.map(m => ChatMemberView(m.userId, m.name, m.colour, m.photoDocumentId.flatMap(photos.get)))
    )

  def list(xa: Transactor[IO], p: Principal, store: Option[ObjectStore] = None): IO[Out[List[ChatView]]] =
    (for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
      rows <- ChatRepo.listFor(p.tenantId, p.userId)
    } yield (authz, scoped, rows)).transact(xa).flatMap { case (authz, scoped, rows) =>
      val docIds = rows.flatMap(_.members.flatMap(_.photoDocumentId)).toSet
      DocumentRepo
        .resolvePhotoUrls(store, xa, p, authz, scoped, docIds, PHOTO_TTL)
        .map(photos => Right(rows.map(view(_, photos))))
    }

  def create(
      xa: Transactor[IO],
      p: Principal,
      req: CreateChatReq,
      store: Option[ObjectStore] = None
  ): IO[Out[ChatView]] = {
    val others = req.memberUserIds.filter(_ != p.userId).distinct
    if (others.isEmpty)
      IO.pure(Left((StatusCode.BadRequest, ApiError(400, "bad_request", "a chat needs at least one other member"))))
    else {
      val chatId = UUID.randomUUID()
      MutationBoundary
        .audited(
          p,
          "chat.create",
          "chat",
          Some(chatId),
          Json.obj("memberUserIds" -> others.asJson)
        )(
          for {
            authz <- Authz.forUser(p.userId, p.role, p.tenantId)
            scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
            _ <- ChatRepo.create(p.tenantId, p.userId, chatId, others)
            mine <- ChatRepo.listFor(p.tenantId, p.userId)
          } yield (authz, scoped, mine.find(_.id == chatId))
        )
        .transact(xa)
        .flatMap {
          case (_, _, None) =>
            IO.pure(Left((StatusCode.InternalServerError, ApiError(500, "error", "chat not created"))): Out[ChatView])
          case (authz, scoped, Some(row)) =>
            DocumentRepo
              .resolvePhotoUrls(store, xa, p, authz, scoped, row.members.flatMap(_.photoDocumentId).toSet, PHOTO_TTL)
              .map(photos => Right(view(row, photos)): Out[ChatView])
        }
    }
  }

  private val err = statusCode.and(jsonBody[ApiError])

  val listEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[ChatView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "chats")
      .errorOut(err)
      .out(jsonBody[List[ChatView]])
      .summary("Your chats (DM/group), newest activity first")

  val createEndpoint: Endpoint[String, CreateChatReq, (StatusCode, ApiError), ChatView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "chats")
      .in(jsonBody[CreateChatReq])
      .errorOut(err)
      .out(jsonBody[ChatView])
      .summary("Start a chat with one or more people")

  def serverEndpoints(
      a: Auth,
      xa: Transactor[IO],
      store: Option[ObjectStore] = None
  ): List[ServerEndpoint[Any, IO]] = List(
    listEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => list(xa, p, store)),
    createEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: CreateChatReq) => create(xa, p, r, store))
  )

  val endpoints: List[AnyEndpoint] = List(listEndpoint, createEndpoint)
}
