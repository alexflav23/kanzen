package com.kanzen.people

import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.time.LocalDate
import java.util.UUID

final case class Person(
    id: UUID,
    userId: Option[UUID],
    name: String,
    role: Option[String],
    jurisdiction: Option[String],
    propertyId: Option[UUID],
    permitExpiry: Option[LocalDate],
    reviewDue: Option[LocalDate],
    contractType: Option[String],
    startDate: Option[LocalDate],
    endDate: Option[LocalDate],
    workPermitNo: Option[String],
    emergencyContacts: Json,
    payrollRef: Option[String],
    notes: Option[String],
    photoDocumentId: Option[UUID] = None
)

/** F02 v2 — a Staff member's record-level scope: the person row that *is* them (`personId`, the assignee id space) +
  * their property. Tasks/Lists scope a Staff viewer to "assigned to me, or unassigned in my property".
  */
final case class AssigneeScope(personId: UUID, propertyId: Option[UUID])

/** F10 — staff/HR records + permit-expiry surfacing. */
object PeopleRepo {

  /** Resolve the signed-in user's own person row → their assignee-scope (none if they have no employment record). */
  def assigneeScope(userId: UUID): ConnectionIO[Option[AssigneeScope]] =
    sql"""select id, property_id from employment_records
          where user_id = $userId and deleted_at is null order by created_at limit 1"""
      .query[AssigneeScope]
      .option

  private val cols =
    fr"""id, user_id, name, role, jurisdiction, property_id, permit_expiry, review_due,
         contract_type, start_date, end_date, work_permit_no, emergency_contacts, payroll_ref, notes,
         coalesce(photo_document_id, (select u.photo_document_id from users u where u.id = employment_records.user_id))"""

  def insert(
      ownerId: UUID,
      tenantId: UUID,
      userId: Option[UUID],
      name: String,
      role: Option[String],
      jurisdiction: Option[String],
      propertyId: Option[UUID],
      permitExpiry: Option[LocalDate],
      reviewDue: Option[LocalDate]
  ): ConnectionIO[Person] =
    (fr"""insert into employment_records (owner_id, tenant_id, user_id, name, role, jurisdiction, property_id, permit_expiry, review_due)
          values ($ownerId, $tenantId, $userId, $name, $role, $jurisdiction, $propertyId, $permitExpiry, $reviewDue)
          returning""" ++ cols).query[Person].unique

  def list(tenantId: UUID): ConnectionIO[List[Person]] =
    (fr"select" ++ cols ++ fr"from employment_records where deleted_at is null and tenant_id = $tenantId order by name")
      .query[Person]
      .to[List]

  def listForUser(userId: UUID): ConnectionIO[List[Person]] =
    (fr"select" ++ cols ++ fr"from employment_records where user_id = $userId and deleted_at is null")
      .query[Person]
      .to[List]

  def find(id: UUID, tenantId: UUID): ConnectionIO[Option[Person]] =
    (fr"select" ++ cols ++ fr"from employment_records where id = $id and tenant_id = $tenantId and deleted_at is null")
      .query[Person]
      .option

  /** Records whose permit expires within the next `withinDays` days. */
  def expiringPermits(tenantId: UUID, withinDays: Int): ConnectionIO[List[Person]] =
    (fr"select" ++ cols ++ fr"""from employment_records
          where deleted_at is null and tenant_id = $tenantId and permit_expiry is not null
            and permit_expiry between current_date and current_date + make_interval(days => $withinDays)
          order by permit_expiry""").query[Person].to[List]

  /** Update a person's profile photo document (and mirror onto their linked `users` row if any). */
  def setPhoto(id: UUID, tenantId: UUID, documentId: Option[UUID]): ConnectionIO[Int] =
    for {
      n <-
        sql"update employment_records set photo_document_id = $documentId where id = $id and tenant_id = $tenantId and deleted_at is null".update.run
      _ <-
        sql"""update users set photo_document_id = $documentId
              where id in (select user_id from employment_records where id = $id and tenant_id = $tenantId and user_id is not null)""".update.run
    } yield n
}
