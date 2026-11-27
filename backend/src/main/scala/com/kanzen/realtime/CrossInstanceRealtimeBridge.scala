package com.kanzen.realtime

import cats.effect.{IO, Ref, Resource}
import cats.syntax.all._
import com.kanzen.events.EventRepo
import doobie.implicits._
import doobie.util.transactor.Transactor
import org.postgresql.PGConnection

import java.sql.Connection
import javax.sql.DataSource
import scala.concurrent.duration._
import scala.util.Try

/** Issue #15 — Durable cross-instance realtime bridge backed by PostgreSQL `event_outbox.seq` cursor polling + `LISTEN
  * kanzen_outbox` / `NOTIFY kanzen_outbox` immediate wakeup.
  *
  * Every backend JVM instance tracks its own `instanceCursor` (`Ref[IO, Long]`, initialized to current `max(seq)` on
  * startup) and streams newly committed `event_outbox` rows (`seq > instanceCursor`) into its local [[RealtimeHub]].
  * Self-published events on the originating instance are deduplicated by `RealtimeHub.publishOnce`.
  */
object CrossInstanceRealtimeBridge {
  val ChannelName: String = "kanzen_outbox"
  private val BatchLimit = 250

  /** Drain all committed `event_outbox` rows with `seq > cursorRef` into `hub`, advancing `cursorRef`. */
  def drainSinceCursor(xa: Transactor[IO], hub: RealtimeHub, cursorRef: Ref[IO, Long]): IO[Int] = {
    def loop(acc: Int): IO[Int] =
      cursorRef.get.flatMap { cur =>
        EventRepo.allRowsSince(cur, BatchLimit).transact(xa).flatMap {
          case Nil => IO.pure(acc)
          case rows =>
            val maxSeen = rows.map(_.seq).max
            rows.traverse_(hub.publishOnce) *>
              cursorRef.update(prev => math.max(prev, maxSeen)) *>
              (if (rows.size < BatchLimit) IO.pure(acc + rows.size) else loop(acc + rows.size))
        }
      }
    loop(0)
  }

  private def extractDataSource(xa: Transactor[IO]): Option[DataSource] =
    xa.kernel match {
      case ds: DataSource => Some(ds)
      case _ => None
    }

  private def listenerConnection(ds: DataSource): Resource[IO, (Connection, PGConnection)] =
    Resource.make(
      IO.blocking {
        val conn = ds.getConnection()
        conn.setAutoCommit(true)
        val stmt = conn.createStatement()
        try stmt.execute(s"LISTEN $ChannelName")
        finally stmt.close()
        val pgConn = conn.unwrap(classOf[PGConnection])
        (conn, pgConn)
      }
    ) { case (conn, _) =>
      IO.blocking {
        Try {
          if (!conn.isClosed) {
            val stmt = conn.createStatement()
            try stmt.execute(s"UNLISTEN $ChannelName")
            finally stmt.close()
          }
        }
        Try(conn.close())
      }.void
    }

  private def bridgeLoop(
      xa: Transactor[IO],
      hub: RealtimeHub,
      cursorRef: Ref[IO, Long],
      pollEvery: FiniteDuration
  ): IO[Unit] = {
    val timeoutMs = math.max(40, math.min(pollEvery.toMillis, 1000L).toInt)
    extractDataSource(xa) match {
      case Some(ds) =>
        val listenSession: IO[Unit] =
          listenerConnection(ds).use { case (conn, pgConn) =>
            val tick: IO[Unit] =
              drainSinceCursor(xa, hub, cursorRef) >>
                IO.blocking {
                  if (conn.isClosed) throw new IllegalStateException("PG LISTEN connection closed")
                  pgConn.getNotifications(timeoutMs)
                }.void
            tick.foreverM
          }
        (listenSession
          .handleErrorWith(_ => drainSinceCursor(xa, hub, cursorRef).attempt >> IO.sleep(pollEvery)))
          .foreverM
      case None =>
        (drainSinceCursor(xa, hub, cursorRef).attempt >> IO.sleep(pollEvery)).foreverM
    }
  }

  /** Run the cross-instance bridge loop forever (using `LISTEN kanzen_outbox` socket wakeup + cursor polling fallback).
    */
  def run(
      xa: Transactor[IO],
      hub: RealtimeHub,
      pollEvery: FiniteDuration = 200.millis,
      startCursor: Option[Long] = None
  ): IO[Unit] =
    for {
      initial <- startCursor.fold(EventRepo.maxSeq.transact(xa))(IO.pure)
      cursorRef <- Ref[IO].of(initial)
      _ <- bridgeLoop(xa, hub, cursorRef, pollEvery)
    } yield ()

  /** Start a background `CrossInstanceRealtimeBridge` fiber scoped to a `Resource`, already initialized at `max(seq)`
    * before `use` begins so zero events committed inside `use` can be missed.
    */
  def resource(
      xa: Transactor[IO],
      hub: RealtimeHub,
      pollEvery: FiniteDuration = 150.millis
  ): Resource[IO, Ref[IO, Long]] =
    for {
      initial <- Resource.eval(EventRepo.maxSeq.transact(xa))
      cursorRef <- Resource.eval(Ref[IO].of(initial))
      _ <- bridgeLoop(xa, hub, cursorRef, pollEvery).background
    } yield cursorRef
}
