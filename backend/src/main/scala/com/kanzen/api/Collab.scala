package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authorizer, Authz}
import com.kanzen.events.{Actor, Envelope, EventRepo, Events, Subject}
import com.kanzen.inbox.CollabInboxRepo
import com.kanzen.people.{AssigneeScope, PeopleRepo}
import com.kanzen.property.PropertyRepo
import doobie.ConnectionIO
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.syntax._
import io.circe.generic.auto._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.util.UUID

/** W9.4b / Issue #39 — generic Collab API (§11a): internal comments + authorized cross-entity links picker across
  * tenant-authorized assets, tasks, properties, vendors, and documents. Strictly tenant-scoped and audited via
  * `MutationBoundary`.
  */
object Collab {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class CommentView(
      id: UUID,
      entityType: String,
      entityId: UUID,
      authorId: UUID,
      authorName: Option[String],
      body: String,
      mentions: List[UUID],
      createdAt: String,
      updatedAt: Option[String]
  )
  final case class AddCommentReq(
      entityType: String,
      entityId: UUID,
      body: String,
      mentions: Option[List[UUID]]
  )
  final case class EditCommentReq(body: String, mentions: Option[List[UUID]])

  final case class EntityLinkView(
      id: UUID,
      entityType: String,
      entityId: UUID,
      targetType: String,
      targetId: UUID,
      label: String,
      role: Option[String]
  )

  final case class LinkTargetCandidate(
      targetType: String,
      targetId: UUID,
      label: String,
      subtitle: Option[String]
  )

  final case class AddEntityLinkReq(
      entityType: String,
      entityId: UUID,
      targetType: String,
      targetId: UUID,
      role: Option[String] = None
  )

  final case class OkView(ok: Boolean)

  private val forbidden: (StatusCode, ApiError) = (StatusCode.Forbidden, ApiError(403, "forbidden", "Forbidden."))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "Not found."))
  private val unprocessable: (StatusCode, ApiError) =
    (StatusCode.UnprocessableEntity, ApiError(422, "invalid", "Invalid request."))

  private val readAction: Map[String, String] = Map(
    "email_thread" -> "inbox:view",
    "asset" -> "asset:view",
    "vehicle" -> "asset:view",
    "collection" -> "asset:view",
    "task" -> "task:view",
    "property" -> "property:view",
    "vendor" -> "vendor:view",
    "expense" -> "expense:view",
    "calendar" -> "calendar:view",
    "list" -> "list:view",
    "person" -> "person:view",
    "document" -> "document:view",
    "product" -> "product:view"
  )
  private val writeAction: Map[String, String] = Map(
    "email_thread" -> "thread:comment",
    "asset" -> "asset:edit",
    "vehicle" -> "asset:edit",
    "collection" -> "asset:edit",
    "task" -> "task:edit",
    "property" -> "property:edit",
    "vendor" -> "vendor:edit",
    "expense" -> "expense:edit",
    "calendar" -> "calendar:edit",
    "list" -> "list:edit",
    "person" -> "person:edit",
    "document" -> "document:edit",
    "product" -> "product:edit"
  )

  private def staffScope(p: Principal): ConnectionIO[Option[AssigneeScope]] =
    if (p.role == "staff") PeopleRepo.assigneeScope(p.userId, p.tenantId)
    else Option.empty[AssigneeScope].pure[ConnectionIO]

  private def canRead(p: Principal, entityType: String, entityId: UUID): ConnectionIO[Boolean] = {
    if (entityType == "chat") return com.kanzen.chat.ChatRepo.isMember(p.tenantId, entityId, p.userId)
    readAction.get(entityType) match {
      case None => false.pure[ConnectionIO]
      case Some(key) =>
        Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
          val grant = authz.can(Actions.byKey(key))
          if (!grant) false.pure[ConnectionIO]
          else if (entityType == "email_thread")
            staffScope(p).flatMap(s => CollabInboxRepo.visible(entityId, p.tenantId, s, p.role))
          else true.pure[ConnectionIO]
        }
    }
  }

  private def canWrite(p: Principal, entityType: String, entityId: UUID): ConnectionIO[Boolean] = {
    if (entityType == "chat") return com.kanzen.chat.ChatRepo.isMember(p.tenantId, entityId, p.userId)
    writeAction.get(entityType) match {
      case None => false.pure[ConnectionIO]
      case Some(key) =>
        Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
          val grant = authz.can(Actions.byKey(key))
          if (!grant) false.pure[ConnectionIO]
          else if (entityType == "email_thread")
            staffScope(p).flatMap(s => CollabInboxRepo.visible(entityId, p.tenantId, s, p.role))
          else true.pure[ConnectionIO]
        }
    }
  }

  /** Resolve human label AND verify the target exists in `p.tenantId` and is visible to `p` under `authz` +
    * `scopedProps`.
    */
  private def resolveAuthorizedLabel(
      p: Principal,
      authz: Authorizer,
      scopedProps: Set[UUID],
      targetType: String,
      targetId: UUID
  ): ConnectionIO[Option[String]] =
    targetType match {
      case "asset" | "vehicle" =>
        if (!authz.can(Actions.byKey("asset:view"))) Option.empty[String].pure[ConnectionIO]
        else
          sql"""select a.title, l.property_id
                from assets a left join locations l on l.id = a.location_id and l.tenant_id = ${p.tenantId}
                where a.id = $targetId and a.tenant_id = ${p.tenantId} and a.deleted_at is null"""
            .query[(String, Option[UUID])]
            .option
            .map(_.collect { case (title, propOpt) if propOpt.forall(scopedProps.contains) => title })
      case "task" =>
        if (!authz.can(Actions.byKey("task:view"))) Option.empty[String].pure[ConnectionIO]
        else
          sql"""select t.title, tp.property_id
                from tasks t left join task_projects tp on tp.id = t.project_id and tp.tenant_id = ${p.tenantId}
                where t.id = $targetId and t.tenant_id = ${p.tenantId}"""
            .query[(String, Option[UUID])]
            .option
            .map(_.collect { case (title, propOpt) if propOpt.forall(scopedProps.contains) => title })
      case "property" =>
        if (!authz.can(Actions.byKey("property:view")) || !scopedProps.contains(targetId))
          Option.empty[String].pure[ConnectionIO]
        else
          sql"select name from properties where id = $targetId and tenant_id = ${p.tenantId} and deleted_at is null"
            .query[String]
            .option
      case "vendor" =>
        if (!authz.can(Actions.byKey("vendor:view"))) Option.empty[String].pure[ConnectionIO]
        else
          sql"select name from vendors where id = $targetId and tenant_id = ${p.tenantId} and deleted_at is null"
            .query[String]
            .option
      case "document" =>
        if (!authz.can(Actions.byKey("document:view"))) Option.empty[String].pure[ConnectionIO]
        else
          sql"""select name, visibility, owner_id, property_id from documents
                where id = $targetId and tenant_id = ${p.tenantId} and deleted_at is null"""
            .query[(String, String, Option[UUID], Option[UUID])]
            .option
            .map(_.collect {
              case (name, vis, ownOpt, propOpt)
                  if com.kanzen.docs.DocumentRepo.canAccessVisibility(p, authz, vis, ownOpt) &&
                    propOpt.forall(scopedProps.contains) =>
                name
            })
      case "collection" =>
        if (!authz.can(Actions.byKey("asset:view"))) Option.empty[String].pure[ConnectionIO]
        else
          sql"select name from collections where id = $targetId and tenant_id = ${p.tenantId} and deleted_at is null"
            .query[String]
            .option
      case "person" =>
        if (!authz.can(Actions.byKey("person:view"))) Option.empty[String].pure[ConnectionIO]
        else
          sql"select display_name from users where id = $targetId and tenant_id = ${p.tenantId} and status <> 'removed'"
            .query[String]
            .option
      case "product" =>
        if (!authz.can(Actions.byKey("product:view"))) Option.empty[String].pure[ConnectionIO]
        else
          sql"select name, property_id from products where id = $targetId and tenant_id = ${p.tenantId} and deleted_at is null"
            .query[(String, Option[UUID])]
            .option
            .map(_.collect { case (name, propOpt) if propOpt.forall(scopedProps.contains) => name })
      case "email_thread" =>
        if (!authz.can(Actions.byKey("inbox:view"))) Option.empty[String].pure[ConnectionIO]
        else
          for {
            scope <- staffScope(p)
            vis <- CollabInboxRepo.visible(targetId, p.tenantId, scope, p.role)
            subj <-
              if (vis)
                sql"select coalesce(subject, '(No subject)') from email_threads where id = $targetId and tenant_id = ${p.tenantId}"
                  .query[String]
                  .option
              else Option.empty[String].pure[ConnectionIO]
          } yield subj
      case _ => Option.empty[String].pure[ConnectionIO]
    }

  def listEntityLinks(
      xa: Transactor[IO],
      p: Principal,
      entityType: String,
      entityId: UUID
  ): IO[Out[List[EntityLinkView]]] =
    (for {
      ok <- canRead(p, entityType, entityId)
      res <-
        if (!ok) (Left(forbidden): Out[List[EntityLinkView]]).pure[ConnectionIO]
        else
          for {
            authz <- Authz.forUser(p.userId, p.role, p.tenantId)
            scopedProps <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
            rawRows <-
              sql"""select id, source_type, source_id, target_type, target_id, role
                    from entity_links
                    where tenant_id = ${p.tenantId}
                      and ((source_type = $entityType and source_id = $entityId)
                        or (target_type = $entityType and target_id = $entityId))
                      and source_type <> 'chat' and target_type <> 'chat'
                    order by created_at desc"""
                .query[(UUID, String, UUID, String, UUID, Option[String])]
                .to[List]
            resolved <- rawRows.traverse { case (lid, st, sid, tt, tid, roleOpt) =>
              val (otherType, otherId) =
                if (st == entityType && sid == entityId) (tt, tid) else (st, sid)
              resolveAuthorizedLabel(p, authz, scopedProps, otherType, otherId).map(_.map { lbl =>
                EntityLinkView(lid, entityType, entityId, otherType, otherId, lbl, roleOpt)
              })
            }
          } yield Right(resolved.flatten): Out[List[EntityLinkView]]
    } yield res).transact(xa)

  def searchLinkTargets(
      xa: Transactor[IO],
      p: Principal,
      qOpt: Option[String],
      targetTypeOpt: Option[String]
  ): IO[Out[List[LinkTargetCandidate]]] = {
    val like = s"%${qOpt.map(_.trim).getOrElse("")}%"
    val allowedType = targetTypeOpt.map(_.trim.toLowerCase).filter(_.nonEmpty)
    def want(t: String): Boolean = allowedType.forall(_ == t)

    (for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scopedProps <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
      assets <-
        if (want("asset") && authz.can(Actions.byKey("asset:view")))
          sql"""select a.id, a.title, a.maker, l.property_id
                from assets a left join locations l on l.id = a.location_id and l.tenant_id = ${p.tenantId}
                where a.tenant_id = ${p.tenantId} and a.deleted_at is null and a.title ilike $like
                order by a.title limit 10"""
            .query[(UUID, String, Option[String], Option[UUID])]
            .to[List]
            .map(_.collect {
              case (id, title, maker, propOpt) if propOpt.forall(scopedProps.contains) =>
                LinkTargetCandidate("asset", id, title, maker)
            })
        else List.empty[LinkTargetCandidate].pure[ConnectionIO]
      tasks <-
        if (want("task") && authz.can(Actions.byKey("task:view")))
          sql"""select t.id, t.title, t.status, tp.property_id
                from tasks t left join task_projects tp on tp.id = t.project_id and tp.tenant_id = ${p.tenantId}
                where t.tenant_id = ${p.tenantId} and t.title ilike $like
                order by t.created_at desc limit 10"""
            .query[(UUID, String, String, Option[UUID])]
            .to[List]
            .map(_.collect {
              case (id, title, st, propOpt) if propOpt.forall(scopedProps.contains) =>
                LinkTargetCandidate("task", id, title, Some(st))
            })
        else List.empty[LinkTargetCandidate].pure[ConnectionIO]
      properties <-
        if (want("property") && authz.can(Actions.byKey("property:view")))
          sql"""select id, name, jurisdiction from properties
                where tenant_id = ${p.tenantId} and deleted_at is null and name ilike $like
                order by name limit 10"""
            .query[(UUID, String, Option[String])]
            .to[List]
            .map(_.collect {
              case (id, name, jur) if scopedProps.contains(id) =>
                LinkTargetCandidate("property", id, name, jur)
            })
        else List.empty[LinkTargetCandidate].pure[ConnectionIO]
      vendors <-
        if (want("vendor") && authz.can(Actions.byKey("vendor:view")))
          sql"""select id, name, trade from vendors
                where tenant_id = ${p.tenantId} and deleted_at is null and name ilike $like
                order by name limit 10"""
            .query[(UUID, String, Option[String])]
            .to[List]
            .map(_.map { case (id, name, trade) => LinkTargetCandidate("vendor", id, name, trade) })
        else List.empty[LinkTargetCandidate].pure[ConnectionIO]
      docs <-
        if (want("document") && authz.can(Actions.byKey("document:view")))
          sql"""select id, name, category, visibility, owner_id, property_id from documents
                where tenant_id = ${p.tenantId} and deleted_at is null and name ilike $like
                order by created_at desc limit 10"""
            .query[(UUID, String, String, String, Option[UUID], Option[UUID])]
            .to[List]
            .map(_.collect {
              case (id, name, cat, vis, ownOpt, propOpt)
                  if com.kanzen.docs.DocumentRepo.canAccessVisibility(p, authz, vis, ownOpt) &&
                    propOpt.forall(scopedProps.contains) =>
                LinkTargetCandidate("document", id, name, Some(cat))
            })
        else List.empty[LinkTargetCandidate].pure[ConnectionIO]
      collections <-
        if (want("collection") && authz.can(Actions.byKey("asset:view")))
          sql"""select id, name, description from collections
                where tenant_id = ${p.tenantId} and deleted_at is null and name ilike $like
                order by name limit 10"""
            .query[(UUID, String, Option[String])]
            .to[List]
            .map(_.map { case (id, name, desc) => LinkTargetCandidate("collection", id, name, desc) })
        else List.empty[LinkTargetCandidate].pure[ConnectionIO]
      people <-
        if (want("person") && authz.can(Actions.byKey("person:view")))
          sql"""select id, display_name, role from users
                where tenant_id = ${p.tenantId} and status <> 'removed' and display_name ilike $like
                order by display_name limit 10"""
            .query[(UUID, String, String)]
            .to[List]
            .map(_.map { case (id, name, role) => LinkTargetCandidate("person", id, name, Some(role)) })
        else List.empty[LinkTargetCandidate].pure[ConnectionIO]
    } yield Right(
      assets ++ tasks ++ properties ++ vendors ++ docs ++ collections ++ people
    ): Out[List[LinkTargetCandidate]]).transact(xa)
  }

  def addEntityLink(
      xa: Transactor[IO],
      p: Principal,
      req: AddEntityLinkReq
  ): IO[Out[EntityLinkView]] =
    if (req.entityType == req.targetType && req.entityId == req.targetId)
      IO.pure(Left(unprocessable))
    else
      (for {
        writable <- canWrite(p, req.entityType, req.entityId)
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        scopedProps <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
        targetLabelOpt <- resolveAuthorizedLabel(p, authz, scopedProps, req.targetType, req.targetId)
        res <-
          if (!writable)
            MutationBoundary.deny[ApiError, EntityLinkView](
              p,
              "collab.link.create",
              req.entityType,
              Some(req.entityId),
              Json.obj("targetType" -> req.targetType.asJson, "targetId" -> req.targetId.asJson),
              forbidden
            )
          else
            targetLabelOpt match {
              case None => (Left(notFound): Out[EntityLinkView]).pure[ConnectionIO]
              case Some(lbl) =>
                val linkRole = req.role.orElse(Some("related"))
                MutationBoundary
                  .auditedResult(p, "collab.link.create", req.entityType)(
                    for {
                      lid <-
                        sql"""insert into entity_links
                                (owner_id, tenant_id, source_type, source_id, target_type, target_id, role, created_by)
                              values (${p.userId}, ${p.tenantId}, ${req.entityType}, ${req.entityId},
                                      ${req.targetType}, ${req.targetId}, $linkRole, ${p.userId})
                              on conflict (source_type, source_id, target_type, target_id) do update
                                set role = coalesce(excluded.role, entity_links.role)
                              returning id""".query[UUID].unique
                      _ <- EventRepo.emit(
                        Envelope(
                          Events.Link.Created,
                          Actor.user(p.userId),
                          Subject(req.targetType, req.targetId),
                          p.userId,
                          None,
                          Json.obj(
                            "sourceType" -> req.entityType.asJson,
                            "sourceId" -> req.entityId.asJson,
                            "role" -> linkRole.asJson
                          ),
                          tenantId = p.tenantId
                        )
                      )
                    } yield EntityLinkView(
                      lid,
                      req.entityType,
                      req.entityId,
                      req.targetType,
                      req.targetId,
                      lbl,
                      linkRole
                    )
                  )(
                    targetIdOf = _ => Some(req.entityId),
                    detailOf = v =>
                      Json.obj(
                        "linkId" -> v.id.asJson,
                        "targetType" -> v.targetType.asJson,
                        "targetId" -> v.targetId.asJson
                      )
                  )
                  .map(Right(_): Out[EntityLinkView])
            }
      } yield res).transact(xa)

  def removeEntityLink(
      xa: Transactor[IO],
      p: Principal,
      id: UUID
  ): IO[Out[OkView]] =
    (for {
      existing <-
        sql"""select source_type, source_id, target_type, target_id
              from entity_links
              where id = $id and tenant_id = ${p.tenantId} and source_type <> 'chat'"""
          .query[(String, UUID, String, UUID)]
          .option
      out <- existing match {
        case None => (Left(notFound): Out[OkView]).pure[ConnectionIO]
        case Some((st, sid, tt, tid)) =>
          canWrite(p, st, sid).flatMap { ok =>
            if (!ok)
              MutationBoundary.deny[ApiError, OkView](p, "collab.link.delete", st, Some(sid), err = forbidden)
            else
              MutationBoundary
                .audited(
                  p,
                  "collab.link.delete",
                  st,
                  Some(sid),
                  Json.obj("linkId" -> id.asJson, "targetType" -> tt.asJson, "targetId" -> tid.asJson)
                )(
                  for {
                    n <- sql"delete from entity_links where id = $id and tenant_id = ${p.tenantId}".update.run
                    _ <-
                      if (n > 0)
                        EventRepo
                          .emit(
                            Envelope(
                              Events.Link.Deleted,
                              Actor.user(p.userId),
                              Subject(tt, tid),
                              p.userId,
                              None,
                              Json.obj("sourceType" -> st.asJson, "sourceId" -> sid.asJson),
                              tenantId = p.tenantId
                            )
                          )
                          .void
                      else ().pure[ConnectionIO]
                  } yield OkView(n > 0)
                )
                .map(Right(_): Out[OkView])
          }
      }
    } yield out).transact(xa)

  def comments(xa: Transactor[IO], p: Principal, entityType: String, entityId: UUID): IO[Out[List[CommentView]]] =
    (for {
      ok <- canRead(p, entityType, entityId)
      res <-
        if (!ok) (Left(forbidden): Out[List[CommentView]]).pure[ConnectionIO]
        else
          CollabInboxRepo
            .comments(p.tenantId, entityType, entityId)
            .map(rows =>
              Right(
                rows.map(r =>
                  CommentView(
                    r.id,
                    entityType,
                    entityId,
                    r.authorId,
                    r.authorName,
                    r.body,
                    r.mentions,
                    r.createdAt.toString,
                    r.updatedAt.map(_.toString)
                  )
                )
              ): Out[List[CommentView]]
            )
    } yield res).transact(xa)

  def addComment(xa: Transactor[IO], p: Principal, r: AddCommentReq): IO[Out[CommentView]] = {
    val body = r.body.trim
    if (body.isEmpty) IO.pure(Left(unprocessable))
    else
      (for {
        ok <- canWrite(p, r.entityType, r.entityId)
        out <-
          if (!ok)
            MutationBoundary.deny[ApiError, CommentView](
              p,
              "comment.create",
              r.entityType,
              Some(r.entityId),
              err = forbidden
            )
          else {
            val ms = r.mentions.getOrElse(Nil).distinct
            MutationBoundary
              .auditedResult(p, "comment.create", r.entityType)(
                for {
                  cid <- CollabInboxRepo.addComment(p.userId, p.tenantId, r.entityType, r.entityId, p.userId, body, ms)
                  _ <- EventRepo.emit(
                    Envelope(
                      Events.Comment.Created,
                      Actor.user(p.userId),
                      Subject(r.entityType, r.entityId),
                      p.userId,
                      None,
                      Json.obj(
                        "commentId" -> cid.asJson,
                        "authorId" -> p.userId.asJson,
                        "mentions" -> ms.asJson,
                        "preview" -> body.take(140).asJson
                      ),
                      tenantId = p.tenantId
                    )
                  )
                  _ <- ms.traverse_ { uid =>
                    val payload = Json.obj(
                      "commentId" -> cid.asJson,
                      "entityType" -> r.entityType.asJson,
                      "entityId" -> r.entityId.asJson,
                      "authorId" -> p.userId.asJson,
                      "mentionedUserId" -> uid.asJson,
                      "preview" -> body.take(140).asJson
                    )
                    EventRepo.emit(Events.Comment.Mentioned, r.entityType, r.entityId, payload, p.tenantId).void
                  }
                  comments <- CollabInboxRepo.comments(p.tenantId, r.entityType, r.entityId)
                  row = comments.find(_.id == cid)
                } yield CommentView(
                  cid,
                  r.entityType,
                  r.entityId,
                  p.userId,
                  row.flatMap(_.authorName),
                  body,
                  ms,
                  row.map(_.createdAt.toString).getOrElse(""),
                  row.flatMap(_.updatedAt.map(_.toString))
                )
              )(
                targetIdOf = _ => Some(r.entityId),
                detailOf = cv => Json.obj("commentId" -> cv.id.asJson, "mentions" -> cv.mentions.asJson)
              )
              .map(Right(_): Out[CommentView])
          }
      } yield out).transact(xa)
  }

  def editComment(xa: Transactor[IO], p: Principal, id: UUID, r: EditCommentReq): IO[Out[CommentView]] = {
    val body = r.body.trim
    if (body.isEmpty) IO.pure(Left(unprocessable))
    else
      (for {
        existing <- CollabInboxRepo.comment(id, p.tenantId)
        out <- existing match {
          case None => (Left(notFound): Out[CommentView]).pure[ConnectionIO]
          case Some(c) if c.authorId != p.userId =>
            MutationBoundary.deny[ApiError, CommentView](p, "comment.edit", "comment", Some(id), err = forbidden)
          case Some(c) =>
            val newMentions = r.mentions.getOrElse(Nil).distinct
            val added = (newMentions.toSet -- c.mentions.toSet).toList
            MutationBoundary
              .audited(
                p,
                "comment.edit",
                "comment",
                Some(id),
                Json.obj("mentions" -> newMentions.asJson)
              )(
                for {
                  refs <-
                    sql"select entity_type, entity_id from entity_comments where id = $id and tenant_id = ${p.tenantId}"
                      .query[(String, UUID)]
                      .unique
                  (entityType, entityId) = refs
                  n <- CollabInboxRepo.updateComment(id, p.userId, body, newMentions, p.tenantId)
                  _ <-
                    if (n == 0) ().pure[ConnectionIO]
                    else
                      EventRepo
                        .emit(
                          Envelope(
                            Events.Comment.Edited,
                            Actor.user(p.userId),
                            Subject(entityType, entityId),
                            p.userId,
                            None,
                            Json.obj(
                              "commentId" -> id.asJson,
                              "authorId" -> p.userId.asJson,
                              "mentions" -> newMentions.asJson,
                              "preview" -> body.take(140).asJson
                            ),
                            tenantId = p.tenantId
                          )
                        )
                        .void
                  _ <- added.traverse_ { uid =>
                    val payload = Json.obj(
                      "commentId" -> id.asJson,
                      "entityType" -> entityType.asJson,
                      "entityId" -> entityId.asJson,
                      "authorId" -> p.userId.asJson,
                      "mentionedUserId" -> uid.asJson,
                      "preview" -> body.take(140).asJson
                    )
                    EventRepo.emit(Events.Comment.Mentioned, entityType, entityId, payload, p.tenantId).void
                  }
                  fresh <- CollabInboxRepo.comment(id, p.tenantId)
                } yield (n, entityType, entityId, fresh)
              )
              .map { case (n, entityType, entityId, fresh) =>
                if (n == 0) Left(forbidden): Out[CommentView]
                else
                  fresh
                    .map(f =>
                      Right(
                        CommentView(
                          f.id,
                          entityType,
                          entityId,
                          f.authorId,
                          f.authorName,
                          f.body,
                          f.mentions,
                          f.createdAt.toString,
                          f.updatedAt.map(_.toString)
                        )
                      ): Out[CommentView]
                    )
                    .getOrElse(Left(notFound))
              }
        }
      } yield out).transact(xa)
  }

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val getCommentsEndpoint = endpoint.get
    .securityIn(bearer)
    .in("api" / "comments")
    .in(query[String]("entityType"))
    .in(query[UUID]("entityId"))
    .errorOut(err)
    .out(jsonBody[List[CommentView]])
    .summary("Comments on any entity — generic Collab read")
  val addCommentEndpoint = endpoint.post
    .securityIn(bearer)
    .in("api" / "comments")
    .in(jsonBody[AddCommentReq])
    .errorOut(err)
    .out(jsonBody[CommentView])
    .summary("Add a comment on any entity — internal-only, mentions emit F34 events")
  val editCommentEndpoint = endpoint.patch
    .securityIn(bearer)
    .in("api" / "comments" / path[UUID]("id"))
    .in(jsonBody[EditCommentReq])
    .errorOut(err)
    .out(jsonBody[CommentView])
    .summary("Edit a comment — author-only; only NEW mentions notify")

  val listLinksEndpoint = endpoint.get
    .securityIn(bearer)
    .in("api" / "collab" / "links")
    .in(query[String]("entityType"))
    .in(query[UUID]("entityId"))
    .errorOut(err)
    .out(jsonBody[List[EntityLinkView]])
    .summary("List authorized cross-entity links for an entity (#39)")
  val searchLinkTargetsEndpoint = endpoint.get
    .securityIn(bearer)
    .in("api" / "collab" / "link-targets")
    .in(query[Option[String]]("q"))
    .in(query[Option[String]]("targetType"))
    .errorOut(err)
    .out(jsonBody[List[LinkTargetCandidate]])
    .summary("Search tenant-authorized assets, tasks, properties, vendors, and documents for linking (#39)")
  val addLinkEndpoint = endpoint.post
    .securityIn(bearer)
    .in("api" / "collab" / "links")
    .in(jsonBody[AddEntityLinkReq])
    .errorOut(err)
    .out(jsonBody[EntityLinkView])
    .summary("Attach an authorized entity link (#39)")
  val removeLinkEndpoint = endpoint.delete
    .securityIn(bearer)
    .in("api" / "collab" / "links" / path[UUID]("id"))
    .errorOut(err)
    .out(jsonBody[OkView])
    .summary("Remove an entity link (#39)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    getCommentsEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (et, eid) => comments(xa, p, et, eid) }),
    addCommentEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: AddCommentReq) => addComment(xa, p, r)),
    editCommentEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => editComment(xa, p, id, r) }),
    listLinksEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (et, eid) => listEntityLinks(xa, p, et, eid) }),
    searchLinkTargetsEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (q, tt) => searchLinkTargets(xa, p, q, tt) }),
    addLinkEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: AddEntityLinkReq) => addEntityLink(xa, p, r)),
    removeLinkEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => removeEntityLink(xa, p, id))
  )

  val endpoints: List[AnyEndpoint] = List(
    getCommentsEndpoint,
    addCommentEndpoint,
    editCommentEndpoint,
    listLinksEndpoint,
    searchLinkTargetsEndpoint,
    addLinkEndpoint,
    removeLinkEndpoint
  )
}
