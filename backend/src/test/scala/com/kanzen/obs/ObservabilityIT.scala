package com.kanzen.obs

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.api.Admin
import com.kanzen.config.{AppConfig, CognitoConfig, DbConfig, S3Config}
import com.kanzen.db.TestDb
import com.kanzen.s3.ObjectStore
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import org.http4s._
import org.http4s.dsl.io._
import org.http4s.implicits._
import org.typelevel.ci.CIString
import org.typelevel.log4cats.slf4j.Slf4jFactory
import weaver.IOSuite

/** Issue #10 — Production observability & security hardening integration suite:
  *   - `/ready` verifies PostgreSQL + S3 dependencies (`200` healthy vs `503` when S3 fails)
  *   - `/metrics` exposes HTTP, DB, queue backlogs, S3, and backup Prometheus metrics
  *   - Correlation middleware echoes `X-Request-Id` and redacts secret query params
  *   - Production CORS restricts origins to `corsAllowedOrigins`
  *   - Production safety guard blocks `KANZEN_DEMO_MODE=true` in `prod` and deactivates `@kanzen.local` users.
  */
object ObservabilityIT extends IOSuite {
  type Res = Transactor[IO]
  override def sharedResource = TestDb.transactor

  private val log = Slf4jFactory.create[IO].getLogger

  private val brokenStore: ObjectStore = new ObjectStore {
    def put(key: String, contentType: String, bytes: Array[Byte]): IO[Unit] =
      IO.raiseError(new RuntimeException("S3 down"))
    def get(key: String): IO[Option[Array[Byte]]] = IO.raiseError(new RuntimeException("S3 down"))
    def getObject(key: String): IO[Option[(String, Array[Byte])]] = IO.raiseError(new RuntimeException("S3 down"))
    def exists(key: String): IO[Boolean] = IO.raiseError(new RuntimeException("S3 down"))
    def presignGet(key: String, ttlSeconds: Int): IO[String] = IO.raiseError(new RuntimeException("S3 down"))
  }

  test("/ready returns 200 when DB + S3 are healthy and 503 when S3 is degraded (#10)") { xa =>
    for {
      healthyStore <- ObjectStore.inMemory
      okResp <- Admin.routesWithDeps(Some(xa), Some(healthyStore)).orNotFound.run(Request[IO](Method.GET, uri"/ready"))
      badResp <- Admin.routesWithDeps(Some(xa), Some(brokenStore)).orNotFound.run(Request[IO](Method.GET, uri"/ready"))
      badBody <- badResp.as[String]
    } yield expect(okResp.status == Status.Ok) and
      expect(badResp.status == Status.ServiceUnavailable) and
      expect(badBody.contains("\"s3\":false"))
  }

  test(
    "/metrics renders Prometheus series for HTTP, DB, queues, S3, and backups, and middleware echoes X-Request-Id (#10)"
  ) { xa =>
    val inner = HttpRoutes.of[IO] { case GET -> Root / "ping" => Ok("pong") }.orNotFound
    val wrapped = Observability.httpMiddleware(log)(inner)
    for {
      st <- ObjectStore.inMemory
      _ <- st.put("obs/k1", "text/plain", "hello".getBytes("UTF-8"))
      _ = Observability.recordS3("put", ok = true)
      _ = Observability.recordBackup("export", ok = true)
      pingResp <- wrapped.run(
        Request[IO](Method.GET, uri"/ping?sig=secret-hmac&page=1")
          .putHeaders(Header.Raw(Observability.RequestIdHeader, "req-test-42"))
      )
      redacted = Observability.redactPathAndQuery(uri"/api/blobs/abc?sig=super-secret&ttl=60")
      metricsResp <- Observability
        .metricsRoutes(Some(xa), Some(st))
        .orNotFound
        .run(Request[IO](Method.GET, uri"/metrics"))
      promText <- metricsResp.as[String]
    } yield expect(pingResp.headers.get(Observability.RequestIdHeader).exists(_.head.value == "req-test-42")) and
      expect(redacted == "/api/blobs/abc?sig=[REDACTED]&ttl=60") and
      expect(metricsResp.status == Status.Ok) and
      expect(promText.contains("kanzen_readiness_status 1")) and
      expect(promText.contains("kanzen_http_requests_total")) and
      expect(promText.contains("kanzen_s3_operations_total")) and
      expect(promText.contains("kanzen_backup_jobs_total")) and
      expect(promText.contains("kanzen_queue_backlog_rows{queue=\"outbox\"}"))
  }

  test("production CORS permits only configured origins and blocks untrusted origins (#10)") { _ =>
    val cfg = AppConfig(
      env = "prod",
      port = 8080,
      adminPort = 9990,
      metricsPort = 9464,
      publicBaseUrl = "https://api.kanzen.family",
      blobSecret = "s",
      db = DbConfig("jdbc:postgresql://localhost/k", "u", "p"),
      cognito = CognitoConfig("", "", ""),
      s3 = S3Config("b", "", "eu-west-1", "", ""),
      corsAllowedOrigins = List("https://kanzen.family")
    )
    val app = Observability.corsMiddleware(cfg)(HttpRoutes.of[IO] { case GET -> Root / "data" => Ok("ok") }.orNotFound)
    for {
      allowed <- app.run(
        Request[IO](Method.GET, uri"/data").putHeaders(Header.Raw(CIString("Origin"), "https://kanzen.family"))
      )
      blocked <- app.run(
        Request[IO](Method.GET, uri"/data").putHeaders(Header.Raw(CIString("Origin"), "https://evil.example.com"))
      )
    } yield expect(
      allowed.headers.get(CIString("Access-Control-Allow-Origin")).exists(_.head.value == "https://kanzen.family")
    ) and
      expect(blocked.headers.get(CIString("Access-Control-Allow-Origin")).isEmpty)
  }

  test(
    "production demo-mode guard rejects KANZEN_DEMO_MODE=true in prod and deactivates @kanzen.local accounts (#10)"
  ) { xa =>
    val slug = s"prod-guard-${java.util.UUID.randomUUID().toString.take(8)}"
    val demoEmail = s"temp-demo-$slug@kanzen.local"
    for {
      flagErr <- Observability.enforceProdSafety("prod", Some("true"), None).attempt
      tid <- com.kanzen.tenant.TenantRepo.create(slug, "Prod Guard Tenant").transact(xa)
      uid <- sql"""insert into users (display_name, email, role, status, tenant_id)
                     values ('Temp Demo', $demoEmail, 'staff', 'active', $tid) returning id"""
        .query[java.util.UUID]
        .unique
        .transact(xa)
      // Only test deactivation on our temp row? Wait: enforceProdSafety deactivates all @kanzen.local rows, so restore seeded ones right after!
      seededActive <-
        sql"select id from users where email in ('flavian@kanzen.local','lorna@kanzen.local','marcia@kanzen.local','siti@kanzen.local') and status = 'active'"
          .query[java.util.UUID]
          .to[List]
          .transact(xa)
      _ <- Observability.enforceProdSafety("prod", None, Some(xa))
      tempStatus <- sql"select status from users where id = $uid".query[String].unique.transact(xa)
      _ <- seededActive
        .foldLeft(doobie.free.connection.unit)((acc, id) =>
          acc *> sql"update users set status = 'active' where id = $id".update.run.void
        )
        .transact(xa)
    } yield expect(flagErr.isLeft) and expect(tempStatus == "deactivated")
  }
}
