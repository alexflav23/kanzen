package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.chat.{ChatRepo, ChatRow}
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

/** F48 RT.4 — direct/group chat, strictly tenant-scoped and audited via `MutationBoundary`. */
object Chat {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class CreateChatReq(memberUserIds: List[UUID])
  final case class ChatView(id: UUID, members: List[String], lastMessage: Option[String], lastAt: Option[String])

  private def view(r: ChatRow): ChatView = ChatView(r.id, r.memberNames, r.lastMessage, r.lastAt)

  def list(xa: Transactor[IO], p: Principal): IO[Out[List[ChatView]]] =
    ChatRepo.listFor(p.tenantId, p.userId).transact(xa).map(rs => Right(rs.map(view)))

  def create(xa: Transactor[IO], p: Principal, req: CreateChatReq): IO[Out[ChatView]] = {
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
            _ <- ChatRepo.create(p.tenantId, p.userId, chatId, others)
            mine <- ChatRepo.listFor(p.tenantId, p.userId)
          } yield mine.find(_.id == chatId).map(view)
        )
        .transact(xa)
        .map(_.toRight((StatusCode.InternalServerError, ApiError(500, "error", "chat not created"))))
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

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    listEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => list(xa, p)),
    createEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateChatReq) => create(xa, p, r))
  )

  val endpoints: List[AnyEndpoint] = List(listEndpoint, createEndpoint)
}
