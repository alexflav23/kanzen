package com.kanzen.inbox

import cats.syntax.all._
import com.kanzen.people.AssigneeScope
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import io.circe.Json

import java.time.Instant
import java.util.UUID

/** W9 — the collaborative inbox read/write model over seeded threads (the sandbox stand-in for ingested Gmail). */
final case class InboxRow(
    id: UUID,
    address: String,
    label: String,
    kind: String,
    propertyId: Option[UUID],
    openCount: Long
)
final case class ThreadRow(
    id: UUID,
    inboxId: UUID,
    subject: Option[String],
    snippet: Option[String],
    fromName: Option[String],
    lastMessageAt: Instant,
    unread: Boolean,
    hasAttachments: Boolean,
    status: String,
    assigneeId: Option[UUID],
    proposalCount: Long
)
final case class MessageRow(
    id: UUID,
    direction: String,
    fromAddr: Option[String],
    sentAt: Instant,
    bodyText: Option[String],
    bodyHtml: Option[String]
)
final case class DraftRow(id: UUID, bodyHtml: String, authorName: Option[String], updatedAt: Instant)
final case class ProposalRow(
    id: UUID,
    actionType: String,
    status: String,
    title: Option[String],
    summary: Option[String],
    confidence: Option[BigDecimal]
)
final case class CommentRow(
    id: UUID,
    authorId: UUID,
    authorName: Option[String],
    body: String,
    mentions: List[UUID],
    createdAt: Instant,
    updatedAt: Option[Instant]
)
final case class AttachmentRow(
    id: UUID,
    filename: String,
    contentType: Option[String],
    sizeBytes: Option[Long],
    quarantineStatus: String = "clean",
    quarantineReason: Option[String] = None,
    documentId: Option[UUID] = None
)

/** A proposal with its action type + extracted payload, for execution on confirm. */
final case class ProposalFull(
    id: UUID,
    threadId: Option[UUID],
    actionType: String,
    status: String,
    payload: Option[Json]
)

object CollabInboxRepo {

  private def scopePred(scope: Option[AssigneeScope]): Fragment = scope match {
    case None => Fragment.empty
    case Some(AssigneeScope(person, Some(prop))) => fr"and (t.assignee_id = $person or i.property_id = $prop)"
    case Some(AssigneeScope(person, None)) => fr"and t.assignee_id = $person"
  }

  private def visibilityPred(role: String): Fragment = role match {
    case "principal" => Fragment.empty
    case "manager" => fr"and i.visibility in ('staff','manager')"
    case _ => fr"and i.visibility = 'staff'"
  }

  private def countScope(scope: Option[AssigneeScope]): Fragment = scope match {
    case None => Fragment.empty
    case Some(AssigneeScope(person, Some(prop))) => fr"and (t2.assignee_id = $person or i.property_id = $prop)"
    case Some(AssigneeScope(person, None)) => fr"and t2.assignee_id = $person"
  }

  def inboxes(tenantId: UUID, scope: Option[AssigneeScope], role: String): ConnectionIO[List[InboxRow]] = {
    val propF = scope match {
      case Some(AssigneeScope(_, Some(prop))) => fr"and i.property_id = $prop"
      case _ => Fragment.empty
    }
    (fr"""select i.id, i.address, i.label, i.kind, i.property_id,
            (select count(*) from email_threads t2
             where t2.inbox_id = i.id and t2.tenant_id = $tenantId and t2.status = 'open' and t2.spam = false""" ++ countScope(
      scope
    ) ++ fr""")
          from mail_inboxes i where i.deleted_at is null and i.tenant_id = $tenantId""" ++ propF ++ visibilityPred(
      role
    ) ++ fr"order by i.label")
      .query[InboxRow]
      .to[List]
  }

  private def folderPred(folder: String, tenantId: UUID): Fragment = folder match {
    case "sent" =>
      fr"and exists (select 1 from email_messages m where m.thread_id = t.id and m.tenant_id = $tenantId and m.direction = 'outbound')"
    case "spam" => fr"and t.spam = true"
    case "archive" => fr"and t.status in ('done','archived') and t.spam = false"
    case _ => fr"and t.status = 'open' and t.spam = false"
  }

  def threads(
      tenantId: UUID,
      inboxId: Option[UUID],
      folder: String,
      assignedTo: Option[UUID],
      scope: Option[AssigneeScope],
      role: String
  ): ConnectionIO[List[ThreadRow]] = {
    val inboxF = inboxId.fold(Fragment.empty)(id => fr"and t.inbox_id = $id")
    val assignF = assignedTo.fold(Fragment.empty)(a => fr"and t.assignee_id = $a")
    (fr"""select t.id, t.inbox_id, t.subject, t.snippet, t.from_name, t.last_message_at, t.unread, t.has_attachments,
            t.status, t.assignee_id,
            (select count(*) from agent_actions a where a.thread_id = t.id and a.tenant_id = $tenantId and a.status = 'proposed')
          from email_threads t join mail_inboxes i on i.id = t.inbox_id and i.tenant_id = $tenantId
          where t.tenant_id = $tenantId""" ++ folderPred(folder, tenantId) ++ inboxF ++ assignF ++ scopePred(
      scope
    ) ++ visibilityPred(role) ++
      fr"order by t.last_message_at desc")
      .query[ThreadRow]
      .to[List]
  }

  def visible(threadId: UUID, tenantId: UUID, scope: Option[AssigneeScope], role: String): ConnectionIO[Boolean] =
    (fr"""select exists(select 1 from email_threads t join mail_inboxes i on i.id = t.inbox_id and i.tenant_id = $tenantId
          where t.id = $threadId and t.tenant_id = $tenantId""" ++ scopePred(scope) ++ visibilityPred(role) ++ fr")")
      .query[Boolean]
      .unique

  def thread(threadId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[ThreadRow]] =
    sql"""select t.id, t.inbox_id, t.subject, t.snippet, t.from_name, t.last_message_at, t.unread, t.has_attachments,
            t.status, t.assignee_id,
            (select count(*) from agent_actions a where a.thread_id = t.id and a.tenant_id = $tenantId and a.status = 'proposed')
          from email_threads t where t.id = $threadId and t.tenant_id = $tenantId""".query[ThreadRow].option

  def messages(threadId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[MessageRow]] =
    sql"""select id, direction, from_addr, sent_at, body_text, body_html from email_messages
          where thread_id = $threadId and tenant_id = $tenantId order by sent_at""".query[MessageRow].to[List]

  def proposals(threadId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[ProposalRow]] =
    sql"""select id, action_type, status, title, summary, confidence from agent_actions
          where thread_id = $threadId and tenant_id = $tenantId order by created_at""".query[ProposalRow].to[List]

  def comments(tenantId: UUID, entityType: String, entityId: UUID): ConnectionIO[List[CommentRow]] =
    sql"""select c.id, c.author_id, u.display_name, c.body, c.mentions, c.created_at, c.updated_at
          from entity_comments c left join users u on u.id = c.author_id and u.tenant_id = $tenantId
          where c.tenant_id = $tenantId and c.entity_type = $entityType and c.entity_id = $entityId order by c.created_at"""
      .query[CommentRow]
      .to[List]

  def comment(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[CommentRow]] =
    sql"""select c.id, c.author_id, u.display_name, c.body, c.mentions, c.created_at, c.updated_at
          from entity_comments c left join users u on u.id = c.author_id and u.tenant_id = $tenantId
          where c.id = $id and c.tenant_id = $tenantId""".query[CommentRow].option

  def updateComment(
      id: UUID,
      authorId: UUID,
      body: String,
      mentions: List[UUID],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""update entity_comments set body = $body, mentions = $mentions, updated_at = now()
          where id = $id and author_id = $authorId and tenant_id = $tenantId""".update.run

  def assign(threadId: UUID, assigneeId: Option[UUID], tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update email_threads set assignee_id = $assigneeId where id = $threadId and tenant_id = $tenantId".update.run

  def setStatus(threadId: UUID, status: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update email_threads set status = $status where id = $threadId and tenant_id = $tenantId".update.run

  def markRead(threadId: UUID, unread: Boolean, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update email_threads set unread = $unread where id = $threadId and tenant_id = $tenantId".update.run

  def addComment(
      ownerId: UUID,
      tenantId: UUID,
      entityType: String,
      entityId: UUID,
      authorId: UUID,
      body: String,
      mentions: List[UUID]
  ): ConnectionIO[UUID] =
    sql"""insert into entity_comments (owner_id, tenant_id, entity_type, entity_id, author_id, body, mentions)
          values ($ownerId, $tenantId, $entityType, $entityId, $authorId, $body, $mentions) returning id"""
      .query[UUID]
      .unique

  def attachments(threadId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[AttachmentRow]] =
    sql"""select at.id, at.filename, at.content_type, at.size_bytes,
                 at.quarantine_status, at.quarantine_reason, at.document_id
          from email_attachments at join email_messages m on m.id = at.message_id
          where m.thread_id = $threadId and m.tenant_id = $tenantId and at.tenant_id = $tenantId
          order by at.filename""".query[AttachmentRow].to[List]

  def attachmentWithThread(
      attachmentId: UUID,
      tenantId: UUID
  ): ConnectionIO[Option[(AttachmentRow, UUID)]] =
    sql"""select at.id, at.filename, at.content_type, at.size_bytes,
                 at.quarantine_status, at.quarantine_reason, at.document_id, m.thread_id
          from email_attachments at join email_messages m on m.id = at.message_id
          where at.id = $attachmentId and at.tenant_id = $tenantId and m.tenant_id = $tenantId"""
      .query[(AttachmentRow, UUID)]
      .option

  def proposal(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[ProposalFull]] =
    sql"select id, thread_id, action_type, status, payload from agent_actions where id = $id and tenant_id = $tenantId"
      .query[ProposalFull]
      .option

  def assetTitle(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[String]] =
    sql"select title from assets where id = $id and tenant_id = $tenantId and deleted_at is null".query[String].option

  def listName(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[String]] =
    sql"select name from shopping_lists where id = $id and tenant_id = $tenantId and deleted_at is null"
      .query[String]
      .option

  def personName(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[String]] =
    sql"select name from employment_records where id = $id and tenant_id = $tenantId and deleted_at is null"
      .query[String]
      .option

  def replyEnvelope(threadId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[(String, Option[String])]] =
    sql"""select i.address,
            (select m.from_addr from email_messages m
              where m.thread_id = t.id and m.tenant_id = $tenantId and m.direction = 'inbound' order by m.sent_at desc limit 1)
          from email_threads t join mail_inboxes i on i.id = t.inbox_id and i.tenant_id = $tenantId
          where t.id = $threadId and t.tenant_id = $tenantId""".query[(String, Option[String])].option

  def draft(threadId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[DraftRow]] =
    sql"""select d.id, d.body_html, u.display_name, d.updated_at
          from email_drafts d left join users u on u.id = d.author_id and u.tenant_id = $tenantId
          where d.thread_id = $threadId and d.tenant_id = $tenantId""".query[DraftRow].option

  def upsertDraft(
      ownerId: UUID,
      threadId: UUID,
      authorId: UUID,
      html: String,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Int] =
    sql"""insert into email_drafts (tenant_id, owner_id, thread_id, author_id, body_html)
          values ($tenantId, $ownerId, $threadId, $authorId, $html)
          on conflict (thread_id) do update set body_html = excluded.body_html,
            author_id = excluded.author_id, updated_at = now()
          where email_drafts.tenant_id = $tenantId""".update.run

  def deleteDraft(threadId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"delete from email_drafts where thread_id = $threadId and tenant_id = $tenantId".update.run

  def sendMessage(
      ownerId: UUID,
      threadId: UUID,
      fromAddr: String,
      toAddr: Option[String],
      subject: Option[String],
      html: String,
      text: String,
      sentBy: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    for {
      id <-
        sql"""insert into email_messages (tenant_id, owner_id, thread_id, direction, from_addr, to_addrs, subject, body_text, body_html, sent_by)
              values ($tenantId, $ownerId, $threadId, 'outbound', $fromAddr, $toAddr, $subject, $text, $html, $sentBy)
              returning id""".query[UUID].unique
      _ <-
        sql"update email_threads set last_message_at = now(), unread = false where id = $threadId and tenant_id = $tenantId".update.run
      _ <- deleteDraft(threadId, tenantId)
    } yield id

  def threadProperty(threadId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[UUID]] =
    sql"""select i.property_id from email_threads t join mail_inboxes i on i.id = t.inbox_id and i.tenant_id = $tenantId
          where t.id = $threadId and t.tenant_id = $tenantId""".query[Option[UUID]].option.map(_.flatten)

  def confirmProposal(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update agent_actions set status = 'confirmed' where id = $id and tenant_id = $tenantId and status = 'proposed'".update.run

  def rejectProposal(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"update agent_actions set status = 'rejected' where id = $id and tenant_id = $tenantId and status = 'proposed'".update.run

  def link(
      ownerId: UUID,
      tenantId: UUID,
      threadId: UUID,
      targetType: String,
      targetId: UUID,
      createdBy: UUID
  ): ConnectionIO[Int] =
    for {
      n <-
        sql"""insert into entity_links (owner_id, tenant_id, source_type, source_id, target_type, target_id, role, created_by)
              values ($ownerId, $tenantId, 'email_thread', $threadId, $targetType, $targetId, 'created', $createdBy)
              on conflict do nothing""".update.run
      _ <-
        if (n == 0) ().pure[ConnectionIO]
        else
          com.kanzen.events.EventRepo
            .emit(
              com.kanzen.events.Envelope(
                com.kanzen.events.Events.Link.Created,
                com.kanzen.events.Actor.user(createdBy),
                com.kanzen.events.Subject(targetType, targetId),
                ownerId,
                None,
                io.circe.Json.obj(
                  "sourceType" -> io.circe.Json.fromString("email_thread"),
                  "sourceId" -> io.circe.Json.fromString(threadId.toString),
                  "role" -> io.circe.Json.fromString("created")
                ),
                tenantId = tenantId
              )
            )
            .void
    } yield n

  def linkedThreads(
      tenantId: UUID,
      targetType: String,
      targetId: UUID,
      scope: Option[AssigneeScope],
      role: String
  ): ConnectionIO[List[ThreadRow]] =
    (fr"""select t.id, t.inbox_id, t.subject, t.snippet, t.from_name, t.last_message_at, t.unread, t.has_attachments,
            t.status, t.assignee_id,
            (select count(*) from agent_actions a where a.thread_id = t.id and a.tenant_id = $tenantId and a.status = 'proposed')
          from entity_links l
            join email_threads t on t.id = l.source_id and l.source_type = 'email_thread' and t.tenant_id = $tenantId
            join mail_inboxes i on i.id = t.inbox_id and i.tenant_id = $tenantId
          where l.tenant_id = $tenantId and l.target_type = $targetType and l.target_id = $targetId""" ++ scopePred(
      scope
    ) ++ visibilityPred(
      role
    ) ++
      fr"order by t.last_message_at desc").query[ThreadRow].to[List]
}
