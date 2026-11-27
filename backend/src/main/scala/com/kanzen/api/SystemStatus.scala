package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Authz, Level}
import com.kanzen.config.AppConfig
import com.kanzen.tenant.{TenantPreferences, TenantPreferencesRepo}
import doobie.ConnectionIO
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

/** Live database + runtime system status and durable tenant preferences (replaces hardcoded Settings.tsx mock cards).
  */
object SystemStatus {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class IntegrationItem(
      key: String,
      name: String,
      status: String,
      state: String // "connected" | "local" | "not_configured"
  )

  final case class RuntimeInfo(
      tenantName: String,
      tenantSlug: String,
      environment: String,
      postgresVersion: String,
      schemaVersion: String,
      s3Bucket: String,
      s3Region: String,
      authMode: String
  )

  final case class SecurityInfo(
      authMode: String,
      mfaPolicy: String,
      activeUsers: Long,
      linkedIdentities: Long,
      auditEntries: Long,
      immutableDocuments: Long
  )

  final case class StatusResp(
      integrations: List[IntegrationItem],
      runtime: RuntimeInfo,
      security: SecurityInfo
  )

  final case class PreferencesPatchReq(
      approvalThresholdGbpMinor: Long,
      approvalThresholdSgdMinor: Long,
      displayCurrency: String,
      varianceFlagPct: Int,
      billReminderDays: Int,
      onepasswordVaults: List[String]
  )

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "Only an administrator can view or edit system settings."))
  private def badReq(m: String): (StatusCode, ApiError) =
    (StatusCode.BadRequest, ApiError(400, "bad_request", m))

  private val ALLOWED_CURRENCIES = Set("native", "GBP", "SGD", "USD", "EUR", "CHF")

  def getStatus(xa: Transactor[IO], cfg: Option[AppConfig], devEnabled: Boolean, p: Principal): IO[Out[StatusResp]] = {
    val tid = p.tenantId
    val tx: ConnectionIO[Out[StatusResp]] = Authz.forUser(p.userId, p.role, tid).flatMap { authz =>
      if (!authz.can(Level.Admin, "*")) (Left(forbidden): Out[StatusResp]).pure[ConnectionIO]
      else
        for {
          tenantMeta <- sql"select name, slug from tenants where id = $tid"
            .query[(String, String)]
            .option
            .map(_.getOrElse(("Household", "default")))
          wsOpt <-
            sql"select domain, validated_at is not null from workspace_integrations where tenant_id = $tid and deleted_at is null order by created_at desc limit 1"
              .query[(Option[String], Boolean)]
              .option
          mailboxCount <- sql"select count(*) from mail_inboxes where tenant_id = $tid".query[Long].unique
          calendarCount <- sql"select count(*) from calendar_event_refs where tenant_id = $tid".query[Long].unique
          docCount <- sql"select count(*) from documents where tenant_id = $tid and deleted_at is null"
            .query[Long]
            .unique
          immDocCount <-
            sql"select count(*) from documents where tenant_id = $tid and immutable = true and deleted_at is null"
              .query[Long]
              .unique
          bankAcctCount <- sql"select count(*) from financial_accounts where tenant_id = $tid"
            .query[Long]
            .unique
          bankTxCount <- sql"select count(*) from bank_transactions where tenant_id = $tid".query[Long].unique
          outboxCount <- sql"select count(*) from outbound_emails where tenant_id = $tid".query[Long].unique
          activeUsers <-
            sql"select count(*) from users where tenant_id = $tid and status = 'active' and deleted_at is null"
              .query[Long]
              .unique
          linkedIds <-
            sql"""select count(*) from login_identities li
                  join users u on u.id = li.user_id
                  where li.tenant_id = $tid and u.tenant_id = $tid and u.deleted_at is null""".query[Long].unique
          auditCount <- sql"select count(*) from audit_log_entries where tenant_id = $tid".query[Long].unique
          pgVer <- sql"select current_setting('server_version')".query[String].unique
          flywayVer <-
            sql"select coalesce(max(version), '4.13.0') from flyway_schema_history where success = true"
              .query[String]
              .option
              .map(_.getOrElse("4.13.0"))
          prefs <- TenantPreferencesRepo.get(tid)
        } yield {
          val cognitoLive = cfg.exists(_.cognito.jwksUri.nonEmpty)
          val s3Bucket = cfg.map(_.s3.bucket).getOrElse("kanzen-documents")
          val s3Region = cfg.map(_.s3.region).getOrElse("eu-west-1")
          val s3Local = cfg.forall(_.s3.endpoint.nonEmpty)
          val envName = cfg.map(_.env).getOrElse("local")

          val authModeLabel =
            if (cognitoLive && devEnabled) "AWS Cognito (JWKS) + Demo"
            else if (cognitoLive) "AWS Cognito (JWKS)"
            else "Cognito unconfigured · Local Demo Auth"

          val wsConnected = wsOpt.exists(_._2)
          val wsDomain = wsOpt.flatMap(_._1)

          val integrations = List(
            IntegrationItem(
              "gmail",
              "Google Workspace · Gmail",
              wsDomain match {
                case Some(dom) if wsConnected => s"Connected ($dom) · $mailboxCount operational mailbox(es)"
                case Some(dom) => s"Domain $dom saved · $mailboxCount mailbox(es) · awaiting validation"
                case None => s"Not connected · $mailboxCount local mailbox(es) in database"
              },
              if (wsConnected) "connected" else "not_configured"
            ),
            IntegrationItem(
              "calendar",
              "Google Calendar",
              if (wsConnected) s"Workspace connected · $calendarCount calendar event(s)"
              else s"Native household calendar · $calendarCount event(s) in database",
              if (wsConnected) "connected" else "local"
            ),
            IntegrationItem(
              "s3",
              "Document Evidence Store · S3",
              s"$docCount document(s) stored · bucket '$s3Bucket' (${if (s3Local) "LocalStack" else s3Region})",
              if (s3Local) "local" else "connected"
            ),
            IntegrationItem(
              "banking",
              "Open Banking · AIS",
              if (bankAcctCount > 0 || bankTxCount > 0)
                s"$bankAcctCount account(s) · $bankTxCount transaction(s) in database"
              else "No bank accounts linked yet · CSV import & AIS ready",
              if (bankAcctCount > 0) "local" else "not_configured"
            ),
            IntegrationItem(
              "ses",
              "AWS SES · Outbound Email",
              if (envName == "local") s"Local outbox ($outboxCount email(s) recorded) · SES in prod"
              else s"AWS SES · $outboxCount email(s) queued",
              if (envName == "local") "local" else "connected"
            ),
            IntegrationItem(
              "cognito",
              "AWS Cognito · Identity",
              if (cognitoLive) s"JWKS verified · $activeUsers active user(s), $linkedIds linked identity(ies)"
              else s"$activeUsers active user(s) in workspace · set Cognito pool env to enforce SRP + MFA",
              if (cognitoLive) "connected" else "local"
            ),
            IntegrationItem(
              "onepassword",
              "1Password · Vault References",
              if (prefs.onepasswordVaults.nonEmpty)
                s"Reference-only · ${prefs.onepasswordVaults.size} vault(s): ${prefs.onepasswordVaults.mkString(", ")}"
              else "Reference-only · no vault names configured in Preferences",
              if (prefs.onepasswordVaults.nonEmpty) "connected" else "not_configured"
            )
          )

          val runtime = RuntimeInfo(
            tenantName = tenantMeta._1,
            tenantSlug = tenantMeta._2,
            environment = envName,
            postgresVersion = s"PostgreSQL $pgVer",
            schemaVersion = s"Flyway v$flywayVer",
            s3Bucket = s3Bucket,
            s3Region = if (s3Local) s"$s3Region (LocalStack)" else s3Region,
            authMode = authModeLabel
          )

          val security = SecurityInfo(
            authMode = authModeLabel,
            mfaPolicy = if (cognitoLive) "Enforced via AWS Cognito TOTP" else "Pending AWS Cognito pool (SRP + TOTP)",
            activeUsers = activeUsers,
            linkedIdentities = linkedIds,
            auditEntries = auditCount,
            immutableDocuments = immDocCount
          )

          Right(StatusResp(integrations, runtime, security)): Out[StatusResp]
        }
    }
    tx.transact(xa)
  }

  def getPreferences(xa: Transactor[IO], p: Principal): IO[Out[TenantPreferences]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { authz =>
        if (!authz.can(Level.Read, "*")) (Left(forbidden): Out[TenantPreferences]).pure[ConnectionIO]
        else TenantPreferencesRepo.get(p.tenantId).map(Right(_): Out[TenantPreferences])
      }
      .transact(xa)

  def updatePreferences(xa: Transactor[IO], p: Principal, req: PreferencesPatchReq): IO[Out[TenantPreferences]] = {
    if (req.approvalThresholdGbpMinor < 0 || req.approvalThresholdSgdMinor < 0)
      IO.pure(Left(badReq("approval thresholds must be non-negative")))
    else if (!ALLOWED_CURRENCIES.contains(req.displayCurrency))
      IO.pure(Left(badReq(s"displayCurrency must be one of ${ALLOWED_CURRENCIES.mkString(", ")}")))
    else if (req.varianceFlagPct < 1 || req.varianceFlagPct > 100)
      IO.pure(Left(badReq("varianceFlagPct must be between 1 and 100")))
    else if (req.billReminderDays < 0 || req.billReminderDays > 60)
      IO.pure(Left(badReq("billReminderDays must be between 0 and 60")))
    else {
      val cleanVaults = req.onepasswordVaults.map(_.trim).filter(_.nonEmpty).distinct.take(20)
      val next = TenantPreferences(
        approvalThresholdGbpMinor = req.approvalThresholdGbpMinor,
        approvalThresholdSgdMinor = req.approvalThresholdSgdMinor,
        displayCurrency = req.displayCurrency,
        varianceFlagPct = req.varianceFlagPct,
        billReminderDays = req.billReminderDays,
        onepasswordVaults = cleanVaults
      )
      val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
        if (!authz.can(Level.Admin, "*"))
          MutationBoundary.deny[ApiError, TenantPreferences](
            p,
            "tenant.preferences.update",
            "tenant",
            Some(p.tenantId),
            next.asJson,
            forbidden
          )
        else
          MutationBoundary
            .auditedResult(p, "tenant.preferences.update", "tenant")(
              TenantPreferencesRepo.upsert(p.tenantId, next, p.userId)
            )(
              targetIdOf = _ => Some(p.tenantId),
              detailOf = saved => saved.asJson
            )
            .map(Right(_): Out[TenantPreferences])
      }
      tx.transact(xa)
    }
  }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val statusEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), StatusResp, Any] =
    sttp.tapir.endpoint.get
      .securityIn(bearer)
      .in("api" / "system" / "status")
      .errorOut(err)
      .out(jsonBody[StatusResp])
      .summary("Live database & runtime integration, stack, and security status for the caller's tenant")

  val getPrefsEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), TenantPreferences, Any] =
    sttp.tapir.endpoint.get
      .securityIn(bearer)
      .in("api" / "tenant" / "preferences")
      .errorOut(err)
      .out(jsonBody[TenantPreferences])
      .summary("Read the caller's tenant financial & vault preferences")

  val patchPrefsEndpoint: Endpoint[String, PreferencesPatchReq, (StatusCode, ApiError), TenantPreferences, Any] =
    sttp.tapir.endpoint.patch
      .securityIn(bearer)
      .in("api" / "tenant" / "preferences")
      .in(jsonBody[PreferencesPatchReq])
      .errorOut(err)
      .out(jsonBody[TenantPreferences])
      .summary("Update the caller's tenant financial & vault preferences (Admin; audited)")

  def serverEndpoints(
      a: Auth,
      xa: Transactor[IO],
      cfg: Option[AppConfig] = None,
      devEnabled: Boolean = false
  ): List[ServerEndpoint[Any, IO]] = List(
    statusEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (_: Unit) => getStatus(xa, cfg, devEnabled, p)),
    getPrefsEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => getPreferences(xa, p)),
    patchPrefsEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: PreferencesPatchReq) => updatePreferences(xa, p, r))
  )

  val endpoints: List[AnyEndpoint] = List(statusEndpoint, getPrefsEndpoint, patchPrefsEndpoint)
}
