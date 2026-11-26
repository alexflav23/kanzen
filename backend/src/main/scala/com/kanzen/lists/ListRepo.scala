package com.kanzen.lists

import com.kanzen.people.AssigneeScope
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.LocalDate
import java.util.UUID

final case class ListItem(
    id: UUID,
    name: String,
    qty: Int,
    status: String,
    recurring: Boolean,
    url: Option[String],
    category: Option[String],
    note: Option[String],
    estPriceMinor: Option[Long],
    currency: Option[String],
    addedBy: Option[String],
    substituteFor: Option[UUID]
)
final case class ShoppingList(
    id: UUID,
    name: String,
    vendor: Option[String],
    propertyId: Option[UUID],
    `type`: String,
    cycle: Option[String],
    nextOrder: Option[LocalDate],
    status: String,
    priority: String,
    assigneeId: Option[UUID]
)

/** F08 — shopping lists + items with the propose/approve/roll-forward workflow, strictly scoped to `tenantId`. */
object ListRepo {
  def createList(tenantId: UUID, propertyId: Option[UUID], name: String, vendor: Option[String]): ConnectionIO[UUID] =
    sql"insert into shopping_lists (tenant_id, property_id, name, vendor) values ($tenantId, $propertyId, $name, $vendor) returning id"
      .query[UUID]
      .unique

  def update(
      listId: UUID,
      name: String,
      propertyId: Option[UUID],
      vendor: Option[String],
      cycle: Option[String],
      nextOrder: Option[LocalDate],
      typ: String,
      priority: String,
      assigneeId: Option[UUID],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""update shopping_lists set name = $name, property_id = $propertyId, vendor = $vendor,
            cycle = $cycle, next_order = $nextOrder, type = $typ, priority = $priority, assignee_id = $assigneeId
          where id = $listId and tenant_id = $tenantId and deleted_at is null""".update.run

  def lists(tenantId: UUID, scope: Option[AssigneeScope] = None): ConnectionIO[List[ShoppingList]] = {
    val sc = scope match {
      case None => Fragment.empty
      case Some(AssigneeScope(person, Some(prop))) =>
        fr"and (assignee_id = $person or (assignee_id is null and property_id = $prop))"
      case Some(AssigneeScope(person, None)) => fr"and assignee_id = $person"
    }
    (fr"""select id, name, vendor, property_id, type, cycle, next_order, status, priority, assignee_id
          from shopping_lists where deleted_at is null and tenant_id = $tenantId""" ++ sc ++
      fr"order by case priority when 'urgent' then 0 when 'high' then 1 when 'normal' then 2 else 3 end, name")
      .query[ShoppingList]
      .to[List]
  }

  def listExists(listId: UUID, tenantId: UUID): ConnectionIO[Boolean] =
    sql"select exists(select 1 from shopping_lists where id = $listId and tenant_id = $tenantId and deleted_at is null)"
      .query[Boolean]
      .unique

  def itemExists(itemId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from list_items where id = $itemId and tenant_id = $tenantId)".query[Boolean].unique

  def decline(itemId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update list_items set status = 'declined' where id = $itemId and tenant_id = $tenantId".update.run

  def addItem(
      listId: UUID,
      name: String,
      qty: Int,
      recurring: Boolean,
      url: Option[String],
      category: Option[String],
      note: Option[String],
      estPriceMinor: Option[Long],
      addedBy: Option[UUID],
      proposedByStaff: Boolean,
      substituteFor: Option[UUID] = None,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[ListItem] = {
    val status = if (substituteFor.isDefined) "added" else ListService.initialStatus(recurring, proposedByStaff)
    sql"""insert into list_items (tenant_id, list_id, name, qty, recurring, url, category, note, est_price_minor, added_by, status, substitute_for)
          values (coalesce((select tenant_id from shopping_lists where id = $listId), $tenantId),
                  $listId, $name, $qty, $recurring, $url, $category, $note, $estPriceMinor, $addedBy, $status, $substituteFor)
          returning id, name, qty, status, recurring, url, category, note, est_price_minor, currency, null, substitute_for"""
      .query[ListItem]
      .unique
  }

  def approve(itemId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update list_items set status = 'added' where id = $itemId and tenant_id = $tenantId".update.run

  def items(listId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[ListItem]] =
    sql"""select i.id, i.name, i.qty, i.status, i.recurring, i.url, i.category, i.note, i.est_price_minor, i.currency,
            u.display_name, i.substitute_for
          from list_items i left join users u on u.id = i.added_by and u.tenant_id = $tenantId
          where i.list_id = $listId and i.tenant_id = $tenantId
          order by i.category nulls last, i.created_at"""
      .query[ListItem]
      .to[List]

  def placeOrder(listId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""update shopping_lists set next_order = current_date + (
            case cycle when 'weekly' then interval '7 days'
                       when 'fortnightly' then interval '14 days'
                       when 'monthly' then interval '1 month'
                       else interval '7 days' end)
          where id = $listId and tenant_id = $tenantId and deleted_at is null""".update.run
}
