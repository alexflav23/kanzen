package com.kanzen.people

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDate
import java.util.UUID

/** F10 / Issue #20 unit tests (FreeSpec): permit expiry window, leave day & transition rules, and offboarding checklist
  * generation & completion validation.
  */
class PeopleServiceSpec extends AnyFreeSpec with Matchers {
  val today: LocalDate = LocalDate.of(2026, 5, 23)

  "PeopleService.expiresWithin" - {
    "flags Siti's permit due in 50 days within a 60-day window" in {
      PeopleService.expiresWithin(Some(today.plusDays(50)), today, 60) shouldBe true
    }
    "does not flag a permit 200 days out" in {
      PeopleService.expiresWithin(Some(today.plusDays(200)), today, 60) shouldBe false
    }
    "does not flag an already-expired permit" in {
      PeopleService.expiresWithin(Some(today.minusDays(1)), today, 60) shouldBe false
    }
    "does not flag a missing permit" in {
      PeopleService.expiresWithin(None, today, 60) shouldBe false
    }
  }

  "PeopleService.computeLeaveDays" - {
    "calculates inclusive calendar days by default" in {
      PeopleService.computeLeaveDays(LocalDate.of(2026, 8, 10), LocalDate.of(2026, 8, 14)) shouldBe Right(
        BigDecimal("5.00")
      )
    }
    "supports explicit fractional half-days when positive" in {
      PeopleService.computeLeaveDays(
        LocalDate.of(2026, 8, 10),
        LocalDate.of(2026, 8, 10),
        Some(BigDecimal("0.5"))
      ) shouldBe Right(BigDecimal("0.50"))
    }
    "rejects end date earlier than start date" in {
      PeopleService.computeLeaveDays(LocalDate.of(2026, 8, 10), LocalDate.of(2026, 8, 9)).isLeft shouldBe true
    }
    "rejects zero or negative daysCount" in {
      PeopleService
        .computeLeaveDays(LocalDate.of(2026, 8, 10), LocalDate.of(2026, 8, 10), Some(BigDecimal(0)))
        .isLeft shouldBe true
    }
  }

  "PeopleService.validateLeaveTransition" - {
    "allows Manager+ to approve or reject pending leave, and blocks Staff self-approval" in {
      PeopleService.validateLeaveTransition(
        "pending",
        "approve",
        canApprove = true,
        isSelf = false
      ) shouldBe Right("approved")
      PeopleService.validateLeaveTransition(
        "pending",
        "reject",
        canApprove = true,
        isSelf = false
      ) shouldBe Right("rejected")
      PeopleService
        .validateLeaveTransition("pending", "approve", canApprove = false, isSelf = true)
        .left
        .map(_._1) shouldBe Left(403)
    }
    "allows self or Manager+ to cancel pending or approved leave, but not rejected leave" in {
      PeopleService.validateLeaveTransition(
        "pending",
        "cancel",
        canApprove = false,
        isSelf = true
      ) shouldBe Right("cancelled")
      PeopleService.validateLeaveTransition(
        "approved",
        "cancel",
        canApprove = false,
        isSelf = true
      ) shouldBe Right("cancelled")
      PeopleService
        .validateLeaveTransition("rejected", "cancel", canApprove = true, isSelf = false)
        .left
        .map(_._1) shouldBe Left(409)
    }
  }

  "PeopleService.buildOffboardingChecklist & validateOffboardingCompletion" - {
    "populates deduplicated asset returns, task handovers, access revocation, keys, final pay & custom steps" in {
      val a1 = UUID.randomUUID()
      val t1 = UUID.randomUUID()
      val items = PeopleService.buildOffboardingChecklist(
        personName = "Marcia",
        hasUserAccount = true,
        assetsInCustody = List((a1, "MacBook Pro"), (a1, "MacBook Pro")),
        openTasks = List((t1, "Prepare guest suite")),
        customTitles = List("  Collect garage remote  ", "")
      )
      items.map(_.kind) shouldBe List(
        "asset_return",
        "task_handover",
        "access_revoke",
        "key_return",
        "final_pay",
        "custom"
      )
      items.head.targetAssetId shouldBe Some(a1)
      items(1).targetTaskId shouldBe Some(t1)
      items(2).title should include("Kanzen")
      items.last.title shouldBe "Collect garage remote"
    }

    "enforces all checklist items completed before completion" in {
      PeopleService.validateOffboardingCompletion("in_progress", List(true, false)).left.map(_._1) shouldBe Left(409)
      PeopleService.validateOffboardingCompletion("completed", List(true, true)).left.map(_._1) shouldBe Left(409)
      PeopleService.validateOffboardingCompletion("in_progress", List(true, true)) shouldBe Right(())
    }
  }
}
