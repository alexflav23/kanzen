package com.kanzen.realtime

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.auth.Auth
import com.kanzen.authz.Authz
import com.kanzen.people.{AssigneeScope, PeopleRepo}
import doobie.ConnectionIO
import doobie.implicits._
import doobie.util.transactor.Transactor
import fs2.{Pipe, Stream}
import org.http4s.dsl.io._
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.websocket.WebSocketFrame
import org.http4s.{HttpRoutes, Response, Status}

import scala.concurrent.duration._

object Realtime {
  private object TokenQ extends OptionalQueryParamDecoderMatcher[String]("token")
  private object SinceQ extends OptionalQueryParamDecoderMatcher[Long]("since")
  private val ResumeLimit = 500

  def routes(auth: Auth, xa: Transactor[IO], hub: RealtimeHub, wsb: WebSocketBuilder2[IO]): HttpRoutes[IO] =
    HttpRoutes.of[IO] { case GET -> Root / "api" / "ws" :? TokenQ(tokenOpt) +& SinceQ(sinceOpt) =>
      tokenOpt match {
        case None => IO.pure(Response[IO](Status.Unauthorized))
        case Some(token) =>
          auth.securityLogic(token).flatMap {
            case Left(_) => IO.pure(Response[IO](Status.Unauthorized))
            case Right(p) =>
              val setup: ConnectionIO[(com.kanzen.authz.Authorizer, Option[AssigneeScope])] =
                for {
                  authz <- Authz.forUser(p.userId, p.role, p.tenantId)
                  scope <-
                    if (p.role == "staff") PeopleRepo.assigneeScope(p.userId, p.tenantId)
                    else Option.empty[AssigneeScope].pure[ConnectionIO]
                } yield (authz, scope)

              setup.transact(xa).flatMap { case (authz, scope) =>
                cats.effect.Ref[IO].of(Option.empty[(String, String)]).flatMap { viewing =>
                  val events: Stream[IO, WebSocketFrame] =
                    hub
                      .subscribe()
                      .evalFilter(ev => RealtimeFilter.visible(ev, p, authz, scope, xa))
                      .map(ev => WebSocketFrame.Text(ev.wire.noSpaces))
                  val replay: Stream[IO, WebSocketFrame] =
                    sinceOpt.filter(_ > 0L) match {
                      case None => Stream.empty
                      case Some(since) =>
                        Stream
                          .evalSeq(com.kanzen.events.EventRepo.rowsSince(since, ResumeLimit, p.tenantId).transact(xa))
                          .map(RtEvent.fromRow)
                          .evalFilter(ev => RealtimeFilter.visible(ev, p, authz, scope, xa))
                          .map(ev => WebSocketFrame.Text(ev.wire.noSpaces))
                    }
                  val keepAlive: Stream[IO, WebSocketFrame] =
                    Stream.awakeEvery[IO](25.seconds).as(WebSocketFrame.Ping())
                  val send = replay.merge(events).merge(keepAlive)

                  def onPresence(et: String, eid: String): IO[Unit] =
                    viewing.getAndSet(if (eid.isEmpty) None else Some((et, eid))).flatMap { prev =>
                      prev.traverse_ { case (pet, peid) =>
                        hub.leave(p.tenantId, pet, peid, p.userId)
                      } *>
                        (if (eid.nonEmpty) hub.enter(p.tenantId, et, eid, p.userId) else IO.unit)
                    }
                  def handle(f: WebSocketFrame): IO[Unit] = f match {
                    case WebSocketFrame.Text(txt, _) =>
                      io.circe.parser
                        .parse(txt)
                        .toOption
                        .flatMap { j =>
                          val c = j.hcursor
                          if (c.get[String]("kind").toOption.contains("presence"))
                            for {
                              et <- c.get[String]("entityType").toOption
                              eid <- c.get[String]("entityId").toOption
                            } yield onPresence(et, eid)
                          else None
                        }
                        .getOrElse(IO.unit)
                    case _ => IO.unit
                  }
                  val receive: Pipe[IO, WebSocketFrame, Unit] =
                    _.evalMap(handle).onFinalize(
                      viewing.get.flatMap(_.traverse_ { case (et, eid) => hub.leave(p.tenantId, et, eid, p.userId) })
                    )
                  wsb.build(send, receive)
                }
              }
          }
      }
    }
}
