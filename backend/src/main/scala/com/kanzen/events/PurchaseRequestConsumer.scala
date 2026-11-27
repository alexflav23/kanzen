package com.kanzen.events

import cats.syntax.all._
import com.kanzen.audit.AuditRepo
import com.kanzen.replenishment.ReplenishmentRepo
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import io.circe.Json
import io.circe.syntax._

import java.util.UUID

/** Issue #36 — Event-driven purchase-request consumer (`PurchaseRequestConsumer`).
  *
  * Listens for eligible stock/replenishment events (`product.out_of_stock`, `product.low`, `product.low_stock`,
  * `replenishment.suggested`) strictly within `evt.tenantId` and creates an **idempotent, audited, reviewable
  * shopping-list item (`status = 'proposed'`)**.
  *
  * **NON-NEGOTIABLE HOUSE RULE**: Kanzen NEVER auto-purchases — this consumer never places orders, charges payment
  * methods, or calls external merchant APIs; every proposed list item requires human Manager/Principal review.
  */
object PurchaseRequestConsumer extends Consumer {
  val name = "PurchaseRequestConsumer"

  val EligibleEvents: Set[String] = Set(
    "product.out_of_stock",
    "product.low",
    "product.low_stock",
    "replenishment.suggested"
  )

  private final case class ProductProposalMeta(
      id: UUID,
      name: String,
      ownerId: Option[UUID],
      propertyId: Option[UUID],
      reorderQty: Int,
      vendorName: Option[String],
      buyUrl: Option[String],
      unitPriceMinor: Option[Long],
      currency: Option[String]
  )

  private def extractProductId(evt: EventRepo.OutboxRow): ConnectionIO[Option[UUID]] = {
    val c = evt.payload.hcursor
    val subjType = c.downField("subject").get[String]("type").toOption
    val subjId = c.downField("subject").get[UUID]("id").toOption
    val payloadProdId =
      c.downField("payload")
        .get[UUID]("productId")
        .toOption
        .orElse(c.downField("payload").get[UUID]("product_id").toOption)

    (subjType, subjId) match {
      case (Some("product"), Some(pid)) => (Some(pid): Option[UUID]).pure[ConnectionIO]
      case (Some("replenishment_suggestion"), Some(sid)) =>
        payloadProdId match {
          case some @ Some(_) => (some: Option[UUID]).pure[ConnectionIO]
          case None =>
            sql"select product_id from replenishment_suggestions where id = $sid and tenant_id = ${evt.tenantId}"
              .query[UUID]
              .option
        }
      case _ => payloadProdId.pure[ConnectionIO]
    }
  }

  private def loadProductMeta(tenantId: UUID, productId: UUID): ConnectionIO[Option[ProductProposalMeta]] =
    sql"""select p.id,
                 p.name,
                 p.owner_id,
                 p.property_id,
                 greatest(coalesce(round(p.reorder_qty)::int, 1), 1),
                 coalesce(pv.vendor_name, vd.name),
                 pv.buy_url,
                 pv.unit_price_minor,
                 pv.currency
          from products p
          left join vendors vd on vd.id = p.preferred_vendor_id and vd.tenant_id = $tenantId and vd.deleted_at is null
          left join lateral (
            select vendor_name, buy_url, unit_price_minor, currency
            from product_vendors
            where product_id = p.id and tenant_id = $tenantId
            order by preferred desc, created_at asc
            limit 1
          ) pv on true
          where p.id = $productId and p.tenant_id = $tenantId and p.deleted_at is null"""
      .query[ProductProposalMeta]
      .option

  def handle(evt: EventRepo.OutboxRow): ConnectionIO[Unit] =
    if (!EligibleEvents.contains(evt.eventType)) ().pure[ConnectionIO]
    else {
      val c = evt.payload.hcursor
      val actorUserOpt = c.downField("actor").get[UUID]("id").toOption
      val envelopeOwnerOpt = c.get[UUID]("owner_id").toOption
      val dedupeKey = s"purchase-req:${evt.id}"

      for {
        prodIdOpt <- extractProductId(evt)
        _ <- prodIdOpt.traverse_ { prodId =>
          loadProductMeta(evt.tenantId, prodId).flatMap {
            case None => ().pure[ConnectionIO]
            case Some(meta) =>
              sql"""select id from list_items
                    where tenant_id = ${evt.tenantId}
                      and (
                        source_dedupe_key = $dedupeKey
                        or (product_id = ${meta.id} and status in ('proposed', 'needs_approval', 'added'))
                      )
                    limit 1"""
                .query[UUID]
                .option
                .flatMap {
                  case Some(_) => ().pure[ConnectionIO]
                  case None =>
                    ReplenishmentRepo
                      .resolveOrCreateShoppingList(evt.tenantId, None, meta.propertyId, meta.vendorName)
                      .flatMap {
                        case None => ().pure[ConnectionIO]
                        case Some(listId) =>
                          val estMinor = meta.unitPriceMinor.map(_ * meta.reorderQty.toLong)
                          val addedBy = actorUserOpt.orElse(meta.ownerId).orElse(envelopeOwnerOpt)
                          val effOwner = meta.ownerId.orElse(envelopeOwnerOpt).orElse(actorUserOpt)
                          val note = s"Proposed for review from ${evt.eventType} (never auto-purchased)"
                          for {
                            insertedOpt <- sql"""insert into list_items
                                                   (tenant_id, list_id, product_id, name, qty, recurring, url, category, note,
                                                    est_price_minor, currency, added_by, status, source_dedupe_key)
                                                 values
                                                   (${evt.tenantId}, $listId, ${meta.id}, ${meta.name}, ${meta.reorderQty}, true,
                                                    ${meta.buyUrl}, 'Replenishment', $note, $estMinor, ${meta.currency},
                                                    $addedBy, 'proposed', $dedupeKey)
                                                 on conflict (tenant_id, source_dedupe_key) where source_dedupe_key is not null
                                                 do nothing
                                                 returning id"""
                              .query[UUID]
                              .option
                            _ <- insertedOpt.traverse_ { itemId =>
                              val auditDetail = Json.obj(
                                "productId" -> meta.id.asJson,
                                "productName" -> meta.name.asJson,
                                "listId" -> listId.asJson,
                                "qty" -> meta.reorderQty.asJson,
                                "status" -> "proposed".asJson,
                                "sourceEventId" -> evt.id.asJson,
                                "sourceEventType" -> evt.eventType.asJson,
                                "autoPurchased" -> false.asJson
                              )
                              AuditRepo.write(
                                actorType = if (actorUserOpt.isDefined) "user" else "system",
                                actorId = actorUserOpt,
                                action = "purchase_request.proposed",
                                targetType = Some("list_item"),
                                targetId = Some(itemId),
                                detail = auditDetail,
                                ownerId = effOwner,
                                tenantId = evt.tenantId
                              ) *>
                                effOwner.traverse_ { ownerId =>
                                  EventRepo
                                    .emit(
                                      Envelope(
                                        eventType = Events.ListItem.Proposed,
                                        actor = actorUserOpt.fold(Actor.system)(Actor.user),
                                        subject = Subject("list_item", itemId),
                                        ownerId = ownerId,
                                        propertyId = meta.propertyId,
                                        payload = Json.obj(
                                          "listId" -> listId.asJson,
                                          "productId" -> meta.id.asJson,
                                          "name" -> meta.name.asJson,
                                          "qty" -> meta.reorderQty.asJson,
                                          "status" -> "proposed".asJson
                                        ),
                                        tenantId = evt.tenantId
                                      )
                                    )
                                    .void
                                }
                            }
                          } yield ()
                      }
                }
          }
        }
      } yield ()
    }
}
