package com.kanzen.chat

import cats.data.NonEmptyList
import cats.syntax.all._
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

final case class ChatMemberProfile(
    userId: UUID,
    name: String,
    colour: Option[String],
    photoDocumentId: Option[UUID]
)

/** F48 RT.4 — direct/group chat, modelled on `entity_links` + `entity_comments`, strictly scoped to `tenantId`. */
final case class ChatRow(
    id: UUID,
    lastMessage: Option[String],
    lastAt: Option[String],
    memberNames: List[String],
    members: List[ChatMemberProfile] = Nil
)

object ChatRepo {

  def create(tenantId: UUID, ownerId: UUID, chatId: UUID, memberIds: List[UUID]): ConnectionIO[Unit] =
    (ownerId :: memberIds).distinct.traverse_ { uid =>
      sql"""insert into entity_links (owner_id, tenant_id, source_type, source_id, target_type, target_id, role, created_by)
            values ($ownerId, $tenantId, 'chat', $chatId, 'user', $uid, 'member', $ownerId)
            on conflict do nothing""".update.run
    }

  def isMember(tenantId: UUID, chatId: UUID, userId: UUID): ConnectionIO[Boolean] =
    sql"""select exists(select 1 from entity_links
          where source_type='chat' and source_id=$chatId and target_type='user' and target_id=$userId
            and tenant_id=$tenantId)""".query[Boolean].unique

  def memberIds(tenantId: UUID, chatId: UUID): ConnectionIO[List[UUID]] =
    sql"""select target_id from entity_links
          where source_type='chat' and source_id=$chatId and target_type='user' and tenant_id=$tenantId"""
      .query[UUID]
      .to[List]

  def listFor(tenantId: UUID, userId: UUID): ConnectionIO[List[ChatRow]] =
    for {
      base <- sql"""
        with mine as (
          select distinct l.source_id as chat_id
          from entity_links l
          where l.source_type='chat' and l.target_type='user' and l.target_id=$userId and l.tenant_id=$tenantId
        )
        select m.chat_id,
               (select c.body from entity_comments c
                 where c.entity_type='chat' and c.entity_id=m.chat_id and c.tenant_id=$tenantId
                 order by c.created_at desc limit 1),
               (select c.created_at::text from entity_comments c
                 where c.entity_type='chat' and c.entity_id=m.chat_id and c.tenant_id=$tenantId
                 order by c.created_at desc limit 1),
               coalesce(
                 (select string_agg(u.display_name, '||' order by u.display_name)
                  from entity_links l2 join users u on u.id = l2.target_id and u.tenant_id = $tenantId
                  where l2.source_type='chat' and l2.source_id=m.chat_id and l2.target_type='user'
                    and l2.target_id <> $userId and l2.tenant_id=$tenantId),
                 '')
        from mine m
        order by 3 desc nulls last
      """
        .query[(UUID, Option[String], Option[String], String)]
        .to[List]
      profilesByChat <- NonEmptyList.fromList(base.map(_._1)) match {
        case None => Map.empty[UUID, List[ChatMemberProfile]].pure[ConnectionIO]
        case Some(chatIds) =>
          (fr"""select l.source_id, u.id, u.display_name,
                       nullif(u.colour, ''),
                       coalesce(
                         u.photo_document_id,
                         (select er.photo_document_id from employment_records er
                          where er.user_id = u.id and er.tenant_id = $tenantId
                            and er.deleted_at is null order by er.created_at limit 1)
                       )
                from entity_links l
                join users u on u.id = l.target_id and u.tenant_id = $tenantId
                where l.source_type = 'chat' and l.target_type = 'user'
                  and l.target_id <> $userId and l.tenant_id = $tenantId and""" ++ Fragments.in(
            fr"l.source_id",
            chatIds
          ) ++ fr"order by u.display_name")
            .query[(UUID, UUID, String, Option[String], Option[UUID])]
            .to[List]
            .map(_.groupMap(_._1) { case (_, uid, nm, col, pid) => ChatMemberProfile(uid, nm, col, pid) })
      }
    } yield base.map { case (id, body, at, names) =>
      ChatRow(
        id,
        body,
        at,
        if (names.isEmpty) Nil else names.split("\\|\\|").toList,
        profilesByChat.getOrElse(id, Nil)
      )
    }
}
