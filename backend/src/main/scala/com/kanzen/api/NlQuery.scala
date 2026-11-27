package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Level}
import com.kanzen.lists.ListRepo
import com.kanzen.nl.{NlActionProposalRepo, NlProposalRow, NlQueryRepo, NlQueryService}
import com.kanzen.people.PeopleRepo
import com.kanzen.property.PropertyRepo
import com.kanzen.search.{EmbeddingProvider, HybridSearchService, SearchAccessFilter}
import com.kanzen.tasks.TaskRepo
import doobie.ConnectionIO
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.time.LocalDate
import java.util.UUID
import scala.util.Try

/** F32 / Issue #17 — Citation-aware, tenant/role/scope/privacy-filtered natural-language answers + guarded NL action
  * proposals requiring deterministic validation and explicit human confirmation.
  */
object NlQuery {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  val AbstentionThreshold: Double = 0.35
  val AbstentionMessage: String = "I couldn't find grounded household records to answer that."

  final case class QueryReq(prompt: String)
  final case class NlItem(title: String, subtitle: Option[String])

  final case class NlCitation(
      entityType: String,
      entityId: UUID,
      title: String,
      passage: String,
      documentId: Option[UUID],
      route: String
  )

  final case class NlActionProposal(
      proposalId: UUID,
      actionType: String,
      summary: String,
      fields: Map[String, String],
      status: String = "pending",
      requiresConfirmation: Boolean = true
  )

  final case class QueryResult(
      prompt: String,
      intent: String,
      answer: String,
      count: Option[Long],
      items: List[NlItem] = Nil,
      citations: List[NlCitation] = Nil,
      confidence: Double = 1.0,
      abstained: Boolean = false,
      proposedAction: Option[NlActionProposal] = None
  )

  final case class ConfirmProposalResult(
      proposalId: UUID,
      status: String,
      entityType: String,
      entityId: UUID,
      summary: String
  )

  final case class OkResult(ok: Boolean)

  private val forbidden: (StatusCode, ApiError) = (StatusCode.Forbidden, ApiError(403, "forbidden", "no access"))
  private val notFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such action proposal."))
  private val conflict: (StatusCode, ApiError) =
    (StatusCode.Conflict, ApiError(409, "conflict", "Proposal has already been decided."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))

  private def gbp(minor: Long): String = f"£${minor / 100}%,d"

  private def abstain(prompt: String, confidence: Double = 0.0, message: String = AbstentionMessage): Out[QueryResult] =
    Right(
      QueryResult(
        prompt = prompt,
        intent = "abstain",
        answer = message,
        count = None,
        items = Nil,
        citations = Nil,
        confidence = confidence,
        abstained = true,
        proposedAction = None
      )
    )

  private def ok(
      prompt: String,
      intent: String,
      answer: String,
      count: Option[Long],
      citations: List[NlCitation] = Nil,
      confidence: Double = 0.94
  ): Out[QueryResult] =
    Right(QueryResult(prompt, intent, answer, count, Nil, citations, confidence, abstained = false, None))

  private def okItems(
      prompt: String,
      intent: String,
      answer: String,
      items: List[NlItem],
      citations: List[NlCitation] = Nil,
      confidence: Double = 0.94
  ): Out[QueryResult] =
    Right(QueryResult(prompt, intent, answer, Some(items.size.toLong), items, citations, confidence, abstained = false))

  private def buildTaskProposal(
      p: Principal,
      ctx: SearchAccessFilter.AccessContext,
      prompt: String,
      title: String,
      dueOn: Option[LocalDate],
      priority: String
  ): ConnectionIO[Out[QueryResult]] = {
    if (!ctx.authz.can(Actions.byKey("task:create")))
      (Left(forbidden): Out[QueryResult]).pure[ConnectionIO]
    else {
      val cleanTitle = title.trim.take(200)
      if (cleanTitle.length < 3)
        abstain(prompt, 0.0, "Please provide a clear task title before creating a proposal.").pure[ConnectionIO]
      else
        for {
          props <- PropertyRepo.listForPrincipal(p.tenantId, p.userId)
          allowedTaskProps = SearchAccessFilter.effectivePropertyAllowlist(ctx, "task")
          scopedProps = props.filter(pr => allowedTaskProps.forall(_.contains(pr.id)))
          matchedProp = scopedProps.find(pr => cleanTitle.toLowerCase.contains(pr.name.toLowerCase.split("\\s+").head))
          projIdOpt <- matchedProp.flatTraverse(pr => PropertyRepo.taskProjectId(pr.id, p.tenantId))
          fieldsMap = List(
            Some("title" -> cleanTitle),
            Some("priority" -> priority),
            dueOn.map(d => "dueOn" -> d.toString),
            matchedProp.map(pr => "propertyId" -> pr.id.toString),
            matchedProp.map(pr => "propertyName" -> pr.name),
            projIdOpt.map(pid => "projectId" -> pid.toString)
          ).flatten.toMap
          dueLabel = dueOn.fold("")(d => s" (due $d)")
          propLabel = matchedProp.fold("")(pr => s" at ${pr.name}")
          summary = s"Create task “$cleanTitle”$propLabel$dueLabel"
          saved <- NlActionProposalRepo.create(
            tenantId = p.tenantId,
            createdBy = p.userId,
            prompt = prompt,
            actionType = "task.create",
            summary = summary,
            fields = fieldsMap.asJson
          )
        } yield Right(
          QueryResult(
            prompt = prompt,
            intent = "propose:task.create",
            answer = s"Ready to confirm: $summary. Nothing has been created yet.",
            count = None,
            items = Nil,
            citations = matchedProp.toList.map(pr =>
              NlCitation("property", pr.id, pr.name, s"Scoped property: ${pr.name}", None, s"/properties/${pr.id}")
            ),
            confidence = 0.95,
            abstained = false,
            proposedAction = Some(
              NlActionProposal(
                proposalId = saved.id,
                actionType = "task.create",
                summary = summary,
                fields = fieldsMap,
                status = "pending",
                requiresConfirmation = true
              )
            )
          )
        )
    }
  }

  private def buildListItemProposal(
      p: Principal,
      ctx: SearchAccessFilter.AccessContext,
      prompt: String,
      itemName: String,
      qty: Int,
      listHint: String
  ): ConnectionIO[Out[QueryResult]] = {
    val canPropose =
      ctx.authz.can(Actions.byKey("list:create")) ||
        ctx.authz.can(Actions.byKey("list:propose")) ||
        ctx.authz.can(Actions.byKey("list:edit"))
    if (!canPropose) (Left(forbidden): Out[QueryResult]).pure[ConnectionIO]
    else if (qty <= 0 || qty > 500 || itemName.trim.length < 2)
      abstain(prompt, 0.0, "Please specify a valid item name and quantity.").pure[ConnectionIO]
    else
      for {
        scope <- if (p.role == "staff") PeopleRepo.assigneeScope(p.userId, p.tenantId) else None.pure[ConnectionIO]
        lists <- ListRepo.lists(p.tenantId, scope)
        allowedListProps = SearchAccessFilter.effectivePropertyAllowlist(ctx, "list")
        scopedLists = lists.filter(l => l.propertyId.forall(pid => allowedListProps.forall(_.contains(pid))))
        hintLower = listHint.trim.toLowerCase
        matchedOpt = scopedLists
          .find(l => l.name.toLowerCase.contains(hintLower) || l.vendor.exists(_.toLowerCase.contains(hintLower)))
          .orElse(if (hintLower == "grocery" || hintLower == "shopping") scopedLists.headOption else None)
        res <- matchedOpt match {
          case None =>
            abstain(
              prompt,
              0.2,
              s"""I couldn't find an accessible shopping list matching "$listHint" to propose adding "$itemName"."""
            ).pure[ConnectionIO]
          case Some(targetList) =>
            val cleanItem = itemName.trim.take(160)
            val summary = s"Add ${qty}× “$cleanItem” to ${targetList.name}"
            val fieldsMap = Map(
              "listId" -> targetList.id.toString,
              "listName" -> targetList.name,
              "itemName" -> cleanItem,
              "qty" -> qty.toString
            )
            NlActionProposalRepo
              .create(
                tenantId = p.tenantId,
                createdBy = p.userId,
                prompt = prompt,
                actionType = "list_item.add",
                summary = summary,
                fields = fieldsMap.asJson
              )
              .map { saved =>
                Right(
                  QueryResult(
                    prompt = prompt,
                    intent = "propose:list_item.add",
                    answer = s"Ready to confirm: $summary. Nothing has been added yet.",
                    count = None,
                    items = Nil,
                    citations = List(
                      NlCitation(
                        "list",
                        targetList.id,
                        targetList.name,
                        s"Shopping list: ${targetList.name}",
                        None,
                        "/lists"
                      )
                    ),
                    confidence = 0.95,
                    abstained = false,
                    proposedAction = Some(
                      NlActionProposal(
                        proposalId = saved.id,
                        actionType = "list_item.add",
                        summary = summary,
                        fields = fieldsMap,
                        status = "pending",
                        requiresConfirmation = true
                      )
                    )
                  )
                ): Out[QueryResult]
              }
        }
      } yield res
  }

  def query(
      xa: Transactor[IO],
      p: Principal,
      prompt: String,
      parser: NlQueryService.IntentParser = NlQueryService.DeterministicIntentParser,
      embedder: EmbeddingProvider = EmbeddingProvider.fromEnvOrDefault()
  ): IO[Out[QueryResult]] =
    SearchAccessFilter.loadContext(p).transact(xa).flatMap { ctx =>
      val a = ctx.authz
      if (!a.can(Actions.byKey("search:view"))) IO.pure(Left(forbidden): Out[QueryResult])
      else
        parser.parse(prompt).flatMap {
          case NlQueryService.ForbiddenMutationIntent(reason) =>
            IO.pure(abstain(prompt, 0.0, reason))

          case NlQueryService.ProposeTaskIntent(title, dueOn, priority) =>
            buildTaskProposal(p, ctx, prompt, title, dueOn, priority).transact(xa)

          case NlQueryService.ProposeListItemIntent(itemName, qty, listHint) =>
            buildListItemProposal(p, ctx, prompt, itemName, qty, listHint).transact(xa)

          case NlQueryService.CountIntent(entity, filter) =>
            if (!a.canRead("asset")) IO.pure(Left(forbidden))
            else {
              val propScope = SearchAccessFilter.effectivePropertyAllowlist(ctx, "asset")
              (for {
                n <- NlQueryRepo.countAssets(filter, p.tenantId, propScope)
                sample <- NlQueryRepo.listAssetsWithIds(filter, p.tenantId, propScope)
              } yield {
                val cits = sample.take(3).map { case (id, title, maker, cat) =>
                  NlCitation(
                    "asset",
                    id,
                    title,
                    List(Some(title), maker, cat).flatten.mkString(" · "),
                    None,
                    s"/inventory/$id"
                  )
                }
                ok(prompt, s"count:$entity", s"$n ${filter.getOrElse(entity)}(s) in the registry.", Some(n), cits)
              }).transact(xa)
            }

          case NlQueryService.ListIntent(category) =>
            if (!a.canRead("asset")) IO.pure(Left(forbidden))
            else {
              val propScope = SearchAccessFilter.effectivePropertyAllowlist(ctx, "asset")
              NlQueryRepo.listAssetsWithIds(category, p.tenantId, propScope).transact(xa).map { rows =>
                val noun = category.getOrElse("asset")
                if (rows.isEmpty) ok(prompt, "list", s"No $noun found in the registry.", Some(0L))
                else {
                  val items = rows.map { case (_, title, maker, cat) =>
                    NlItem(
                      title,
                      List(maker, cat).flatten.distinct.mkString(" · ") match { case "" => None; case s => Some(s) }
                    )
                  }
                  val cits = rows.take(5).map { case (id, title, maker, cat) =>
                    NlCitation(
                      "asset",
                      id,
                      title,
                      List(Some(title), maker, cat).flatten.mkString(" · "),
                      None,
                      s"/inventory/$id"
                    )
                  }
                  okItems(prompt, "list", s"You own ${rows.size} $noun${if (rows.size == 1) "" else "s"}:", items, cits)
                }
              }
            }

          case NlQueryService.LastPurchaseIntent(category) =>
            if (!a.canRead("asset")) IO.pure(Left(forbidden))
            else {
              val propScope = SearchAccessFilter.effectivePropertyAllowlist(ctx, "asset")
              NlQueryRepo
                .lastPurchaseWithId(Some(category).filter(_ != "asset"), p.tenantId, propScope)
                .transact(xa)
                .map {
                  case Some((id, title, date)) =>
                    val ans = s"Last: $title${date.map(d => s" on $d").getOrElse("")}."
                    val cit = NlCitation("asset", id, title, ans, None, s"/inventory/$id")
                    ok(prompt, "last_purchase", ans, None, List(cit))
                  case None => ok(prompt, "last_purchase", "No matching purchase found.", None)
                }
            }

          case NlQueryService.WhereIsIntent(kw) =>
            if (!a.canRead("asset")) IO.pure(Left(forbidden))
            else if (kw.isEmpty) IO.pure(abstain(prompt, 0.0))
            else {
              val propScope = SearchAccessFilter.effectivePropertyAllowlist(ctx, "asset")
              NlQueryRepo.whereIsWithId(kw, p.tenantId, propScope).transact(xa).map {
                case Some((id, title, prop, loc)) =>
                  val where = List(prop, loc).flatten match {
                    case Nil => "no location on record"; case xs => xs.mkString(" · ")
                  }
                  val ans = s"$title — $where."
                  val cit = NlCitation("asset", id, title, ans, None, s"/inventory/$id")
                  ok(prompt, "where_is", ans, None, List(cit))
                case None => abstain(prompt, 0.15)
              }
            }

          case NlQueryService.CategoryValueIntent(cat) =>
            if (!a.canRead("asset") || !a.canRead("asset", Some("market_value"))) IO.pure(Left(forbidden))
            else {
              val propScope = SearchAccessFilter.effectivePropertyAllowlist(ctx, "asset")
              NlQueryRepo.categoryValue(cat, p.tenantId, propScope).transact(xa).map { case (sum, cnt) =>
                if (cnt == 0L) ok(prompt, "category_value", s"No $cat assets with a recorded value.", Some(0L))
                else
                  ok(
                    prompt,
                    "category_value",
                    s"Your $cat assets are worth ${gbp(sum)} ($cnt asset(s), acquisition value).",
                    Some(cnt)
                  )
              }
            }

          case NlQueryService.ValueByCategoryIntent() =>
            if (!a.canRead("asset") || !a.canRead("asset", Some("market_value"))) IO.pure(Left(forbidden))
            else {
              val propScope = SearchAccessFilter.effectivePropertyAllowlist(ctx, "asset")
              NlQueryRepo.valueByCategory(p.tenantId, propScope).transact(xa).map { rows =>
                val total = rows.map(_._2).sum
                val txt =
                  if (rows.isEmpty) "No costed assets yet."
                  else rows.map { case (c, v) => s"$c ${gbp(v)}" }.mkString(", ") + s" (total ${gbp(total)})."
                ok(prompt, "value_by_category", s"By category: $txt", Some(rows.size.toLong))
              }
            }

          case NlQueryService.SpendIntent(category, monthsN) =>
            if (!a.canRead("expense")) IO.pure(Left(forbidden))
            else {
              val propScope = SearchAccessFilter.effectivePropertyAllowlist(ctx, "expense")
              (for {
                spendPair <- NlQueryRepo.spendTotal(category, monthsN, p.tenantId, propScope)
                top <- NlQueryRepo.topExpenses(category, monthsN, p.tenantId, propScope)
              } yield {
                val (sum, cnt) = spendPair
                val onCat = category.map(c => s" on $c").getOrElse("")
                val window = if (monthsN == 1) "the last month" else s"the last $monthsN months"
                val cits = top.map { case (eid, label, amt, ccy) =>
                  NlCitation("expense", eid, label, f"$label — $ccy ${amt / 100.0}%.2f", None, "/finance")
                }
                ok(prompt, "spend", s"${gbp(sum)}$onCat across $cnt approved expense(s) in $window.", Some(cnt), cits)
              }).transact(xa)
            }

          case NlQueryService.DueSoonIntent(daysN) =>
            val canTask = a.canRead("task")
            val canMaint = a.canRead("maintenance")
            if (!canTask && !canMaint) IO.pure(Left(forbidden))
            else {
              val taskPropScope = SearchAccessFilter.effectivePropertyAllowlist(ctx, "task")
              (for {
                staffScope <-
                  if (p.role == "staff") PeopleRepo.assigneeScope(p.userId, p.tenantId) else None.pure[ConnectionIO]
                duePair <- NlQueryRepo.dueSoonCount(
                  daysN,
                  p.tenantId,
                  includeTasks = canTask,
                  includeMaint = canMaint && p.role != "staff",
                  taskAllowedProps = taskPropScope,
                  assigneePersonId = staffScope.map(_.personId)
                )
              } yield {
                val (tasks, maint) = duePair
                ok(
                  prompt,
                  "due_soon",
                  s"${tasks + maint} due in the next $daysN days ($tasks task(s), $maint maintenance).",
                  Some(tasks + maint)
                )
              }).transact(xa)
            }

          case NlQueryService.ServiceDueIntent(kw) =>
            if (!a.canRead("maintenance") && !a.canRead("asset")) IO.pure(Left(forbidden))
            else if (kw.isEmpty) IO.pure(abstain(prompt, 0.0))
            else {
              val propScope = SearchAccessFilter.effectivePropertyAllowlist(ctx, "asset")
              NlQueryRepo.serviceDueForAssetWithId(kw, p.tenantId, propScope).transact(xa).map {
                case Some((id, title, Some(due), vendor)) =>
                  val by = vendor.map(v => s" with $v").getOrElse("")
                  val ans = s"$title is next due a service on $due$by."
                  ok(
                    prompt,
                    "service_due",
                    ans,
                    None,
                    List(NlCitation("asset", id, title, ans, None, s"/inventory/$id"))
                  )
                case Some((id, title, None, _)) =>
                  val ans = s"$title has a service plan, but no date is scheduled yet."
                  ok(
                    prompt,
                    "service_due",
                    ans,
                    None,
                    List(NlCitation("asset", id, title, ans, None, s"/inventory/$id"))
                  )
                case None => abstain(prompt, 0.2)
              }
            }

          case NlQueryService.InsuranceAmountIntent(kw) =>
            if (!a.canRead("asset") || !a.canRead("asset", Some("insured_value"))) IO.pure(Left(forbidden))
            else if (kw.isEmpty) IO.pure(abstain(prompt, 0.0))
            else {
              val propScope = SearchAccessFilter.effectivePropertyAllowlist(ctx, "asset")
              NlQueryRepo.insuranceForAssetWithId(kw, p.tenantId, propScope).transact(xa).map {
                case Some((id, title, insured, value, insurer, renewal)) =>
                  if (!insured) ok(prompt, "insurance", s"$title is recorded as not currently insured.", None)
                  else {
                    val who = insurer.map(i => s" with $i").getOrElse("")
                    val cover = value.map(v => s" for ${gbp(v)} of cover").getOrElse("")
                    val ren = renewal.map(r => s", renewing $r").getOrElse("")
                    val ans = s"$title is insured$who$cover$ren."
                    ok(
                      prompt,
                      "insurance",
                      ans,
                      value,
                      List(NlCitation("asset", id, title, ans, None, s"/inventory/$id"))
                    )
                  }
                case None => abstain(prompt, 0.2)
              }
            }

          case NlQueryService.LastActivityIntent(kw) =>
            if (!a.canRead("calendar")) IO.pure(Left(forbidden))
            else if (kw.isEmpty) IO.pure(abstain(prompt, 0.0))
            else
              NlQueryRepo.lastActivityForPerson(NlQueryService.stem(kw), p.tenantId).transact(xa).map {
                case Some((title, date, isPast)) =>
                  val rel = if (isPast) s"last on record $date" else s"next scheduled $date"
                  ok(prompt, "last_activity", s"$title — $rel.", None)
                case None => abstain(prompt, 0.2)
              }

          case NlQueryService.Unknown(_) =>
            HybridSearchService.retrieve(xa, p, prompt, limit = 5, embedder = embedder).map { bundle =>
              if (bundle.hits.isEmpty || bundle.topConfidence < AbstentionThreshold) {
                abstain(prompt, bundle.topConfidence)
              } else {
                val best = bundle.hits.head
                val citations = bundle.hits.take(4).map { ev =>
                  NlCitation(
                    entityType = ev.entityType,
                    entityId = ev.entityId,
                    title = ev.title,
                    passage = ev.passage,
                    documentId = ev.sourceDocumentId,
                    route = ev.route
                  )
                }
                val answerSummary =
                  if (best.passage.nonEmpty && best.passage != best.title) s"${best.title}: ${best.passage}"
                  else best.title
                Right(
                  QueryResult(
                    prompt = prompt,
                    intent = "rag",
                    answer = answerSummary,
                    count = Some(citations.size.toLong),
                    items = bundle.hits.take(3).map(h => NlItem(h.title, Some(h.passage))),
                    citations = citations,
                    confidence = bundle.topConfidence,
                    abstained = false,
                    proposedAction = None
                  )
                )
              }
            }
        }
    }

  private def executeProposal(
      p: Principal,
      ctx: SearchAccessFilter.AccessContext,
      prop: NlProposalRow
  ): ConnectionIO[Out[(String, UUID)]] = {
    val fields = prop.fields.as[Map[String, String]].getOrElse(Map.empty)
    prop.actionType match {
      case "task.create" =>
        val title = fields.getOrElse("title", "").trim
        val priority = fields.getOrElse("priority", "normal")
        val dueOn = fields.get("dueOn").flatMap(s => Try(LocalDate.parse(s)).toOption)
        val projectIdOpt = fields.get("projectId").flatMap(s => Try(UUID.fromString(s)).toOption)
        val propIdOpt = fields.get("propertyId").flatMap(s => Try(UUID.fromString(s)).toOption)
        val propAllowed = propIdOpt.forall { pid =>
          ctx.authz.canInProperty(Level.Write, "task", pid) &&
          SearchAccessFilter.effectivePropertyAllowlist(ctx, "task").forall(_.contains(pid))
        }
        if (!ctx.authz.can(Actions.byKey("task:create")) || !propAllowed)
          MutationBoundary.deny(
            p,
            "nl.proposal.confirm",
            "nl_action_proposal",
            Some(prop.id),
            Json.obj("actionType" -> prop.actionType.asJson),
            forbidden
          )
        else if (title.isEmpty)
          (Left(badReq("Proposal missing task title")): Out[(String, UUID)]).pure[ConnectionIO]
        else {
          val createTx = projectIdOpt match {
            case Some(projId) => TaskRepo.createTask(p.tenantId, projId, title, dueOn, None, priority, None)
            case None => TaskRepo.createUnfiled(p.tenantId, title, dueOn, priority, None)
          }
          createTx.map(t => Right(("task", t.id)): Out[(String, UUID)])
        }

      case "list_item.add" =>
        val canList =
          ctx.authz.can(Actions.byKey("list:create")) ||
            ctx.authz.can(Actions.byKey("list:propose")) ||
            ctx.authz.can(Actions.byKey("list:edit"))
        val listIdOpt = fields.get("listId").flatMap(s => Try(UUID.fromString(s)).toOption)
        val itemName = fields.getOrElse("itemName", "").trim
        val qty = fields.get("qty").flatMap(s => Try(s.toInt).toOption).getOrElse(1)
        if (!canList)
          MutationBoundary.deny(
            p,
            "nl.proposal.confirm",
            "nl_action_proposal",
            Some(prop.id),
            Json.obj("actionType" -> prop.actionType.asJson),
            forbidden
          )
        else
          listIdOpt match {
            case None => (Left(badReq("Proposal missing listId")): Out[(String, UUID)]).pure[ConnectionIO]
            case Some(listId) =>
              ListRepo.listExists(listId, p.tenantId).flatMap { exists =>
                if (!exists) (Left(notFound): Out[(String, UUID)]).pure[ConnectionIO]
                else
                  ListRepo
                    .addItem(
                      listId = listId,
                      name = itemName,
                      qty = qty,
                      recurring = false,
                      url = None,
                      category = None,
                      note = Some("Added via Kanzen Ask"),
                      estPriceMinor = None,
                      addedBy = Some(p.userId),
                      proposedByStaff = p.role == "staff",
                      tenantId = p.tenantId
                    )
                    .map(it => Right(("list_item", it.id)): Out[(String, UUID)])
              }
          }

      case other =>
        (Left(badReq(s"Unsupported proposal actionType: $other")): Out[(String, UUID)]).pure[ConnectionIO]
    }
  }

  def confirmProposal(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[ConfirmProposalResult]] =
    (for {
      ctx <- SearchAccessFilter.loadContext(p)
      rowOpt <- NlActionProposalRepo.find(id, p.tenantId)
      res <- rowOpt match {
        case None => (Left(notFound): Out[ConfirmProposalResult]).pure[ConnectionIO]
        case Some(prop) if prop.createdBy != p.userId && p.role != "principal" =>
          MutationBoundary.deny[ApiError, ConfirmProposalResult](
            p,
            "nl.proposal.confirm",
            "nl_action_proposal",
            Some(id),
            Json.obj("reason" -> "not_owner".asJson),
            forbidden
          )
        case Some(prop) if prop.status != "pending" =>
          (Left(conflict): Out[ConfirmProposalResult]).pure[ConnectionIO]
        case Some(prop) =>
          executeProposal(p, ctx, prop).flatMap {
            case Left(err) => (Left(err): Out[ConfirmProposalResult]).pure[ConnectionIO]
            case Right((entType, entId)) =>
              MutationBoundary
                .auditedResult(p, "nl.proposal.confirm", entType)(
                  NlActionProposalRepo
                    .markConfirmed(id, p.tenantId, p.userId, entType, entId)
                    .as(ConfirmProposalResult(id, "confirmed", entType, entId, prop.summary))
                )(
                  targetIdOf = r => Some(r.entityId),
                  detailOf = r =>
                    Json.obj(
                      "proposalId" -> r.proposalId.asJson,
                      "actionType" -> prop.actionType.asJson,
                      "summary" -> r.summary.asJson
                    ),
                  emitEventOf = r =>
                    Some(
                      (
                        s"$entType.created",
                        r.entityId,
                        None,
                        Json.obj("proposalId" -> r.proposalId.asJson, "summary" -> r.summary.asJson)
                      )
                    )
                )
                .map(Right(_): Out[ConfirmProposalResult])
          }
      }
    } yield res).transact(xa)

  def dismissProposal(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[OkResult]] =
    (for {
      rowOpt <- NlActionProposalRepo.find(id, p.tenantId)
      res <- rowOpt match {
        case None => (Left(notFound): Out[OkResult]).pure[ConnectionIO]
        case Some(prop) if prop.createdBy != p.userId && p.role != "principal" =>
          MutationBoundary.deny[ApiError, OkResult](
            p,
            "nl.proposal.dismiss",
            "nl_action_proposal",
            Some(id),
            Json.obj("reason" -> "not_owner".asJson),
            forbidden
          )
        case Some(prop) if prop.status != "pending" =>
          (Left(conflict): Out[OkResult]).pure[ConnectionIO]
        case Some(prop) =>
          MutationBoundary
            .audited(
              p,
              "nl.proposal.dismiss",
              "nl_action_proposal",
              Some(id),
              Json.obj("actionType" -> prop.actionType.asJson)
            )(
              NlActionProposalRepo.markDismissed(id, p.tenantId, p.userId).map(n => OkResult(n > 0))
            )
            .map(Right(_): Out[OkResult])
      }
    } yield res).transact(xa)

  private val err = statusCode.and(jsonBody[ApiError])
  private def bearer = auth.bearer[String]()

  val queryEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "nl" / "query")
    .in(jsonBody[QueryReq])
    .errorOut(err)
    .out(jsonBody[QueryResult])
    .summary("Citation-aware, permission-filtered natural-language query & guarded action proposer")

  val confirmProposalEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "nl" / "proposals" / path[UUID]("id") / "confirm")
    .errorOut(err)
    .out(jsonBody[ConfirmProposalResult])
    .summary("Confirm and execute a pending guarded natural-language action proposal")

  val dismissProposalEndpoint = sttp.tapir.endpoint.post
    .securityIn(bearer)
    .in("api" / "nl" / "proposals" / path[UUID]("id") / "dismiss")
    .errorOut(err)
    .out(jsonBody[OkResult])
    .summary("Dismiss a pending natural-language action proposal")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    queryEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: QueryReq) => query(xa, p, r.prompt)),
    confirmProposalEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => confirmProposal(xa, p, id)),
    dismissProposalEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => dismissProposal(xa, p, id))
  )

  val endpoints: List[AnyEndpoint] = List(queryEndpoint, confirmProposalEndpoint, dismissProposalEndpoint)
}
