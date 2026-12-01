package com.kanzen

import cats.effect.{IO, IOApp}
import cats.syntax.all._
import com.comcast.ip4s._
import com.kanzen.api.{Admin, Api}
import com.kanzen.auth.{Auth, DevAuth, HttpJwks, Jwks}
import com.kanzen.calendar.CalendarSyncWorker
import com.kanzen.config.AppConfig
import com.kanzen.db.Database
import com.kanzen.events.{Consumers, Relay}
import com.kanzen.identity.Principals
import com.kanzen.obs.Observability
import com.kanzen.realtime.RealtimeHub
import com.kanzen.s3.{ObjectStore, S3ObjectStore}
import doobie.util.transactor.Transactor
import org.http4s.HttpApp
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.implicits._
import org.http4s.server.websocket.WebSocketBuilder2
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.log4cats.slf4j.Slf4jFactory

import scala.concurrent.duration._

/** F00 / #10 — Backend entrypoint:
  *   - Validates config, enforces production demo-mode safety (`#10`), runs Flyway migrations
  *   - Starts API server (`:28080` / `:8080`), Admin liveness/readiness server (`:29990` / `:9990`), and Prometheus
  *     metrics server (`:29464` / `:9464`)
  *   - Wraps HTTP traffic with correlation IDs (`X-Request-Id`), redacted structured logs, and restricted CORS.
  */
object Main extends IOApp.Simple {
  implicit val loggerFactory: LoggerFactory[IO] = Slf4jFactory.create[IO]
  private val log = loggerFactory.getLogger

  private def primaryApp(
      auth: Auth,
      xa: Transactor[IO],
      store: ObjectStore,
      blobSecret: String,
      dev: Option[DevAuth],
      hub: RealtimeHub,
      wsb: WebSocketBuilder2[IO],
      cfg: AppConfig
  ): HttpApp[IO] =
    Observability.httpMiddleware(log)(
      Observability.corsMiddleware(cfg)(
        Api.routes(auth, xa, store, blobSecret, dev, hub, wsb, Some(cfg)).orNotFound
      )
    )

  private def server(h: Host, p: Port, app: HttpApp[IO]) =
    EmberServerBuilder.default[IO].withHost(h).withPort(p).withHttpApp(app).build

  private def wsServer(h: Host, p: Port, appOf: WebSocketBuilder2[IO] => HttpApp[IO]) =
    EmberServerBuilder.default[IO].withHost(h).withPort(p).withHttpWebSocketApp(appOf).build

  def run: IO[Unit] =
    AppConfig.load() match {
      case Left(errors) =>
        IO.raiseError(new RuntimeException(s"Config errors:\n - ${errors.mkString("\n - ")}"))
      case Right(cfg) =>
        for {
          _ <- log.info(s"Kanzen booting (env=${cfg.env})")
          _ <- Observability.enforceProdSafety(cfg.env, sys.env.get("KANZEN_DEMO_MODE"))
          n <- Database.runMigrations(cfg.db.url, cfg.db.user, cfg.db.password)
          _ <- log.info(s"Flyway: $n migration(s) applied")
          bootEnv <- IO.blocking(com.kanzen.api.OAuthBroker.readEnv())
          cognitoIssuer = Option(cfg.cognito.issuer)
            .filter(_.nonEmpty)
            .orElse(bootEnv.get("COGNITO_ISSUER").map(_.trim).filter(_.nonEmpty))
            .getOrElse("")
          cognitoAudience = Option(cfg.cognito.audience)
            .filter(_.nonEmpty)
            .orElse(bootEnv.get("COGNITO_AUDIENCE").map(_.trim).filter(_.nonEmpty))
            .orElse(bootEnv.get("COGNITO_CLIENT_ID").map(_.trim).filter(_.nonEmpty))
            .getOrElse("")
          cognitoJwksUri = Option(cfg.cognito.jwksUri)
            .filter(_.nonEmpty)
            .orElse(bootEnv.get("COGNITO_JWKS_URI").map(_.trim).filter(_.nonEmpty))
            .getOrElse("")
          primaryDevAudience = cognitoAudience.split(',').map(_.trim).find(_.nonEmpty).getOrElse("")
          demoEnabled = cfg.env != "prod" && (cfg.env == "local" || sys.env.get("KANZEN_DEMO_MODE").contains("true"))
          dev <-
            if (demoEnabled)
              DevAuth.generate(cognitoIssuer, primaryDevAudience).map(Some(_))
            else IO.pure(None)
          _ <- dev.traverse_(_ => log.warn("DEMO AUTH ENABLED — POST /api/dev/token mints demo JWTs"))
          cognitoJwks <-
            if (cognitoJwksUri.nonEmpty)
              log.info(s"Cognito JWKS: $cognitoJwksUri") *> HttpJwks.http(cognitoJwksUri).widen[Jwks]
            else IO.pure(Jwks.empty)
          googleJwks <- HttpJwks.http("https://www.googleapis.com/oauth2/v3/certs").widen[Jwks]
          appleJwks <- HttpJwks.http("https://appleid.apple.com/auth/keys").widen[Jwks]
          federatedJwks = Jwks.orElse(cognitoJwks, Jwks.orElse(googleJwks, appleJwks))
          jwks = dev.fold(federatedJwks)(d => Jwks.orElse(federatedJwks, d.jwks))
          p <- Port.fromInt(cfg.port).liftTo[IO](new RuntimeException(s"bad port ${cfg.port}"))
          a <- Port.fromInt(cfg.adminPort).liftTo[IO](new RuntimeException(s"bad admin port ${cfg.adminPort}"))
          m <- Port.fromInt(cfg.metricsPort).liftTo[IO](new RuntimeException(s"bad metrics port ${cfg.metricsPort}"))
          blobSecret = cfg.blobSecret
          _ <- log.info(s"Object store: S3 bucket '${cfg.s3.bucket}'${cfg.s3.endpoint match {
              case "" => " (AWS DefaultCredentialsProvider)"; case e => s" @ $e"
            }}")
          _ <- log.info(
            s"Serving api :${cfg.port} (/api,/docs) · admin :${cfg.adminPort} (/health,/ready) · metrics :${cfg.metricsPort} (/metrics)"
          )
          _ <- S3ObjectStore
            .resource(
              cfg.publicBaseUrl,
              blobSecret,
              cfg.s3.region,
              Some(cfg.s3.endpoint),
              cfg.s3.bucket,
              cfg.s3.accessKey,
              cfg.s3.secretKey
            )
            .use { store =>
              Database.transactor(cfg.db.url, cfg.db.user, cfg.db.password).use { xa =>
                Observability.enforceProdSafety(cfg.env, sys.env.get("KANZEN_DEMO_MODE"), Some(xa)) *>
                  RealtimeHub.create.flatMap { hub =>
                    val effectiveIssuer =
                      if (cognitoIssuer.nonEmpty)
                        s"$cognitoIssuer,https://accounts.google.com,accounts.google.com,https://appleid.apple.com"
                      else ""
                    val auth = Auth(
                      jwks,
                      effectiveIssuer,
                      cognitoAudience,
                      Principals.resolver(xa),
                      com.kanzen.api.OAuthBroker.dynamicAudiences
                    )
                    val servers = (
                      wsServer(host"0.0.0.0", p, wsb => primaryApp(auth, xa, store, blobSecret, dev, hub, wsb, cfg)),
                      server(host"0.0.0.0", a, Admin.routesWithDeps(Some(xa), Some(store)).orNotFound),
                      server(host"0.0.0.0", m, Observability.metricsRoutes(Some(xa), Some(store)).orNotFound)
                    ).tupled.useForever
                    val relay = log.info("F34 event relay started") *>
                      Relay.run(xa, Consumers.sandbox, 300.millis, hub.publish)
                    val rtBridge =
                      log.info("F48/#15 cross-instance realtime bridge started") *>
                        com.kanzen.realtime.CrossInstanceRealtimeBridge.run(xa, hub)
                    val reconcile =
                      log.info("NL-2/#17 RAG index reconcile started") *>
                        com.kanzen.index.IndexReconcile.loopWithStore(xa, Some(store))
                    val calendarSync =
                      log.info("F07 calendar-sync worker started") *>
                        CalendarSyncWorker.run(
                          xa,
                          new com.kanzen.calendar.StubCalendarSync(new com.kanzen.workspace.StubWorkspaceAuth(xa))
                        )
                    val emailTransport = com.kanzen.mail.SesEmailTransport.fromEnvOrStub
                    val pushTransport = com.kanzen.notify.HttpPushTransport.fromEnvOrStub(xa)
                    val mailDelivery =
                      log.info("F46/#15 mail-delivery worker started") *>
                        com.kanzen.mail.MailDeliveryWorker.run(xa, emailTransport)
                    val gmailSend =
                      log.info("W9.4 gmail-send worker started") *>
                        com.kanzen.inbox.GmailSendWorker
                          .run(xa, new com.kanzen.inbox.StubGmailSender(new com.kanzen.workspace.StubWorkspaceAuth(xa)))
                    val pushDelivery =
                      log.info("F34/#15 push-delivery worker started") *>
                        com.kanzen.notify.PushDeliveryWorker.run(xa, pushTransport)
                    val deferredRelease =
                      log.info("F34/#36 quiet-hours deferred-notification worker started") *>
                        com.kanzen.notify.DeferredNotificationWorker.run(xa, emailTransport, pushTransport)
                    val thumbBackfill =
                      log.info("W9.4b-iii/#28 image-variant backfill pass started") *>
                        com.kanzen.media.ThumbnailBackfill
                          .run(xa, store, limit = 50)
                          .attempt
                          .flatMap {
                            case Right(sum) =>
                              log.info(
                                s"W9.4b-iii/#28 image-variant backfill completed (ready=${sum.ready}, failed=${sum.failed})"
                              )
                            case Left(err) =>
                              log.warn(err)("W9.4b-iii/#28 image-variant backfill encountered an error")
                          }
                    val workers = IO.both(
                      thumbBackfill *> rtBridge,
                      IO.both(
                        calendarSync,
                        IO.both(mailDelivery, IO.both(gmailSend, IO.both(pushDelivery, deferredRelease)))
                      )
                    )
                    IO.both(servers, IO.both(relay, IO.both(reconcile, workers))).void
                  }
              }
            }
        } yield ()
    }
}
