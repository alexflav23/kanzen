package com.kanzen.api

import cats.effect.IO
import com.kanzen.obs.Observability
import com.kanzen.s3.ObjectStore
import doobie.util.transactor.Transactor
import io.circe.Json
import org.http4s.HttpRoutes
import org.http4s.circe._
import org.http4s.dsl.io._

/** F00 / #10 admin server (`:29990` local / `:9990` prod) — liveness (`/health`) and dependency readiness (`/ready`).
  */
object Admin {
  def routes: HttpRoutes[IO] = routesWithDeps(None, None)

  def routesWithDeps(xaOpt: Option[Transactor[IO]], storeOpt: Option[ObjectStore]): HttpRoutes[IO] =
    HttpRoutes.of[IO] {
      case GET -> Root / "health" =>
        Ok("ok")
      case GET -> Root / "ready" =>
        (xaOpt, storeOpt) match {
          case (Some(xa), Some(store)) =>
            Observability.checkReadiness(xa, store).flatMap { r =>
              val body = Json.obj(
                "status" -> Json.fromString(if (r.ready) "ready" else "degraded"),
                "db" -> Json.fromBoolean(r.db),
                "s3" -> Json.fromBoolean(r.s3)
              )
              if (r.ready) Ok(body) else ServiceUnavailable(body)
            }
          case _ =>
            Ok(Json.obj("status" -> Json.fromString("ready")))
        }
    }
}
