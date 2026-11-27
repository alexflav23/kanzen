package com.kanzen.api

import cats.data.NonEmptyList
import cats.effect.IO
import cats.syntax.all._
import com.kanzen.asset.{
  Asset,
  AssetRepo,
  CustodyHistoryRow,
  LocationHistoryRow,
  TemplateRepo,
  TemplateService,
  ValuationRepo
}
import com.kanzen.audit.MutationBoundary
import com.kanzen.events.Events
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz, Scope}
import com.kanzen.docs.DocumentRepo
import com.kanzen.media.Thumbnails
import com.kanzen.property.PropertyRepo
import com.kanzen.s3.ObjectStore
import doobie.ConnectionIO
import doobie.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.syntax._
import io.circe.generic.auto._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.time.LocalDate
import java.util.UUID

/** F04 — the asset registry, strictly tenant-scoped and audited via `MutationBoundary`. */
object Assets {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  private val viewA = Actions.byKey("asset:view")
  private val createA = Actions.byKey("asset:create")
  private val editA = Actions.byKey("asset:edit")
  private val moveA = Actions.byKey("asset:move")
  private val custodyA = Actions.byKey("asset:custody")
  private val heroA = Actions.byKey("asset:set_hero")

  private val MODES = Set("unique", "grouped_quantity", "structured_set")
  private val STATUSES = Set("owned", "sold", "gifted", "lost", "stolen", "archived")

  final case class TagRef(id: UUID, name: String)

  final case class AssetView(
      id: UUID,
      title: String,
      maker: Option[String],
      categoryId: Option[UUID],
      trackingMode: String,
      quantity: Int,
      ownershipStatus: String,
      acquisitionCostMinor: Option[Long],
      acquisitionCurrency: Option[String],
      propertyId: Option[UUID],
      locationId: Option[UUID] = None,
      heroUrl: Option[String] = None,
      attributes: Json = Json.obj(),
      tags: List[TagRef] = Nil,
      hasPhoto: Boolean = false
  )
  final case class AssetDetail(
      id: UUID,
      title: String,
      maker: Option[String],
      categoryId: Option[UUID],
      vertical: Option[String],
      trackingMode: String,
      quantity: Int,
      parentAssetId: Option[UUID],
      acquisitionCostMinor: Option[Long],
      acquisitionCurrency: Option[String],
      acquisitionDate: Option[LocalDate],
      ownershipStatus: String,
      locationId: Option[UUID],
      attributes: Json,
      custodyStatus: String,
      heroDocumentId: Option[UUID],
      locationName: Option[String] = None,
      propertyName: Option[String] = None,
      marketValueMinor: Option[Long] = None,
      insuredValueMinor: Option[Long] = None,
      valuationCurrency: Option[String] = None,
      heroUrl: Option[String] = None
  )
  final case class CategoryView(id: UUID, name: String, parentId: Option[UUID])
  final case class MoveReq(locationId: Option[UUID], note: Option[String])
  final case class CustodyReq(custodyStatus: String, note: Option[String])
  final case class HeroReq(documentId: UUID)
  final case class LocationHistoryView(
      id: UUID,
      locationName: Option[String],
      propertyName: Option[String],
      movedBy: Option[String],
      movedAt: String,
      note: Option[String]
  )
  final case class CustodyHistoryView(
      id: UUID,
      custodyStatus: String,
      changedBy: Option[String],
      changedAt: String,
      note: Option[String]
  )
  final case class HistoryView(location: List[LocationHistoryView], custody: List[CustodyHistoryView])
  final case class CreateReq(
      title: String,
      maker: Option[String],
      categoryId: UUID,
      vertical: Option[String],
      trackingMode: String,
      quantity: Int,
      parentAssetId: Option[UUID],
      acquisitionCostMinor: Option[Long],
      acquisitionCurrency: Option[String],
      acquisitionDate: Option[LocalDate] = None,
      locationId: Option[UUID],
      attributes: Option[Json]
  )
  final case class EditReq(
      title: String,
      maker: Option[String],
      categoryId: UUID,
      ownershipStatus: String,
      attributes: Option[Json] = None
  )

  private def view(
      a: Asset,
      propertyId: Option[UUID],
      heroUrl: Option[String],
      tags: List[TagRef] = Nil
  ): AssetView =
    AssetView(
      a.id,
      a.title,
      a.maker,
      a.categoryId,
      a.trackingMode,
      a.quantity,
      a.ownershipStatus,
      a.acquisitionCostMinor,
      a.acquisitionCurrency,
      propertyId,
      a.locationId,
      heroUrl,
      a.attributes,
      tags,
      heroUrl.isDefined
    )
  private def detailOf(a: Asset): AssetDetail =
    AssetDetail(
      a.id,
      a.title,
      a.maker,
      a.categoryId,
      a.vertical,
      a.trackingMode,
      a.quantity,
      a.parentAssetId,
      a.acquisitionCostMinor,
      a.acquisitionCurrency,
      a.acquisitionDate,
      a.ownershipStatus,
      a.locationId,
      a.attributes,
      a.custodyStatus,
      a.heroDocumentId
    )

  private val CUSTODY =
    Set("with_owner", "with_manager", "on_loan", "in_storage", "with_repair_shop", "in_transit")

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to the registry"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "No such asset."))
  private def badReq(msg: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", msg))

  private val HERO_TTL = 3600

  def list(
      xa: Transactor[IO],
      p: Principal,
      store: ObjectStore,
      category: Option[UUID],
      q: Option[String],
      vertical: Option[String] = None,
      property: Option[UUID] = None,
      collection: Option[UUID] = None,
      status: Option[String] = None,
      tag: Option[UUID] = None,
      location: Option[UUID] = None,
      withPhoto: Option[Boolean] = None
  ): IO[Out[List[AssetView]]] = {
    type Rows = (
        com.kanzen.authz.Authorizer,
        Set[UUID],
        List[(Asset, Option[UUID], AssetRepo.HeroMeta)],
        Map[UUID, List[(UUID, String)]]
    )
    val tx: ConnectionIO[Out[Rows]] = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      val owner = if (authz.scopeFor(viewA) == Scope.Own) Some(p.userId) else None
      def run(cats: Option[NonEmptyList[UUID]]) =
        for {
          scopedProps <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
          rows <- AssetRepo.list(
            p.tenantId,
            cats,
            q,
            vertical,
            property,
            collection,
            status,
            owner,
            tag,
            location,
            withPhoto
          )
          tagsMap <- AssetRepo.tagsForAssets(rows.map(_._1.id), p.tenantId)
        } yield Right((authz, scopedProps, rows, tagsMap)): Out[Rows]

      if (!authz.can(viewA)) (Left(forbidden): Out[Rows]).pure[ConnectionIO]
      else
        category match {
          case None => run(None)
          case Some(cid) =>
            AssetRepo.categoryDescendants(cid, p.tenantId).flatMap { ds =>
              NonEmptyList.fromList(ds) match {
                case None =>
                  (Right((authz, Set.empty[UUID], Nil, Map.empty[UUID, List[(UUID, String)]])): Out[Rows])
                    .pure[ConnectionIO]
                case Some(nel) => run(Some(nel))
              }
            }
        }
    }
    tx.transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right((authz, scopedProps, rows, tagsMap)) =>
        rows
          .traverse { case (a, propId, heroMeta) =>
            val heroAllowed = heroMeta.s3Key.filter(_.nonEmpty).filter { _ =>
              val vis = heroMeta.visibility.getOrElse("household")
              DocumentRepo.canAccessVisibility(p, authz, vis, heroMeta.ownerId) &&
              heroMeta.propertyId.forall(scopedProps.contains)
            }
            val tags = tagsMap.getOrElse(a.id, Nil).map { case (tid, tname) => TagRef(tid, tname) }
            heroAllowed
              .fold(IO.pure(Option.empty[String]))(k =>
                store.presignGet(k, HERO_TTL).map(u => Some(Thumbnails.appendSizeParam(u, "medium")))
              )
              .map(hUrl => view(a, propId, hUrl, tags))
          }
          .map { vs =>
            val filtered = withPhoto match {
              case Some(true) => vs.filter(_.hasPhoto)
              case Some(false) => vs.filterNot(_.hasPhoto)
              case None => vs
            }
            Right(filtered): Out[List[AssetView]]
          }
    }
  }

  def categories(xa: Transactor[IO], p: Principal): IO[Out[List[CategoryView]]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(viewA)) (Left(forbidden): Out[List[CategoryView]]).pure[ConnectionIO]
      else
        AssetRepo
          .listCategories(p.tenantId)
          .map(cs => Right(cs.map(c => CategoryView(c.id, c.name, c.parentId))): Out[List[CategoryView]])
    }
    tx.transact(xa)
  }

  private def loadDetail(p: Principal, id: UUID): ConnectionIO[Out[AssetDetail]] =
    Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(viewA)) (Left(forbidden): Out[AssetDetail]).pure[ConnectionIO]
      else
        AssetRepo.get(id, p.tenantId).flatMap {
          case None => (Left(notFound): Out[AssetDetail]).pure[ConnectionIO]
          case Some(a) =>
            val ownerOk =
              if (authz.scopeFor(viewA) == Scope.Own) AssetRepo.ownerOf(id, p.tenantId).map(_.contains(p.userId))
              else true.pure[ConnectionIO]
            ownerOk.flatMap {
              case false => (Left(notFound): Out[AssetDetail]).pure[ConnectionIO]
              case true =>
                val mkt =
                  if (authz.canRead("asset", Some("market_value"))) ValuationRepo.latest(a.id, "market", p.tenantId)
                  else Option.empty[com.kanzen.asset.Valuation].pure[ConnectionIO]
                val ins =
                  if (authz.canRead("asset", Some("insured_value"))) ValuationRepo.latest(a.id, "insured", p.tenantId)
                  else Option.empty[com.kanzen.asset.Valuation].pure[ConnectionIO]
                val lbl = a.locationId
                  .fold(Option.empty[com.kanzen.asset.LocationLabel].pure[ConnectionIO])(lid =>
                    AssetRepo.locationLabel(lid, p.tenantId)
                  )
                for { m <- mkt; i <- ins; l <- lbl } yield Right(
                  detailOf(a).copy(
                    locationName = l.map(_.locationName),
                    propertyName = l.map(_.propertyName),
                    marketValueMinor = m.map(_.amountMinor),
                    insuredValueMinor = i.map(_.amountMinor),
                    valuationCurrency = m.map(_.currency).orElse(i.map(_.currency))
                  )
                ): Out[AssetDetail]
            }
        }
    }

  def detail(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      storeOpt: Option[ObjectStore] = None
  ): IO[Out[AssetDetail]] =
    loadDetail(p, id).transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right(det) =>
        (storeOpt, det.heroDocumentId) match {
          case (Some(st), Some(hDocId)) =>
            (for {
              authz <- Authz.forUser(p.userId, p.role, p.tenantId)
              scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
              docOpt <- DocumentRepo.find(hDocId, p.tenantId)
            } yield docOpt.filter(d => DocumentRepo.canAccessDocument(p, authz, scoped, d)).flatMap(_.s3Key))
              .transact(xa)
              .flatMap {
                case Some(k) if k.nonEmpty =>
                  st.presignGet(k, HERO_TTL)
                    .map(u => Right(det.copy(heroUrl = Some(Thumbnails.appendSizeParam(u, "large")))))
                case _ =>
                  IO.pure(Right(det))
              }
          case _ =>
            IO.pure(Right(det))
        }
    }

  def create(xa: Transactor[IO], p: Principal, req: CreateReq): IO[Out[AssetDetail]] = {
    if (!MODES.contains(req.trackingMode))
      IO.pure(Left(badReq(s"tracking_mode must be one of ${MODES.mkString(", ")}")))
    else if (req.quantity < 1) IO.pure(Left(badReq("quantity must be ≥ 1")))
    else {
      val attrs = req.attributes.getOrElse(Json.obj())
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        catOk <- AssetRepo.categoryExists(req.categoryId, p.tenantId)
        parentOk <- req.parentAssetId.fold(true.pure[ConnectionIO])(pid => AssetRepo.exists(pid, p.tenantId))
        locProp <- req.locationId.fold(Option.empty[UUID].pure[ConnectionIO])(lid =>
          AssetRepo.propertyOfLocation(lid, p.tenantId)
        )
        tplErrors <- req.vertical.fold(List.empty[String].pure[ConnectionIO])(v =>
          TemplateRepo
            .schemaFor(v, p.tenantId)
            .map(_.fold(List.empty[String])(s => TemplateService.validate(attrs, TemplateService.parseSchema(s))))
        )
        res <-
          if (!authz.can(createA))
            MutationBoundary.deny[ApiError, AssetDetail](
              p,
              "asset.create",
              "asset",
              detail = Json.obj("title" -> req.title.asJson),
              err = forbidden
            )
          else if (!catOk) (Left(badReq("category not found")): Out[AssetDetail]).pure[ConnectionIO]
          else if (!parentOk) (Left(badReq("parent asset not found")): Out[AssetDetail]).pure[ConnectionIO]
          else if (req.locationId.isDefined && locProp.isEmpty)
            (Left(badReq("location not found")): Out[AssetDetail]).pure[ConnectionIO]
          else if (tplErrors.nonEmpty)
            (Left(badReq(s"attributes invalid: ${tplErrors.mkString("; ")}")): Out[AssetDetail]).pure[ConnectionIO]
          else {
            val payload = Json.obj(
              "title" -> req.title.asJson,
              "categoryId" -> req.categoryId.asJson,
              "vertical" -> req.vertical.asJson
            )
            MutationBoundary
              .auditedResult(p, "asset.create", "asset")(
                AssetRepo.insert(
                  p.userId,
                  p.tenantId,
                  req.title,
                  req.maker,
                  req.categoryId,
                  req.vertical,
                  req.trackingMode,
                  req.quantity,
                  req.parentAssetId,
                  req.acquisitionCostMinor,
                  req.acquisitionCurrency,
                  req.acquisitionDate,
                  req.locationId,
                  attrs
                )
              )(
                targetIdOf = a => Some(a.id),
                detailOf = _ => payload,
                emitEventOf = a => Some((Events.Asset.Created, a.id, locProp, payload))
              )
              .map(a => Right(detailOf(a)): Out[AssetDetail])
          }
      } yield res
      tx.transact(xa)
    }
  }

  def update(xa: Transactor[IO], p: Principal, id: UUID, req: EditReq): IO[Out[AssetDetail]] = {
    if (req.title.trim.isEmpty) IO.pure(Left(badReq("title is required")))
    else if (!STATUSES.contains(req.ownershipStatus))
      IO.pure(Left(badReq(s"status must be one of ${STATUSES.mkString(", ")}")))
    else {
      val payload = Json.obj(
        "title" -> req.title.trim.asJson,
        "ownershipStatus" -> req.ownershipStatus.asJson,
        "categoryId" -> req.categoryId.asJson
      )
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        exists <- AssetRepo.exists(id, p.tenantId)
        catOk <- AssetRepo.categoryExists(req.categoryId, p.tenantId)
        res <-
          if (!authz.can(editA))
            MutationBoundary.deny[ApiError, AssetDetail](p, "asset.update", "asset", Some(id), payload, forbidden)
          else if (!exists) (Left(notFound): Out[AssetDetail]).pure[ConnectionIO]
          else if (!catOk) (Left(badReq("category not found")): Out[AssetDetail]).pure[ConnectionIO]
          else
            MutationBoundary
              .audited(
                p,
                "asset.update",
                "asset",
                Some(id),
                payload,
                emitEvent = Some((Events.Asset.Updated, None, payload))
              )(
                AssetRepo.update(
                  id,
                  req.title.trim,
                  req.maker,
                  req.categoryId,
                  req.ownershipStatus,
                  req.attributes,
                  p.tenantId
                ) *> AssetRepo.get(id, p.tenantId)
              )
              .map(_.map(detailOf).toRight(notFound): Out[AssetDetail])
      } yield res
      tx.transact(xa)
    }
  }

  def move(xa: Transactor[IO], p: Principal, id: UUID, req: MoveReq): IO[Out[AssetDetail]] = {
    val detail = Json.obj("locationId" -> req.locationId.map(_.toString).asJson, "note" -> req.note.asJson)
    val evPayload = Json.obj(
      "to_location_id" -> req.locationId.map(_.toString).asJson,
      "moved_by" -> p.userId.asJson,
      "note" -> req.note.asJson
    )
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exists <- AssetRepo.exists(id, p.tenantId)
      scoped <- PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)
      targetProp <- req.locationId.fold(Option.empty[UUID].pure[ConnectionIO])(lid =>
        AssetRepo.propertyOfLocation(lid, p.tenantId)
      )
      res <-
        if (!authz.can(moveA))
          MutationBoundary.deny[ApiError, Unit](p, "asset.move", "asset", Some(id), detail, forbidden)
        else if (!exists) (Left(notFound): Out[Unit]).pure[ConnectionIO]
        else if (req.locationId.isDefined && targetProp.isEmpty)
          (Left(badReq("location not found")): Out[Unit]).pure[ConnectionIO]
        else if (targetProp.exists(tp => !scoped.contains(tp)))
          MutationBoundary.deny[ApiError, Unit](p, "asset.move", "asset", Some(id), detail, forbidden)
        else
          MutationBoundary
            .audited(
              p,
              "asset.move",
              "asset",
              Some(id),
              detail,
              emitEvent = Some((Events.Asset.Moved, targetProp, evPayload))
            )(AssetRepo.move(id, req.locationId, p.userId, req.note, p.tenantId).void)
            .map(Right(_): Out[Unit])
    } yield res
    tx.transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right(_) => this.detail(xa, p, id)
    }
  }

  def changeCustody(xa: Transactor[IO], p: Principal, id: UUID, req: CustodyReq): IO[Out[AssetDetail]] =
    if (!CUSTODY.contains(req.custodyStatus))
      IO.pure(Left(badReq(s"custody_status must be one of ${CUSTODY.mkString(", ")}")))
    else {
      val detail = Json.obj("custodyStatus" -> req.custodyStatus.asJson, "note" -> req.note.asJson)
      val evPayload = Json.obj(
        "to_status" -> req.custodyStatus.asJson,
        "changed_by" -> p.userId.asJson,
        "note" -> req.note.asJson
      )
      val tx = for {
        authz <- Authz.forUser(p.userId, p.role, p.tenantId)
        exists <- AssetRepo.exists(id, p.tenantId)
        res <-
          if (!authz.can(custodyA))
            MutationBoundary.deny[ApiError, Unit](p, "asset.custody", "asset", Some(id), detail, forbidden)
          else if (!exists) (Left(notFound): Out[Unit]).pure[ConnectionIO]
          else
            MutationBoundary
              .audited(
                p,
                "asset.custody",
                "asset",
                Some(id),
                detail,
                emitEvent = Some((Events.Asset.CustodyChanged, None, evPayload))
              )(AssetRepo.changeCustody(id, req.custodyStatus, p.userId, req.note, p.tenantId).void)
              .map(Right(_): Out[Unit])
      } yield res
      tx.transact(xa).flatMap {
        case Left(e) => IO.pure(Left(e))
        case Right(_) => this.detail(xa, p, id)
      }
    }

  def setHero(xa: Transactor[IO], p: Principal, id: UUID, req: HeroReq): IO[Out[AssetDetail]] = {
    val detail = Json.obj("documentId" -> req.documentId.toString.asJson)
    val evPayload = Json.obj("document_id" -> req.documentId.toString.asJson)
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exists <- AssetRepo.exists(id, p.tenantId)
      doc <- DocumentRepo.find(req.documentId, p.tenantId)
      res <-
        if (!authz.can(heroA))
          MutationBoundary.deny[ApiError, Unit](p, "asset.hero", "asset", Some(id), detail, forbidden)
        else if (!exists) (Left(notFound): Out[Unit]).pure[ConnectionIO]
        else if (doc.isEmpty) (Left(badReq("document not found")): Out[Unit]).pure[ConnectionIO]
        else
          MutationBoundary
            .audited(
              p,
              "asset.hero",
              "asset",
              Some(id),
              detail,
              emitEvent = Some((Events.Asset.SetHero, None, evPayload))
            )(AssetRepo.setHero(id, req.documentId, p.tenantId).void)
            .map(Right(_): Out[Unit])
    } yield res
    tx.transact(xa).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right(_) => this.detail(xa, p, id)
    }
  }

  def history(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[HistoryView]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exists <- AssetRepo.exists(id, p.tenantId)
      res <-
        if (!authz.can(viewA)) (Left(forbidden): Out[HistoryView]).pure[ConnectionIO]
        else if (!exists) (Left(notFound): Out[HistoryView]).pure[ConnectionIO]
        else
          for {
            loc <- AssetRepo.locationHistory(id, p.tenantId)
            cus <- AssetRepo.custodyHistory(id, p.tenantId)
          } yield Right(
            HistoryView(
              loc.map((r: LocationHistoryRow) =>
                LocationHistoryView(r.id, r.locationName, r.propertyName, r.movedBy, r.movedAt.toString, r.note)
              ),
              cus.map((r: CustodyHistoryRow) =>
                CustodyHistoryView(r.id, r.custodyStatus, r.changedBy, r.changedAt.toString, r.note)
              )
            )
          ): Out[HistoryView]
    } yield res
    tx.transact(xa)
  }

  private val err = statusCode.and(jsonBody[ApiError])

  val listEndpoint: Endpoint[
    String,
    (
        Option[UUID],
        Option[String],
        Option[String],
        Option[UUID],
        Option[UUID],
        Option[String],
        Option[UUID],
        Option[UUID],
        Option[Boolean]
    ),
    (StatusCode, ApiError),
    List[AssetView],
    Any
  ] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "assets")
      .in(query[Option[UUID]]("category"))
      .in(query[Option[String]]("q"))
      .in(query[Option[String]]("vertical"))
      .in(query[Option[UUID]]("property"))
      .in(query[Option[UUID]]("collection"))
      .in(query[Option[String]]("status"))
      .in(query[Option[UUID]]("tag"))
      .in(query[Option[UUID]]("location"))
      .in(query[Option[Boolean]]("withPhoto"))
      .errorOut(err)
      .out(jsonBody[List[AssetView]])
      .summary("List assets (Principal-private; tenant-scoped; batch hero medium URLs + tag pills)")

  val detailEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), AssetDetail, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "assets" / path[UUID]("id"))
      .errorOut(err)
      .out(jsonBody[AssetDetail])
      .summary("An asset (field-filtered by role)")

  val createEndpoint: Endpoint[String, CreateReq, (StatusCode, ApiError), AssetDetail, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "assets")
      .in(jsonBody[CreateReq])
      .errorOut(err)
      .out(jsonBody[AssetDetail])
      .summary("Create an asset (Manager+; tracking modes unique/grouped/structured)")

  val patchEndpoint: Endpoint[String, (UUID, EditReq), (StatusCode, ApiError), AssetDetail, Any] =
    sttp.tapir.endpoint.patch
      .securityIn(auth.bearer[String]())
      .in("api" / "assets" / path[UUID]("id"))
      .in(jsonBody[EditReq])
      .errorOut(err)
      .out(jsonBody[AssetDetail])
      .summary("Edit an asset's key facts (Manager+)")

  val categoriesEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[CategoryView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "categories")
      .errorOut(err)
      .out(jsonBody[List[CategoryView]])
      .summary("The asset category tree (tenant-scoped)")

  val moveEndpoint: Endpoint[String, (UUID, MoveReq), (StatusCode, ApiError), AssetDetail, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "assets" / path[UUID]("id") / "location")
      .in(jsonBody[MoveReq])
      .errorOut(err)
      .out(jsonBody[AssetDetail])
      .summary("Move an asset to a location (Manager+; target must be in scope)")

  val custodyEndpoint: Endpoint[String, (UUID, CustodyReq), (StatusCode, ApiError), AssetDetail, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "assets" / path[UUID]("id") / "custody")
      .in(jsonBody[CustodyReq])
      .errorOut(err)
      .out(jsonBody[AssetDetail])
      .summary("Change an asset's custody (Manager+)")

  val heroEndpoint: Endpoint[String, (UUID, HeroReq), (StatusCode, ApiError), AssetDetail, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "assets" / path[UUID]("id") / "hero-photo")
      .in(jsonBody[HeroReq])
      .errorOut(err)
      .out(jsonBody[AssetDetail])
      .summary("Set an asset's hero photo from a document (Manager+)")

  val historyEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), HistoryView, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "assets" / path[UUID]("id") / "history")
      .errorOut(err)
      .out(jsonBody[HistoryView])
      .summary("Location + custody history for an asset (newest first)")

  def serverEndpoints(a: Auth, xa: Transactor[IO], store: ObjectStore): List[ServerEndpoint[Any, IO]] = List(
    listEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (cat, q, vert, prop, coll, st, tag, loc, wp) =>
        list(xa, p, store, cat, q, vert, prop, coll, st, tag, loc, wp)
      }),
    detailEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => detail(xa, p, id, Some(store))),
    createEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateReq) => create(xa, p, r)),
    patchEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id: UUID, r: EditReq) => update(xa, p, id, r) }),
    categoriesEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => categories(xa, p)),
    moveEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => move(xa, p, id, r) }),
    custodyEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => changeCustody(xa, p, id, r) }),
    heroEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => { case (id, r) => setHero(xa, p, id, r) }),
    historyEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => history(xa, p, id))
  )

  val endpoints: List[AnyEndpoint] =
    List(
      listEndpoint,
      detailEndpoint,
      createEndpoint,
      patchEndpoint,
      categoriesEndpoint,
      moveEndpoint,
      custodyEndpoint,
      heroEndpoint,
      historyEndpoint
    )
}
