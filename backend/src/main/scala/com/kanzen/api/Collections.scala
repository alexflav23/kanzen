package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.asset.{AssetRepo, Collection, CollectionRepo}
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authorizer, Authz}
import com.kanzen.fx.{FxRepo, FxService}
import com.kanzen.tenant.TenantPreferencesRepo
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

/** F04 / Issue #28 — asset collections with FX-safe multi-currency rollups (`displayCurrency`, `convertedTotalMinor`,
  * `fxAsOf`, `unconvertibleCount`, `nativeBreakdown`), strictly tenant-scoped and audited via `MutationBoundary`.
  */
object Collections {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class CurrencyTotal(currency: String, totalMinor: Long, assetCount: Int)

  final case class CollectionView(
      id: UUID,
      name: String,
      description: Option[String],
      memberCount: Int,
      displayCurrency: String = "GBP",
      displayCurrencyOverride: Option[String] = None,
      convertedTotalMinor: Option[Long] = Some(0L),
      fxAsOf: Option[LocalDate] = None,
      unconvertibleCount: Int = 0,
      nativeBreakdown: List[CurrencyTotal] = Nil
  )
  final case class CollectionRef(id: UUID, name: String)
  final case class MemberView(
      assetId: UUID,
      title: String,
      maker: Option[String] = None,
      amountMinor: Option[Long] = None,
      currency: Option[String] = None
  )
  final case class CreateReq(
      name: String,
      description: Option[String],
      displayCurrency: Option[String] = None
  )
  final case class UpdateReq(
      name: String,
      description: Option[String],
      displayCurrency: Option[String] = None
  )
  final case class AddMemberReq(assetId: UUID)
  final case class Ok(ok: Boolean)

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to the registry"))
  private val notFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such collection or asset."))
  private val badName: (StatusCode, ApiError) =
    (StatusCode.BadRequest, ApiError(400, "bad_request", "Collection name is required."))
  private def badReq(msg: String): (StatusCode, ApiError) =
    (StatusCode.BadRequest, ApiError(400, "bad_request", msg))

  private def normalizeCurrencyOpt(raw: Option[String]): Option[String] =
    raw.map(_.trim.toUpperCase).filter(c => c.nonEmpty && c != "NATIVE")

  private def validateCurrency(raw: Option[String]): ConnectionIO[Boolean] =
    normalizeCurrencyOpt(raw) match {
      case None => true.pure[ConnectionIO]
      case Some(code) =>
        FxRepo.currencies.map(_.exists(_.code.equalsIgnoreCase(code)))
    }

  private def resolveEffectiveDisplayCurrency(
      collOverride: Option[String],
      tenantPrefDisplay: String
  ): String =
    normalizeCurrencyOpt(collOverride)
      .orElse(normalizeCurrencyOpt(Some(tenantPrefDisplay)))
      .getOrElse("GBP")

  private def buildCollectionViews(
      tenantId: UUID,
      authz: Authorizer,
      collections: List[Collection]
  ): ConnectionIO[List[CollectionView]] = {
    val canSeeMarket = authz.canRead("asset", Some("market_value"))
    val today = LocalDate.now()
    for {
      prefs <- TenantPreferencesRepo.get(tenantId)
      amountsByColl <- CollectionRepo.memberAmountsByCollection(collections.map(_.id), canSeeMarket, tenantId)
      views <- collections.traverse { c =>
        val effectiveDisplay = resolveEffectiveDisplayCurrency(c.displayCurrency, prefs.displayCurrency)
        val rawItems = amountsByColl.getOrElse(c.id, Nil)
        val breakdown = rawItems
          .groupMap(_._2)(_._1)
          .toList
          .sortBy(_._1)
          .map { case (ccy, amts) => CurrencyTotal(ccy, amts.sum, amts.size) }

        breakdown
          .traverse { ct =>
            if (ct.currency == effectiveDisplay)
              (Some(ct.totalMinor): Option[Long], Option.empty[LocalDate], 0).pure[ConnectionIO]
            else
              FxRepo.resolveCrossRateOn(Some(tenantId), ct.currency, effectiveDisplay, today).map {
                case Some(obs) =>
                  (
                    Some(FxService.convertMinor(ct.totalMinor, obs.rate)): Option[Long],
                    Some(obs.effectiveDate): Option[LocalDate],
                    0
                  )
                case None =>
                  (Option.empty[Long], Option.empty[LocalDate], ct.assetCount)
              }
          }
          .map { legs =>
            val unconv = legs.map(_._3).sum
            val convertedOpt =
              if (unconv > 0) None
              else Some(legs.flatMap(_._1).sum)
            val fxDateOpt = legs.flatMap(_._2).sortWith(_.isAfter(_)).headOption
            CollectionView(
              id = c.id,
              name = c.name,
              description = c.description,
              memberCount = c.memberCount,
              displayCurrency = effectiveDisplay,
              displayCurrencyOverride = normalizeCurrencyOpt(c.displayCurrency),
              convertedTotalMinor = convertedOpt,
              fxAsOf = fxDateOpt,
              unconvertibleCount = unconv,
              nativeBreakdown = breakdown
            )
          }
      }
    } yield views
  }

  def list(xa: Transactor[IO], p: Principal): IO[Out[List[CollectionView]]] =
    Authz
      .forUser(p.userId, p.role, p.tenantId)
      .flatMap { authz =>
        if (!authz.can(Actions.byKey("asset:view"))) (Left(forbidden): Out[List[CollectionView]]).pure[ConnectionIO]
        else
          for {
            cs <- CollectionRepo.list(p.tenantId)
            vs <- buildCollectionViews(p.tenantId, authz, cs)
          } yield Right(vs): Out[List[CollectionView]]
      }
      .transact(xa)

  def members(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[List[MemberView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("asset:view"))) (Left(forbidden): Out[List[MemberView]]).pure[ConnectionIO]
        else
          CollectionRepo.exists(id, p.tenantId).flatMap {
            case false => (Left(notFound): Out[List[MemberView]]).pure[ConnectionIO]
            case true =>
              val canSeeMarket = authz.canRead("asset", Some("market_value"))
              CollectionRepo
                .members(id, p.tenantId, includeMarketValue = canSeeMarket)
                .map(ms =>
                  Right(
                    ms.map(m => MemberView(m.assetId, m.title, m.maker, m.amountMinor, m.currency))
                  ): Out[List[MemberView]]
                )
          }
    } yield res
    tx.transact(xa)
  }

  def forAsset(xa: Transactor[IO], p: Principal, assetId: UUID): IO[Out[List[CollectionRef]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exists <- AssetRepo.exists(assetId, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("asset:view"))) (Left(forbidden): Out[List[CollectionRef]]).pure[ConnectionIO]
        else if (!exists) (Left(notFound): Out[List[CollectionRef]]).pure[ConnectionIO]
        else
          CollectionRepo
            .forAsset(assetId, p.tenantId)
            .map(cs => Right(cs.map { case (i, n) => CollectionRef(i, n) }): Out[List[CollectionRef]])
    } yield res
    tx.transact(xa)
  }

  def create(xa: Transactor[IO], p: Principal, req: CreateReq): IO[Out[CollectionView]] =
    (for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      ccyValid <- validateCurrency(req.displayCurrency)
      res <-
        if (!authz.can(Actions.byKey("asset:edit")))
          MutationBoundary.deny[ApiError, CollectionView](
            p,
            "collection.create",
            "collection",
            detail = Json.obj("name" -> req.name.trim.asJson),
            err = forbidden
          )
        else if (req.name.trim.isEmpty) (Left(badName): Out[CollectionView]).pure[ConnectionIO]
        else if (!ccyValid) (Left(badReq("unsupported displayCurrency")): Out[CollectionView]).pure[ConnectionIO]
        else {
          val normCcy = normalizeCurrencyOpt(req.displayCurrency)
          MutationBoundary
            .auditedResult(p, "collection.create", "collection")(
              for {
                id <- CollectionRepo.create(p.userId, req.name.trim, req.description, p.tenantId, normCcy)
                cOpt <- CollectionRepo.find(id, p.tenantId)
                views <- buildCollectionViews(
                  p.tenantId,
                  authz,
                  cOpt.toList
                )
              } yield views.headOption.getOrElse(
                CollectionView(
                  id = id,
                  name = req.name.trim,
                  description = req.description,
                  memberCount = 0,
                  displayCurrency = normCcy.getOrElse("GBP"),
                  displayCurrencyOverride = normCcy
                )
              )
            )(
              targetIdOf = v => Some(v.id),
              detailOf = v => Json.obj("name" -> v.name.asJson, "displayCurrency" -> v.displayCurrencyOverride.asJson)
            )
            .map(Right(_): Out[CollectionView])
        }
    } yield res).transact(xa)

  def update(xa: Transactor[IO], p: Principal, id: UUID, req: UpdateReq): IO[Out[CollectionView]] =
    (for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      exists <- CollectionRepo.exists(id, p.tenantId)
      ccyValid <- validateCurrency(req.displayCurrency)
      normCcy = normalizeCurrencyOpt(req.displayCurrency)
      detail = Json.obj("name" -> req.name.trim.asJson, "displayCurrency" -> normCcy.asJson)
      res <-
        if (!authz.can(Actions.byKey("asset:edit")))
          MutationBoundary.deny[ApiError, CollectionView](
            p,
            "collection.update",
            "collection",
            Some(id),
            detail,
            forbidden
          )
        else if (!exists) (Left(notFound): Out[CollectionView]).pure[ConnectionIO]
        else if (req.name.trim.isEmpty) (Left(badName): Out[CollectionView]).pure[ConnectionIO]
        else if (!ccyValid) (Left(badReq("unsupported displayCurrency")): Out[CollectionView]).pure[ConnectionIO]
        else
          MutationBoundary
            .audited(p, "collection.update", "collection", Some(id), detail)(
              for {
                _ <- CollectionRepo.update(id, req.name.trim, req.description, normCcy, p.tenantId)
                cOpt <- CollectionRepo.find(id, p.tenantId)
                views <- buildCollectionViews(p.tenantId, authz, cOpt.toList)
              } yield views.headOption
            )
            .map(_.toRight(notFound): Out[CollectionView])
    } yield res).transact(xa)

  def addMember(xa: Transactor[IO], p: Principal, id: UUID, req: AddMemberReq): IO[Out[Ok]] = {
    val detail = Json.obj("assetId" -> req.assetId.toString.asJson)
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      collOk <- CollectionRepo.exists(id, p.tenantId)
      assetOk <- AssetRepo.exists(req.assetId, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("asset:edit")))
          MutationBoundary.deny[ApiError, Ok](p, "collection.add_member", "collection", Some(id), detail, forbidden)
        else if (!collOk || !assetOk) (Left(notFound): Out[Ok]).pure[ConnectionIO]
        else
          MutationBoundary
            .audited(p, "collection.add_member", "collection", Some(id), detail)(
              CollectionRepo.addMember(id, req.assetId, p.tenantId)
            )
            .as(Right(Ok(true)): Out[Ok])
    } yield res
    tx.transact(xa)
  }

  def removeMember(xa: Transactor[IO], p: Principal, id: UUID, assetId: UUID): IO[Out[Ok]] = {
    val detail = Json.obj("assetId" -> assetId.toString.asJson)
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      collOk <- CollectionRepo.exists(id, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("asset:edit")))
          MutationBoundary.deny[ApiError, Ok](p, "collection.remove_member", "collection", Some(id), detail, forbidden)
        else if (!collOk) (Left(notFound): Out[Ok]).pure[ConnectionIO]
        else
          MutationBoundary
            .audited(p, "collection.remove_member", "collection", Some(id), detail)(
              CollectionRepo.removeMember(id, assetId, p.tenantId)
            )
            .as(Right(Ok(true)): Out[Ok])
    } yield res
    tx.transact(xa)
  }

  private val err = statusCode.and(jsonBody[ApiError])

  val listEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[CollectionView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "collections")
      .errorOut(err)
      .out(jsonBody[List[CollectionView]])
      .summary("List asset collections with multi-currency FX totals (registry-private)")

  val membersEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), List[MemberView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "collections" / path[UUID]("id") / "members")
      .errorOut(err)
      .out(jsonBody[List[MemberView]])
      .summary("Assets in a collection")

  val forAssetEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), List[CollectionRef], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "assets" / path[UUID]("assetId") / "collections")
      .errorOut(err)
      .out(jsonBody[List[CollectionRef]])
      .summary("Collections a given asset belongs to")

  val createEndpoint: Endpoint[String, CreateReq, (StatusCode, ApiError), CollectionView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "collections")
      .in(jsonBody[CreateReq])
      .errorOut(err)
      .out(jsonBody[CollectionView])
      .summary("Create a collection (Manager+)")

  val updateEndpoint: Endpoint[String, (UUID, UpdateReq), (StatusCode, ApiError), CollectionView, Any] =
    sttp.tapir.endpoint.patch
      .securityIn(auth.bearer[String]())
      .in("api" / "collections" / path[UUID]("id"))
      .in(jsonBody[UpdateReq])
      .errorOut(err)
      .out(jsonBody[CollectionView])
      .summary("Update collection metadata or display currency override (Manager+)")

  val addMemberEndpoint: Endpoint[String, (UUID, AddMemberReq), (StatusCode, ApiError), Ok, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "collections" / path[UUID]("id") / "members")
      .in(jsonBody[AddMemberReq])
      .errorOut(err)
      .out(jsonBody[Ok])
      .summary("Add an asset to a collection")

  val removeMemberEndpoint: Endpoint[String, (UUID, UUID), (StatusCode, ApiError), Ok, Any] =
    sttp.tapir.endpoint.delete
      .securityIn(auth.bearer[String]())
      .in("api" / "collections" / path[UUID]("id") / "members" / path[UUID]("assetId"))
      .errorOut(err)
      .out(jsonBody[Ok])
      .summary("Remove an asset from a collection")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    listEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => list(xa, p)),
    membersEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => members(xa, p, id)),
    forAssetEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (aid: UUID) => forAsset(xa, p, aid)),
    createEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateReq) => create(xa, p, r)),
    updateEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id: UUID, r: UpdateReq) => update(xa, p, id, r) }),
    addMemberEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id: UUID, r: AddMemberReq) => addMember(xa, p, id, r) }),
    removeMemberEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id: UUID, aid: UUID) => removeMember(xa, p, id, aid) })
  )

  val endpoints: List[AnyEndpoint] =
    List(
      listEndpoint,
      membersEndpoint,
      forAssetEndpoint,
      createEndpoint,
      updateEndpoint,
      addMemberEndpoint,
      removeMemberEndpoint
    )
}
