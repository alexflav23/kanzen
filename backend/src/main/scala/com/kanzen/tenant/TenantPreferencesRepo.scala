package com.kanzen.tenant

import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

final case class TenantPreferences(
    approvalThresholdGbpMinor: Long,
    approvalThresholdSgdMinor: Long,
    displayCurrency: String,
    varianceFlagPct: Int,
    billReminderDays: Int,
    onepasswordVaults: List[String]
)

object TenantPreferencesRepo {
  val Default: TenantPreferences = TenantPreferences(
    approvalThresholdGbpMinor = 150000L,
    approvalThresholdSgdMinor = 250000L,
    displayCurrency = "native",
    varianceFlagPct = 15,
    billReminderDays = 5,
    onepasswordVaults = Nil
  )

  def get(tenantId: UUID): ConnectionIO[TenantPreferences] =
    sql"""select approval_threshold_gbp_minor, approval_threshold_sgd_minor,
                 display_currency, variance_flag_pct, bill_reminder_days, onepassword_vaults
          from tenant_preferences
          where tenant_id = $tenantId"""
      .query[TenantPreferences]
      .option
      .map(_.getOrElse(Default))

  def upsert(tenantId: UUID, prefs: TenantPreferences, actorId: UUID): ConnectionIO[TenantPreferences] =
    sql"""insert into tenant_preferences (
            tenant_id, approval_threshold_gbp_minor, approval_threshold_sgd_minor,
            display_currency, variance_flag_pct, bill_reminder_days, onepassword_vaults,
            updated_at, updated_by
          ) values (
            $tenantId, ${prefs.approvalThresholdGbpMinor}, ${prefs.approvalThresholdSgdMinor},
            ${prefs.displayCurrency}, ${prefs.varianceFlagPct}, ${prefs.billReminderDays}, ${prefs.onepasswordVaults},
            now(), $actorId
          )
          on conflict (tenant_id) do update set
            approval_threshold_gbp_minor = excluded.approval_threshold_gbp_minor,
            approval_threshold_sgd_minor = excluded.approval_threshold_sgd_minor,
            display_currency = excluded.display_currency,
            variance_flag_pct = excluded.variance_flag_pct,
            bill_reminder_days = excluded.bill_reminder_days,
            onepassword_vaults = excluded.onepassword_vaults,
            updated_at = now(),
            updated_by = excluded.updated_by
          returning approval_threshold_gbp_minor, approval_threshold_sgd_minor,
                    display_currency, variance_flag_pct, bill_reminder_days, onepassword_vaults"""
      .query[TenantPreferences]
      .unique
}
