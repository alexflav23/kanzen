package com.kanzen.people

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

final case class OffboardingItemDraft(
    kind: String,
    title: String,
    targetAssetId: Option[UUID],
    targetTaskId: Option[UUID]
)

/** F10 / Issue #20 — HR domain rules: permit/review expiry windows, leave day calculation & state machine, and
  * offboarding checklist generation & completion guards.
  */
object PeopleService {
  val ValidLeaveTypes: Set[String] = Set("annual", "sick", "compassionate", "unpaid", "other")
  val ValidOffboardingItemKinds: Set[String] =
    Set("access_revoke", "asset_return", "task_handover", "key_return", "final_pay", "custom")

  def expiresWithin(expiry: Option[LocalDate], asOf: LocalDate, days: Int): Boolean =
    expiry.exists(d => !d.isBefore(asOf) && !d.isAfter(asOf.plusDays(days.toLong)))

  def normalizeLeaveAction(action: String): Option[String] =
    action.trim.toLowerCase match {
      case "approve" | "approved" => Some("approved")
      case "reject" | "rejected" => Some("rejected")
      case "cancel" | "cancelled" => Some("cancelled")
      case _ => None
    }

  def computeLeaveDays(
      startDate: LocalDate,
      endDate: LocalDate,
      requestedDays: Option[BigDecimal] = None
  ): Either[String, BigDecimal] =
    if (endDate.isBefore(startDate)) Left("End date must not be before start date.")
    else
      requestedDays match {
        case Some(d) if d <= BigDecimal(0) => Left("Days count must be greater than zero.")
        case Some(d) => Right(d.setScale(2, BigDecimal.RoundingMode.HALF_UP))
        case None =>
          val inclusiveDays = ChronoUnit.DAYS.between(startDate, endDate) + 1L
          Right(BigDecimal(inclusiveDays).setScale(2, BigDecimal.RoundingMode.HALF_UP))
      }

  def validateLeaveTransition(
      currentStatus: String,
      actionOrStatus: String,
      canApprove: Boolean,
      isSelf: Boolean
  ): Either[(Int, String), String] =
    normalizeLeaveAction(actionOrStatus) match {
      case None => Left((400, s"Unsupported leave review action '$actionOrStatus'."))
      case Some("approved") =>
        if (!canApprove) Left((403, "Only a Manager or HR admin can approve leave requests."))
        else if (currentStatus != "pending") Left((409, s"Cannot approve a $currentStatus leave request."))
        else Right("approved")
      case Some("rejected") =>
        if (!canApprove) Left((403, "Only a Manager or HR admin can reject leave requests."))
        else if (currentStatus != "pending") Left((409, s"Cannot reject a $currentStatus leave request."))
        else Right("rejected")
      case Some("cancelled") =>
        if (!canApprove && !isSelf) Left((403, "Not permitted to cancel this leave request."))
        else if (currentStatus != "pending" && currentStatus != "approved")
          Left((409, s"Cannot cancel a $currentStatus leave request."))
        else Right("cancelled")
      case Some(other) => Left((400, s"Unsupported leave status '$other'."))
    }

  def calendarTitleForLeave(personName: String): String =
    s"${personName.trim} · Leave"

  def buildOffboardingChecklist(
      personName: String,
      hasUserAccount: Boolean,
      assetsInCustody: List[(UUID, String)],
      openTasks: List[(UUID, String)],
      customTitles: List[String] = Nil
  ): List[OffboardingItemDraft] = {
    val cleanName = personName.trim
    val assetItems = assetsInCustody.distinctBy(_._1).map { case (assetId, title) =>
      OffboardingItemDraft("asset_return", s"Return asset: $title", Some(assetId), None)
    }
    val taskItems = openTasks.distinctBy(_._1).map { case (taskId, title) =>
      OffboardingItemDraft("task_handover", s"Hand over open task: $title", None, Some(taskId))
    }
    val accessItem = OffboardingItemDraft(
      "access_revoke",
      if (hasUserAccount) s"Revoke Kanzen & workspace login access for $cleanName"
      else s"Revoke alarm codes & property access for $cleanName",
      None,
      None
    )
    val keyItem = OffboardingItemDraft(
      "key_return",
      s"Collect keys, fobs & security passes from $cleanName",
      None,
      None
    )
    val finalPayItem = OffboardingItemDraft(
      "final_pay",
      s"Confirm final pay & accrued leave settlement for $cleanName",
      None,
      None
    )
    val customItems = customTitles
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(t => OffboardingItemDraft("custom", t, None, None))

    assetItems ++ taskItems ++ List(accessItem, keyItem, finalPayItem) ++ customItems
  }

  def validateOffboardingCompletion(
      workflowStatus: String,
      itemCompletedFlags: List[Boolean]
  ): Either[(Int, String), Unit] =
    if (workflowStatus != "in_progress")
      Left((409, s"Offboarding workflow is already $workflowStatus."))
    else if (itemCompletedFlags.exists(!_))
      Left((409, "All offboarding checklist items must be completed before finalizing offboarding."))
    else Right(())
}
