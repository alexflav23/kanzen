package com.kanzen.unfurl

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.auth.Principal
import com.kanzen.authz.{Actions, Authorizer, Authz, Scope}
import com.kanzen.docs.DocumentRepo
import com.kanzen.inbox.CollabInboxRepo
import com.kanzen.media.Thumbnails
import com.kanzen.people.{AssigneeScope, PeopleRepo}
import com.kanzen.property.PropertyRepo
import com.kanzen.s3.ObjectStore
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor

import java.net.{URI, URLDecoder}
import java.nio.charset.StandardCharsets
import java.util.UUID
import scala.util.Try

final case class UnfurlPreview(
    entityType: String,
    entityId: UUID,
    title: String,
    subtitle: Option[String],
    thumbnailUrl: Option[String],
    href: String
)

final case class ParsedKanzenUrl(
    entityType: String,
    entityId: UUID,
    canonicalHref: String
)

/** W9.4b-iii / Issue #28 — Authorized internal URL unfurl service.
  *
  * Enforces the **strict no-leak invariant**: unrecognized URLs, external domains, nonexistent IDs, soft-deleted rows,
  * cross-tenant records, and forbidden/out-of-scope records ALL resolve to `None`, which `api.Unfurl` translates into
  * the exact same uniform `404 {"error":"unfurl_unavailable"}` response with zero metadata or thumbnail leakage.
  */
object UnfurlService {

  private val PreviewTtlSeconds = 300

  private def parseUuid(raw: String): Option[UUID] =
    Try(UUID.fromString(raw.trim)).toOption

  private def isAllowedKanzenHost(hostOpt: Option[String]): Boolean =
    hostOpt match {
      case None => true // relative URL
      case Some(rawHost) =>
        val h = rawHost.trim.toLowerCase
        h.isEmpty ||
        h == "localhost" ||
        h == "127.0.0.1" ||
        h.contains("kanzen")
    }

  private def queryParam(rawQuery: Option[String], key: String): Option[String] =
    rawQuery.flatMap { q =>
      q.split("&")
        .iterator
        .map(_.split("=", 2))
        .collectFirst {
          case Array(k, v) if k == key =>
            Try(URLDecoder.decode(v, StandardCharsets.UTF_8.name())).getOrElse(v)
        }
    }

  /** Parse a relative or absolute Kanzen URL into `(entityType, entityId, canonicalHref)`. */
  def parseUrl(rawUrl: String): Option[ParsedKanzenUrl] = {
    val trimmed = Option(rawUrl).map(_.trim).getOrElse("")
    if (trimmed.isEmpty || trimmed.length > 2048) None
    else
      Try(new URI(trimmed)).toOption.flatMap { uri =>
        val schemeOk = Option(uri.getScheme).forall(s => s.equalsIgnoreCase("http") || s.equalsIgnoreCase("https"))
        val hostOpt = Option(uri.getHost)
        if (!schemeOk || (uri.isAbsolute && hostOpt.isEmpty) || !isAllowedKanzenHost(hostOpt)) None
        else {
          val path = Option(uri.getPath).getOrElse("").stripPrefix("/").stripSuffix("/")
          val segments = if (path.isEmpty) Nil else path.split("/").toList
          val qOpt = Option(uri.getRawQuery)

          segments match {
            case List("inventory", idStr) =>
              parseUuid(idStr).map(id => ParsedKanzenUrl("asset", id, s"/inventory/$id"))
            case List("vehicles", idStr) =>
              parseUuid(idStr).map(id => ParsedKanzenUrl("asset", id, s"/inventory/$id"))
            case List("tasks", idStr) =>
              parseUuid(idStr).map(id => ParsedKanzenUrl("task", id, s"/tasks/$id"))
            case List("tasks") =>
              queryParam(qOpt, "id").flatMap(parseUuid).map(id => ParsedKanzenUrl("task", id, s"/tasks/$id"))
            case List("properties", idStr) =>
              parseUuid(idStr).map(id => ParsedKanzenUrl("property", id, s"/properties/$id"))
            case List("people", idStr) =>
              parseUuid(idStr).map(id => ParsedKanzenUrl("person", id, s"/people/$id"))
            case List("calendar") =>
              queryParam(qOpt, "event")
                .flatMap(parseUuid)
                .map(id => ParsedKanzenUrl("calendar", id, s"/calendar?event=$id"))
            case List("calendar", idStr) =>
              parseUuid(idStr).map(id => ParsedKanzenUrl("calendar", id, s"/calendar?event=$id"))
            case List("inbox") =>
              queryParam(qOpt, "thread")
                .flatMap(parseUuid)
                .map(id => ParsedKanzenUrl("thread", id, s"/inbox?thread=$id"))
            case List("inbox", idStr) =>
              parseUuid(idStr).map(id => ParsedKanzenUrl("thread", id, s"/inbox?thread=$id"))
            case List("lists", idStr) =>
              parseUuid(idStr).map(id => ParsedKanzenUrl("list", id, s"/lists/$id"))
            case List("vendors", idStr) =>
              parseUuid(idStr).map(id => ParsedKanzenUrl("vendor", id, s"/vendors/$id"))
            case List("documents", idStr) =>
              parseUuid(idStr).map(id => ParsedKanzenUrl("document", id, s"/documents/$id"))
            case List("collections", idStr) =>
              parseUuid(idStr).map(id => ParsedKanzenUrl("collection", id, s"/collections/$id"))
            case List("products", idStr) =>
              parseUuid(idStr).map(id => ParsedKanzenUrl("product", id, s"/products/$id"))
            case _ =>
              None
          }
        }
      }
  }

  private final case class ResolvedMeta(
      title: String,
      subtitle: Option[String],
      heroDocId: Option[UUID]
  )

  private def staffScope(p: Principal): ConnectionIO[Option[AssigneeScope]] =
    if (p.role == "staff") PeopleRepo.assigneeScope(p.userId, p.tenantId)
    else Option.empty[AssigneeScope].pure[ConnectionIO]

  private def resolveAuthorizedMeta(
      p: Principal,
      authz: Authorizer,
      scopedProps: Set[UUID],
      parsed: ParsedKanzenUrl
  ): ConnectionIO[Option[ResolvedMeta]] = {
    val tid = p.tenantId
    val id = parsed.entityId

    parsed.entityType match {
      case "asset" =>
        if (!authz.can(Actions.byKey("asset:view"))) Option.empty[ResolvedMeta].pure[ConnectionIO]
        else {
          val ownOnly = authz.scopeFor(Actions.byKey("asset:view")) == Scope.Own
          sql"""select a.title, a.maker, c.name, a.hero_document_id, a.owner_id, l.property_id
                from assets a
                left join categories c on c.id = a.category_id and c.tenant_id = $tid
                left join locations l on l.id = a.location_id and l.tenant_id = $tid
                where a.id = $id and a.tenant_id = $tid and a.deleted_at is null"""
            .query[(String, Option[String], Option[String], Option[UUID], Option[UUID], Option[UUID])]
            .option
            .map(_.collect {
              case (title, maker, catName, heroDocId, ownerOpt, propOpt)
                  if (!ownOnly || ownerOpt.contains(p.userId)) && propOpt.forall(scopedProps.contains) =>
                val sub = List(catName, maker).flatten.map(_.trim).filter(_.nonEmpty) match {
                  case Nil => None
                  case parts => Some(parts.mkString(" · "))
                }
                ResolvedMeta(title, sub, heroDocId)
            })
        }

      case "task" =>
        if (!authz.can(Actions.byKey("task:view"))) Option.empty[ResolvedMeta].pure[ConnectionIO]
        else
          for {
            scOpt <- staffScope(p)
            inStaffScope <- scOpt match {
              case Some(sc) => com.kanzen.tasks.TaskRepo.inScope(id, sc, tid)
              case None => true.pure[ConnectionIO]
            }
            rowOpt <-
              if (!inStaffScope)
                Option.empty[(String, String, Option[java.time.LocalDate], Option[UUID])].pure[ConnectionIO]
              else
                sql"""select t.title, t.status, t.due_on, tp.property_id
                      from tasks t
                      left join task_projects tp on tp.id = t.project_id and tp.tenant_id = $tid
                      where t.id = $id and t.tenant_id = $tid and t.status <> 'cancelled'"""
                  .query[(String, String, Option[java.time.LocalDate], Option[UUID])]
                  .option
          } yield rowOpt.collect {
            case (title, status, dueOpt, propOpt) if propOpt.forall(scopedProps.contains) =>
              val sub = Some(List(Some(status), dueOpt.map(_.toString)).flatten.mkString(" · ")).filter(_.nonEmpty)
              ResolvedMeta(title, sub, None)
          }

      case "property" =>
        if (!authz.can(Actions.byKey("property:view")) || !scopedProps.contains(id))
          Option.empty[ResolvedMeta].pure[ConnectionIO]
        else
          sql"""select p.name, p.jurisdiction,
                  (select d.id from documents d
                   where d.tenant_id = $tid and d.property_id = p.id and d.deleted_at is null
                     and lower(coalesce(d.content_type, '')) like 'image/%'
                   order by d.created_at desc limit 1)
                from properties p
                where p.id = $id and p.tenant_id = $tid and p.deleted_at is null"""
            .query[(String, Option[String], Option[UUID])]
            .option
            .map(_.map { case (name, jur, docOpt) => ResolvedMeta(name, jur.filter(_.nonEmpty), docOpt) })

      case "person" =>
        if (!authz.can(Actions.byKey("person:view"))) Option.empty[ResolvedMeta].pure[ConnectionIO]
        else
          sql"""select u.display_name, u.role, u.photo_document_id, u.status
                from users u
                where u.id = $id and u.tenant_id = $tid"""
            .query[(String, String, Option[UUID], String)]
            .option
            .map(_.collect {
              case (name, role, photoDocId, status) if status != "removed" && status != "deleted" =>
                // Never include HR-private salary/leave notes in unfurl subtitle
                ResolvedMeta(name, Some(role), photoDocId)
            })

      case "calendar" =>
        if (!authz.can(Actions.byKey("calendar:view"))) Option.empty[ResolvedMeta].pure[ConnectionIO]
        else
          sql"""select title, start_on, category, property_id
                from calendar_event_refs
                where id = $id and tenant_id = $tid and deleted_at is null"""
            .query[(String, Option[java.time.LocalDate], Option[String], Option[UUID])]
            .option
            .map(_.collect {
              case (title, startOn, catOpt, propOpt) if propOpt.forall(scopedProps.contains) =>
                val sub = List(catOpt, startOn.map(_.toString)).flatten.filter(_.nonEmpty) match {
                  case Nil => None
                  case parts => Some(parts.mkString(" · "))
                }
                ResolvedMeta(title, sub, None)
            })

      case "thread" =>
        if (!authz.can(Actions.byKey("inbox:view"))) Option.empty[ResolvedMeta].pure[ConnectionIO]
        else
          for {
            sc <- staffScope(p)
            vis <- CollabInboxRepo.visible(id, tid, sc, p.role)
            rowOpt <-
              if (!vis) Option.empty[(String, String)].pure[ConnectionIO]
              else
                sql"""select coalesce(subject, '(No subject)'), status
                      from email_threads
                      where id = $id and tenant_id = $tid"""
                  .query[(String, String)]
                  .option
          } yield rowOpt.map { case (subj, st) => ResolvedMeta(subj, Some(st), None) }

      case "list" =>
        if (!authz.can(Actions.byKey("list:view"))) Option.empty[ResolvedMeta].pure[ConnectionIO]
        else
          for {
            sc <- staffScope(p)
            lists <- com.kanzen.lists.ListRepo.lists(tid, sc)
          } yield lists.find(_.id == id).filter(l => l.propertyId.forall(scopedProps.contains)).map { l =>
            val sub = List(Some(l.`type`), l.vendor).flatten.filter(_.nonEmpty).mkString(" · ")
            ResolvedMeta(l.name, Option(sub).filter(_.nonEmpty), None)
          }

      case "vendor" =>
        if (!authz.can(Actions.byKey("vendor:view"))) Option.empty[ResolvedMeta].pure[ConnectionIO]
        else
          sql"""select name, trade
                from vendors
                where id = $id and tenant_id = $tid and deleted_at is null"""
            .query[(String, Option[String])]
            .option
            .map(_.map { case (name, trade) => ResolvedMeta(name, trade.filter(_.nonEmpty), None) })

      case "document" =>
        if (!authz.can(Actions.byKey("document:view"))) Option.empty[ResolvedMeta].pure[ConnectionIO]
        else
          DocumentRepo.find(id, tid).map {
            _.filter(d => DocumentRepo.canAccessDocument(p, authz, scopedProps, d)).map { d =>
              val isImg = d.contentType.exists(_.trim.toLowerCase.startsWith("image/"))
              ResolvedMeta(d.name, Some(d.category), if (isImg) Some(d.id) else None)
            }
          }

      case "collection" =>
        if (!authz.can(Actions.byKey("asset:view"))) Option.empty[ResolvedMeta].pure[ConnectionIO]
        else
          sql"""select c.name, c.description,
                  (select a.hero_document_id
                   from collection_members cm
                   join assets a on a.id = cm.asset_id and a.tenant_id = $tid and a.deleted_at is null
                   where cm.collection_id = c.id and cm.tenant_id = $tid and a.hero_document_id is not null
                   order by a.title limit 1)
                from collections c
                where c.id = $id and c.tenant_id = $tid and c.deleted_at is null"""
            .query[(String, Option[String], Option[UUID])]
            .option
            .map(_.map { case (name, desc, heroOpt) => ResolvedMeta(name, desc.filter(_.nonEmpty), heroOpt) })

      case "product" =>
        if (!authz.can(Actions.byKey("product:view"))) Option.empty[ResolvedMeta].pure[ConnectionIO]
        else
          sql"""select name, preferred_spec, unit, property_id
                from products
                where id = $id and tenant_id = $tid and deleted_at is null"""
            .query[(String, Option[String], Option[String], Option[UUID])]
            .option
            .map(_.collect {
              case (name, spec, unit, propOpt) if propOpt.forall(scopedProps.contains) =>
                val sub = List(spec, unit).flatten.filter(_.nonEmpty) match {
                  case Nil => None
                  case parts => Some(parts.mkString(" · "))
                }
                ResolvedMeta(name, sub, None)
            })

      case _ =>
        Option.empty[ResolvedMeta].pure[ConnectionIO]
    }
  }

  /** Resolve a Kanzen URL for `p`. Returns `None` on any invalid, missing, deleted, cross-tenant, or forbidden URL. */
  def unfurl(
      xa: Transactor[IO],
      storeOpt: Option[ObjectStore],
      p: Principal,
      rawUrl: String
  ): IO[Option[UnfurlPreview]] =
    parseUrl(rawUrl) match {
      case None => IO.pure(None)
      case Some(parsed) =>
        (for {
          authz <- Authz.forUser(p.userId, p.role, p.tenantId)
          scopedProps <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
          metaOpt <- resolveAuthorizedMeta(p, authz, scopedProps, parsed)
        } yield (authz, scopedProps, metaOpt)).transact(xa).flatMap {
          case (_, _, None) => IO.pure(None)
          case (authz, scopedProps, Some(meta)) =>
            val thumbIo: IO[Option[String]] = meta.heroDocId match {
              case None => IO.pure(None)
              case Some(docId) =>
                DocumentRepo
                  .resolvePhotoUrls(
                    storeOpt = storeOpt,
                    xa = xa,
                    p = p,
                    authz = authz,
                    scopedProperties = scopedProps,
                    docIds = Set(docId),
                    ttlSeconds = PreviewTtlSeconds,
                    sizeOpt = Some("medium")
                  )
                  .map(_.get(docId))
            }
            thumbIo.map { thumbOpt =>
              Some(
                UnfurlPreview(
                  entityType = parsed.entityType,
                  entityId = parsed.entityId,
                  title = meta.title,
                  subtitle = meta.subtitle,
                  thumbnailUrl = thumbOpt,
                  href = parsed.canonicalHref
                )
              )
            }
        }
    }
}
