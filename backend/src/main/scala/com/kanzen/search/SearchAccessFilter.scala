package com.kanzen.search

import com.kanzen.auth.Principal
import com.kanzen.authz.{Action, Authorizer, Authz, Level, Scope}
import doobie.ConnectionIO
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

/** Issue #17 — Centralized server-side access-control filter enforced identically across `/api/search` and
  * `/api/nl/query`:
  *   1. Strict `tenant_id == p.tenantId` 2. Zero general-ledger leakage (`gl_*` / `ledger_*` unconditionally blocked)
  *      3. Effective `Principal` (`p.userId`, `p.role`) under impersonation — NEVER `p.impersonatedBy` 4. `Authorizer`
  *      resource read + action scope (`Own`) + per-grant `property_ids` + `user_property_scopes` /
  *      `team_property_scopes` 5. Document/record `visibility` (`principal_private`, `private`, `hr_private`,
  *      `household`) + field-level valuation/HR text stripping.
  */
object SearchAccessFilter {

  val ForbiddenLedgerTypes: Set[String] = Set(
    "gl_account",
    "gl_accounts",
    "gl_transaction",
    "gl_transactions",
    "gl_split",
    "gl_splits",
    "ledger_account",
    "ledger_posting",
    "ledger_posting_group"
  )

  final case class AccessContext(
      principal: Principal,
      authz: Authorizer,
      /** Restricted property set from `user_property_scopes` / `team_property_scopes`, or `None` when unrestricted. */
      userPropertyScopes: Option[Set[UUID]]
  )

  def loadContext(p: Principal): ConnectionIO[AccessContext] =
    for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      directProps <-
        sql"select property_id from user_property_scopes where user_id = ${p.userId} and tenant_id = ${p.tenantId}"
          .query[UUID]
          .to[Set]
      teamProps <-
        sql"""select tps.property_id
              from team_property_scopes tps
              join team_members tm on tm.team_id = tps.team_id and tm.tenant_id = tps.tenant_id
              where tm.user_id = ${p.userId} and tps.tenant_id = ${p.tenantId}"""
          .query[UUID]
          .to[Set]
      combined = directProps ++ teamProps
    } yield AccessContext(p, authz, if (combined.nonEmpty) Some(combined) else None)

  def resourceFor(entityType: String): Option[String] = entityType match {
    case "asset" => Some("asset")
    case "document" => Some("document")
    case "vendor" => Some("vendor")
    case "person" => Some("person")
    case "property" => Some("property")
    case "product" => Some("product")
    case "bill" => Some("bill")
    case "expense" => Some("expense")
    case "budget" => Some("expense")
    case "receipt" => Some("receipt")
    case "task" => Some("task")
    case "maintenance" => Some("maintenance")
    case "list" => Some("list")
    case _ => None
  }

  def routeFor(entityType: String, entityId: UUID, sourceDocumentId: Option[UUID] = None): String =
    entityType match {
      case "asset" => s"/inventory/$entityId"
      case "property" => s"/properties/$entityId"
      case "person" => s"/people/$entityId"
      case "document" => "/documents"
      case "receipt" => if (sourceDocumentId.isDefined) "/documents" else "/finance"
      case "bill" | "expense" | "budget" => "/finance"
      case "task" => "/tasks"
      case "maintenance" => "/maintenance"
      case "list" => "/lists"
      case "vendor" => "/vendors"
      case "product" => "/supplies"
      case _ => "/"
    }

  /** Effective allowed property set for `resource`: `None` means all properties in `tenantId`, `Some(ids)` means
    * strictly restricted to `ids` (may be empty when disjoint!).
    */
  def effectivePropertyAllowlist(ctx: AccessContext, resource: String): Option[Set[UUID]] = {
    val grantScope = ctx.authz.propertyScope(resource)
    (grantScope, ctx.userPropertyScopes) match {
      case (None, None) => None
      case (Some(g), None) => Some(g)
      case (None, Some(u)) => Some(u)
      case (Some(g), Some(u)) => Some(g intersect u)
    }
  }

  def canViewVisibility(ctx: AccessContext, visibility: String, ownerId: Option[UUID]): Boolean = {
    val isPrincipal = ctx.principal.role == "principal"
    visibility.trim.toLowerCase match {
      case "" | "household" | "public" => true
      case "principal_private" => isPrincipal
      case "private" => isPrincipal || ownerId.contains(ctx.principal.userId)
      case "hr_private" => isPrincipal || ctx.authz.can(Level.Admin, "person")
      case _ => isPrincipal
    }
  }

  def canViewCandidate(
      ctx: AccessContext,
      tenantId: UUID,
      entityType: String,
      entityId: UUID,
      ownerId: Option[UUID],
      propertyId: Option[UUID],
      visibility: String
  ): Boolean = {
    if (tenantId != ctx.principal.tenantId) return false
    if (ForbiddenLedgerTypes.contains(entityType.toLowerCase)) return false

    resourceFor(entityType) match {
      case None => false
      case Some(res) =>
        if (!ctx.authz.canRead(res)) false
        else if (!canViewVisibility(ctx, visibility, ownerId)) false
        else {
          val viewAct = Action(res, "view", Level.Read)
          val scopeOk = ctx.authz.scopeFor(viewAct) match {
            case Scope.Own => ownerId.contains(ctx.principal.userId)
            case _ => true
          }
          if (!scopeOk) false
          else {
            val effectivePropId = if (entityType == "property") propertyId.orElse(Some(entityId)) else propertyId
            val grantPropIds = ctx.authz.propertyScope(res)
            val grantOk = grantPropIds match {
              case Some(allowedProps) => effectivePropId.exists(allowedProps.contains)
              case None => true
            }
            val userPropOk = (ctx.userPropertyScopes, effectivePropId) match {
              case (Some(allowedProps), Some(pid)) =>
                allowedProps.contains(pid) && ctx.authz.canInProperty(Level.Read, res, pid)
              case (None, Some(pid)) =>
                ctx.authz.canInProperty(Level.Read, res, pid)
              case _ => true
            }
            grantOk && userPropOk
          }
        }
    }
  }

  /** Strip field-level sensitive snippets (asset valuations for non-valuation readers; HR work-permit/payroll numbers
    * for non-HR-admins) so retrieved passages never leak restricted attributes.
    */
  def sanitizePassage(ctx: AccessContext, entityType: String, text: String): String = {
    var out = text
    if (entityType == "asset" && !ctx.authz.canRead("asset", Some("market_value"))) {
      out = out.replaceAll("(?i)\\s*for\\s+[A-Z]{3}\\s+[0-9,]+(\\.[0-9]+)?", "")
      out = out.replaceAll("(?i)\\([A-Z]{3}\\s+[0-9,]+(\\.[0-9]+)?\\)", "")
    }
    if (entityType == "person" && ctx.principal.role != "principal" && !ctx.authz.can(Level.Admin, "person")) {
      out = out.replaceAll("(?i)\\.\\s*work permit[^.]*", "")
      out = out.replaceAll("(?i)\\.\\s*payroll ref[^.]*", "")
    }
    out.trim
  }
}
