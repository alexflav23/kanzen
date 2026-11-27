package com.kanzen.agent

import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

/** F27 — agent trust routing. Financial/asset-creation categories are LOCKED to review and can never be auto-executed,
  * regardless of the requested routing (SPEC §10.3).
  */
object TrustService {
  val financialCategories: Set[String] = Set("Bill / Invoice", "Receipt", "Asset")
  val lockedActionTypes: Set[String] = Set("create_receipt", "reconcile_bill", "propose_asset")

  def locked(category: String): Boolean = financialCategories.contains(category)

  def lockedAction(actionType: String): Boolean = lockedActionTypes.contains(actionType)

  def effectiveRouting(category: String, requested: String): String =
    if (locked(category)) "review" else requested

  def canAutoExecute(category: String, requestedRouting: String, actionType: Option[String] = None): Boolean =
    !locked(category) && !actionType.exists(lockedAction) && effectiveRouting(category, requestedRouting) == "auto"
}

object TrustRepo {

  /** Set a category's routing within `tenantId`; financial categories are forced to 'review'. */
  def set(category: String, requested: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[String] = {
    val eff = TrustService.effectiveRouting(category, requested)
    val isLocked = TrustService.locked(category)
    sql"""insert into trust_settings (tenant_id, category, routing, locked)
          values ($tenantId, $category, $eff, $isLocked)
          on conflict (tenant_id, category) do update set routing = excluded.routing, locked = excluded.locked
          returning routing""".query[String].unique
  }

  def get(category: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[String]] =
    sql"select routing from trust_settings where category = $category and tenant_id = $tenantId".query[String].option

  def all(tenantId: UUID): ConnectionIO[List[(String, String, Boolean)]] =
    sql"select category, routing, locked from trust_settings where tenant_id = $tenantId order by category"
      .query[(String, String, Boolean)]
      .to[List]

  def all: ConnectionIO[List[(String, String, Boolean)]] = all(Tenant.DefaultId)
}
