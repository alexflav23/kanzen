package com.kanzen.obs

import cats.data.{Kleisli, OptionT}
import cats.effect.IO
import cats.syntax.all._
import com.kanzen.config.AppConfig
import com.kanzen.s3.ObjectStore
import doobie.implicits._
import doobie.util.transactor.Transactor
import org.http4s._
import org.http4s.dsl.io._
import org.http4s.headers.`Content-Type`
import org.http4s.server.middleware.CORS
import org.typelevel.ci.CIString
import org.typelevel.log4cats.Logger

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong, DoubleAdder, LongAdder}
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/** Issue #10 — Production observability & security hardening:
  *   1. Thread-safe Prometheus exposition (`:29464 /metrics` locally, `:9464 /metrics` in prod) covering HTTP
  *      throughput/5xx/latency histograms, DB readiness latency, async queue backlogs, S3 object store ops, and backup
  *      freshness/outcomes. 2. Tenant-safe `X-Request-Id` correlation logging middleware that redacts sensitive query
  *      params and never logs Authorization/Cookie headers. 3. Restricted production CORS allowlist
  *      (`CORS_ALLOWED_ORIGINS` / `kanzen.cors.allowed-origins`). 4. Production demo-seed / demo-auth safety guard
  *      (`KANZEN_ENV=prod` refuses `KANZEN_DEMO_MODE=true` and deactivates any `@kanzen.local` demo accounts).
  */
object Observability {

  val RequestIdHeader: CIString = CIString("X-Request-Id")

  private val LatencyBuckets: Vector[Double] = Vector(0.01, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0)

  private val httpTotals = new ConcurrentHashMap[(String, String), LongAdder]()
  private val httpBucketCounts = LatencyBuckets.map(_ => new LongAdder())
  private val httpInfCount = new LongAdder()
  private val httpDurationSum = new DoubleAdder()
  private val httpDurationCount = new LongAdder()

  private val s3Totals = new ConcurrentHashMap[(String, String), LongAdder]()
  private val backupTotals = new ConcurrentHashMap[(String, String), LongAdder]()
  private val deliveryTotals = new ConcurrentHashMap[(String, String), LongAdder]()
  private val lastBackupSuccessEpochSec = new AtomicLong(0L)
  private val readinessGauge = new AtomicInteger(1)
  private val lastDbCheckMicros = new AtomicLong(0L)

  private def inc[K](map: ConcurrentHashMap[K, LongAdder], key: K): Unit =
    map.computeIfAbsent(key, _ => new LongAdder()).increment()

  def recordHttp(method: String, status: Int, durationSec: Double): Unit = {
    val cls = s"${status / 100}xx"
    inc(httpTotals, (method, cls))
    LatencyBuckets.zipWithIndex.foreach { case (le, idx) =>
      if (durationSec <= le) httpBucketCounts(idx).increment()
    }
    httpInfCount.increment()
    httpDurationSum.add(durationSec)
    httpDurationCount.increment()
  }

  def recordS3(op: String, ok: Boolean): Unit =
    inc(s3Totals, (op, if (ok) "ok" else "error"))

  def recordBackup(mode: String, ok: Boolean): Unit = {
    inc(backupTotals, (mode, if (ok) "ok" else "error"))
    if (ok && mode == "export") {
      lastBackupSuccessEpochSec.set(System.currentTimeMillis() / 1000L)
    }
  }

  /** Issue #15 — Outbound email/push transport attempt telemetry (`sent`, `retry`, `dead_letter`). */
  def recordDelivery(channel: String, outcome: String): Unit =
    inc(deliveryTotals, (channel, outcome))

  def setReadiness(ready: Boolean, dbCheckSec: Double): Unit = {
    readinessGauge.set(if (ready) 1 else 0)
    lastDbCheckMicros.set((dbCheckSec * 1e6).toLong)
  }

  final case class ReadinessReport(ready: Boolean, db: Boolean, s3: Boolean, dbDurationSec: Double)

  def checkReadiness(xa: Transactor[IO], store: ObjectStore): IO[ReadinessReport] = {
    val dbProbe = IO.monotonic.flatMap { t0 =>
      sql"select 1"
        .query[Int]
        .unique
        .transact(xa)
        .timeout(3.seconds)
        .attempt
        .flatMap { res =>
          IO.monotonic.map(t1 => (res.isRight, (t1 - t0).toNanos / 1e9))
        }
    }
    val s3Probe = store.exists("__kanzen_readiness_probe__").timeout(3.seconds).attempt.map(_.isRight)
    (dbProbe, s3Probe).parMapN { case ((dbOk, dbSec), s3Ok) =>
      val ok = dbOk && s3Ok
      setReadiness(ok, dbSec)
      ReadinessReport(ok, dbOk, s3Ok, dbSec)
    }
  }

  def sampleQueueBacklogs(xa: Transactor[IO]): IO[Map[String, Long]] = {
    val q = for {
      outbox <- sql"select count(*) from event_outbox where published_at is null".query[Long].unique
      emails <- sql"select count(*) from outbound_emails where status in ('pending', 'retrying')".query[Long].unique
      emailDlq <- sql"select count(*) from outbound_emails where status = 'dead_letter'".query[Long].unique
      cal <- sql"select count(*) from calendar_sync_queue where status in ('pending', 'failed')".query[Long].unique
      gmail <- sql"select count(*) from gmail_send_queue where status in ('pending', 'failed')".query[Long].unique
      notifs <- sql"select count(*) from notifications where read_at is null".query[Long].unique
      pushDlq <- sql"select count(*) from notifications where push_status = 'dead_letter'".query[Long].unique
    } yield Map(
      "outbox" -> outbox,
      "email_outbox" -> emails,
      "email_dlq" -> emailDlq,
      "calendar_sync_queue" -> cal,
      "gmail_send_queue" -> gmail,
      "notifications_unread" -> notifs,
      "push_dlq" -> pushDlq
    )
    q.transact(xa).timeout(3.seconds).handleError(_ => Map.empty[String, Long])
  }

  def renderPrometheus(xaOpt: Option[Transactor[IO]], storeOpt: Option[ObjectStore]): IO[String] = {
    val liveProbes: IO[Map[String, Long]] = (xaOpt, storeOpt) match {
      case (Some(xa), Some(st)) => checkReadiness(xa, st) *> sampleQueueBacklogs(xa)
      case (Some(xa), None) => sampleQueueBacklogs(xa)
      case _ => IO.pure(Map.empty)
    }
    liveProbes.map { queues =>
      val sb = new StringBuilder(2048)
      sb.append("# HELP kanzen_readiness_status 1 when PostgreSQL and S3 dependencies are healthy, 0 otherwise.\n")
      sb.append("# TYPE kanzen_readiness_status gauge\n")
      sb.append(s"kanzen_readiness_status ${readinessGauge.get()}\n")

      sb.append("# HELP kanzen_db_check_duration_seconds Latest PostgreSQL readiness query latency in seconds.\n")
      sb.append("# TYPE kanzen_db_check_duration_seconds gauge\n")
      sb.append(f"kanzen_db_check_duration_seconds ${lastDbCheckMicros.get() / 1e6}%.6f\n")

      sb.append("# HELP kanzen_http_requests_total HTTP requests served partitioned by method and status class.\n")
      sb.append("# TYPE kanzen_http_requests_total counter\n")
      httpTotals.entrySet().asScala.toList.sortBy(e => (e.getKey._1, e.getKey._2)).foreach { e =>
        val (method, cls) = e.getKey
        sb.append(s"""kanzen_http_requests_total{method="$method",status_class="$cls"} ${e.getValue.sum()}\n""")
      }

      sb.append("# HELP kanzen_http_request_duration_seconds HTTP request latency histogram.\n")
      sb.append("# TYPE kanzen_http_request_duration_seconds histogram\n")
      LatencyBuckets.zipWithIndex.foreach { case (le, idx) =>
        sb.append(s"""kanzen_http_request_duration_seconds_bucket{le="$le"} ${httpBucketCounts(idx).sum()}\n""")
      }
      sb.append(s"""kanzen_http_request_duration_seconds_bucket{le="+Inf"} ${httpInfCount.sum()}\n""")
      sb.append(f"kanzen_http_request_duration_seconds_sum ${httpDurationSum.sum()}%.6f\n")
      sb.append(s"kanzen_http_request_duration_seconds_count ${httpDurationCount.sum()}\n")

      sb.append("# HELP kanzen_s3_operations_total S3 object storage operations by op and outcome.\n")
      sb.append("# TYPE kanzen_s3_operations_total counter\n")
      s3Totals.entrySet().asScala.toList.sortBy(e => (e.getKey._1, e.getKey._2)).foreach { e =>
        val (op, outcome) = e.getKey
        sb.append(s"""kanzen_s3_operations_total{op="$op",outcome="$outcome"} ${e.getValue.sum()}\n""")
      }

      sb.append("# HELP kanzen_backup_jobs_total Tenant backup and restore jobs by mode and outcome.\n")
      sb.append("# TYPE kanzen_backup_jobs_total counter\n")
      backupTotals.entrySet().asScala.toList.sortBy(e => (e.getKey._1, e.getKey._2)).foreach { e =>
        val (mode, outcome) = e.getKey
        sb.append(s"""kanzen_backup_jobs_total{mode="$mode",outcome="$outcome"} ${e.getValue.sum()}\n""")
      }

      sb.append(
        "# HELP kanzen_backup_last_success_timestamp_seconds Unix timestamp of most recent completed export.\n"
      )
      sb.append("# TYPE kanzen_backup_last_success_timestamp_seconds gauge\n")
      sb.append(s"kanzen_backup_last_success_timestamp_seconds ${lastBackupSuccessEpochSec.get()}\n")

      sb.append("# HELP kanzen_delivery_attempts_total Outbound email and push delivery attempts by outcome.\n")
      sb.append("# TYPE kanzen_delivery_attempts_total counter\n")
      deliveryTotals.entrySet().asScala.toList.sortBy(e => (e.getKey._1, e.getKey._2)).foreach { e =>
        val (channel, outcome) = e.getKey
        sb.append(s"""kanzen_delivery_attempts_total{channel="$channel",outcome="$outcome"} ${e.getValue.sum()}\n""")
      }

      sb.append("# HELP kanzen_queue_backlog_rows Pending or failed rows in durable PostgreSQL queues.\n")
      sb.append("# TYPE kanzen_queue_backlog_rows gauge\n")
      queues.toList.sortBy(_._1).foreach { case (qName, count) =>
        sb.append(s"""kanzen_queue_backlog_rows{queue="$qName"} $count\n""")
      }

      sb.toString()
    }
  }

  def metricsRoutes(xaOpt: Option[Transactor[IO]] = None, storeOpt: Option[ObjectStore] = None): HttpRoutes[IO] =
    HttpRoutes.of[IO] { case GET -> Root / "metrics" =>
      renderPrometheus(xaOpt, storeOpt).flatMap { body =>
        Ok(body).map(
          _.putHeaders(
            `Content-Type`(MediaType.text.plain, Charset.`UTF-8`)
          )
        )
      }
    }

  private val validCorrelationPattern = "^[A-Za-z0-9._:-]{1,128}$".r

  def extractOrMintCorrelationId(req: Request[IO]): String =
    req.headers
      .get(RequestIdHeader)
      .map(_.head.value.trim)
      .filter(v => validCorrelationPattern.matches(v))
      .getOrElse(UUID.randomUUID().toString)

  /** Redacts sensitive query params (`sig`, `token`, `code`) and never logs Authorization/Cookie headers (#10 AC2). */
  def redactPathAndQuery(uri: Uri): String = {
    val path = uri.path.renderString
    if (uri.query.isEmpty) path
    else {
      val safeParams = uri.query.pairs.map {
        case (k, Some(_)) if Set("sig", "token", "code", "secret", "passphrase").contains(k.toLowerCase) =>
          s"$k=[REDACTED]"
        case (k, Some(v)) => s"$k=$v"
        case (k, None) => k
      }
      s"$path?${safeParams.mkString("&")}"
    }
  }

  def httpMiddleware(log: Logger[IO])(app: HttpApp[IO]): HttpApp[IO] =
    Kleisli { req =>
      val cid = extractOrMintCorrelationId(req)
      val safeTarget = redactPathAndQuery(req.uri)
      for {
        t0 <- IO.monotonic
        resp <- app
          .run(req.putHeaders(Header.Raw(RequestIdHeader, cid)))
          .handleErrorWith { err =>
            IO.monotonic.flatMap { t1 =>
              val sec = (t1 - t0).toNanos / 1e9
              recordHttp(req.method.name, 500, sec)
              log.error(err)(
                s"correlation_id=$cid method=${req.method.name} path=$safeTarget status=500 duration_ms=${(sec * 1000).round}"
              ) *> IO.raiseError(err)
            }
          }
        t1 <- IO.monotonic
        sec = (t1 - t0).toNanos / 1e9
        _ = recordHttp(req.method.name, resp.status.code, sec)
        _ <-
          if (safeTarget == "/api/health" || safeTarget == "/health" || safeTarget == "/ready") IO.unit
          else
            log.info(
              s"correlation_id=$cid method=${req.method.name} path=$safeTarget status=${resp.status.code} duration_ms=${(sec * 1000).round}"
            )
      } yield resp.putHeaders(Header.Raw(RequestIdHeader, cid))
    }

  /** Restricted CORS in non-local environments (#10 AC4): only configured origins are permitted outside `local`. */
  def corsMiddleware(cfg: AppConfig)(app: HttpApp[IO]): HttpApp[IO] = {
    val origins = cfg.corsAllowedOrigins.map(_.trim.stripSuffix("/")).filter(_.nonEmpty).toSet
    if (origins.isEmpty && cfg.env == "local") {
      CORS.policy.withAllowOriginAll
        .withExposeHeadersIn(Set(RequestIdHeader))
        .apply(app)
    } else {
      CORS.policy
        .withAllowOriginHost { host =>
          val rendered =
            host.port.fold(s"${host.scheme.value}://${host.host.value}")(p =>
              s"${host.scheme.value}://${host.host.value}:$p"
            )
          origins.contains(rendered)
        }
        .withAllowCredentials(true)
        .withExposeHeadersIn(Set(RequestIdHeader))
        .apply(app)
    }
  }

  /** Production demo-seed & demo-auth guard (#10 AC5): refuses `KANZEN_DEMO_MODE=true` in `prod` and deactivates any
    * `@kanzen.local` demo accounts so sample credentials can never authenticate in production.
    */
  def enforceProdSafety(env: String, demoModeEnv: Option[String], xaOpt: Option[Transactor[IO]] = None): IO[Unit] =
    if (env != "prod") IO.unit
    else if (demoModeEnv.contains("true"))
      IO.raiseError(
        new IllegalStateException("Security guard (#10): KANZEN_DEMO_MODE=true is forbidden when KANZEN_ENV=prod")
      )
    else
      xaOpt.traverse_ { xa =>
        sql"update users set status = 'deactivated' where lower(email) like '%@kanzen.local' and status <> 'deactivated'".update.run
          .transact(xa)
          .void
      }

  val _unusedOptionT: OptionT.type = OptionT
}
