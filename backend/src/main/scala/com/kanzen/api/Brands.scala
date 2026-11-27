package com.kanzen.api

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authz}
import com.kanzen.brand.{Brand, BrandModel, BrandRepo}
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

import java.util.UUID

/** Global brand catalogue with tenant-scoped hot-cache (`brand_usage`), model autocomplete, alias/fuzzy matching, and
  * Principal-gated moderation/merge audited via `MutationBoundary`. Never leaks cross-tenant usage counts.
  */
object Brands {
  private type Out[A] = Either[(StatusCode, ApiError), A]

  final case class BrandView(
      id: UUID,
      name: String,
      category: String,
      status: String,
      aliases: List[String] = Nil
  )
  final case class BrandModelView(
      id: UUID,
      brandId: UUID,
      brandName: String,
      category: String,
      name: String,
      referenceCode: Option[String],
      status: String
  )
  final case class RecordReq(name: String, category: String)
  final case class AddModelReq(name: String, referenceCode: Option[String] = None)
  final case class AddAliasReq(alias: String)
  final case class MergeReq(targetBrandId: UUID)

  private val ALIASES = Map(
    "jewelry" -> "jewellery",
    "cars" -> "vehicles",
    "car" -> "vehicles",
    "vehicle" -> "vehicles",
    "automobiles" -> "vehicles",
    "fashion" -> "clothing",
    "apparel" -> "clothing",
    "watch" -> "watches",
    "guitar" -> "guitars",
    "instrument" -> "guitars",
    "instruments" -> "guitars",
    "appliance" -> "appliances",
    "white_goods" -> "appliances",
    "supply" -> "supplies",
    "consumable" -> "supplies",
    "consumables" -> "supplies",
    "household" -> "supplies"
  )

  def normCat(c: String): String = {
    val k = c.trim.toLowerCase
    ALIASES.getOrElse(k, k)
  }

  private def view(b: Brand): BrandView =
    BrandView(b.id, b.name, b.category, b.status, b.aliases)

  private def modelView(m: BrandModel): BrandModelView =
    BrandModelView(m.id, m.brandId, m.brandName, m.category, m.name, m.referenceCode, m.status)

  private def badReq(m: String): (StatusCode, ApiError) =
    (StatusCode.BadRequest, ApiError(400, "bad_request", m))
  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "Principal permission required for brand moderation"))
  private val notFound: (StatusCode, ApiError) =
    (StatusCode.NotFound, ApiError(404, "not_found", "No such brand."))

  private def canModerate(p: Principal): ConnectionIO[Boolean] =
    if (p.role == "principal") true.pure[ConnectionIO]
    else Authz.forUser(p.userId, p.role, p.tenantId).map(_.can(Actions.byKey("role:manage")))

  def search(
      xa: Transactor[IO],
      p: Principal,
      category: String,
      q: Option[String],
      limit: Option[Int]
  ): IO[Out[List[BrandView]]] =
    BrandRepo
      .search(normCat(category), q, p.userId, limit.getOrElse(8).max(1).min(50), p.tenantId)
      .map(bs => Right(bs.map(view)): Out[List[BrandView]])
      .transact(xa)

  def record(xa: Transactor[IO], p: Principal, req: RecordReq): IO[Out[BrandView]] =
    if (req.name.trim.isEmpty) IO.pure(Left(badReq("name is required")))
    else if (req.category.trim.isEmpty) IO.pure(Left(badReq("category is required")))
    else {
      val cat = normCat(req.category)
      MutationBoundary
        .auditedResult(p, "brand.record", "brand")(
          BrandRepo.findOrCreateAndUse(cat, req.name.trim, p.userId, p.tenantId)
        )(
          targetIdOf = b => Some(b.id),
          detailOf = b => Json.obj("name" -> b.name.asJson, "category" -> b.category.asJson)
        )
        .map(b => Right(view(b)): Out[BrandView])
        .transact(xa)
    }

  def modelsByBrand(
      xa: Transactor[IO],
      p: Principal,
      brandId: UUID,
      q: Option[String],
      limit: Option[Int]
  ): IO[Out[List[BrandModelView]]] = {
    val _ = p // authenticated access
    BrandRepo
      .searchModelsByBrandId(brandId, q, limit.getOrElse(10).max(1).min(50))
      .map {
        case None => Left(notFound): Out[List[BrandModelView]]
        case Some(ms) => Right(ms.map(modelView)): Out[List[BrandModelView]]
      }
      .transact(xa)
  }

  def searchModels(
      xa: Transactor[IO],
      p: Principal,
      brand: Option[String],
      category: Option[String],
      q: Option[String],
      limit: Option[Int]
  ): IO[Out[List[BrandModelView]]] = {
    val _ = p // authenticated access (web, mobile, and approved agent consumers)
    BrandRepo
      .searchModels(brand, category.map(normCat).filter(_.nonEmpty), q, limit.getOrElse(10).max(1).min(50))
      .map(ms => Right(ms.map(modelView)): Out[List[BrandModelView]])
      .transact(xa)
  }

  def addModel(xa: Transactor[IO], p: Principal, brandId: UUID, req: AddModelReq): IO[Out[BrandModelView]] =
    if (req.name.trim.isEmpty) IO.pure(Left(badReq("model name is required")))
    else {
      val tx = BrandRepo.findActive(brandId).flatMap {
        case None => (Left(notFound): Out[BrandModelView]).pure[ConnectionIO]
        case Some(b) =>
          MutationBoundary
            .auditedResult(p, "brand.model.add", "brand")(
              BrandRepo.addModel(b.id, req.name.trim, req.referenceCode, p.userId).map(_.get)
            )(
              targetIdOf = m => Some(m.brandId),
              detailOf = m =>
                Json.obj(
                  "modelId" -> m.id.asJson,
                  "model" -> m.name.asJson,
                  "referenceCode" -> m.referenceCode.asJson
                )
            )
            .map(m => Right(modelView(m)): Out[BrandModelView])
      }
      tx.transact(xa)
    }

  def addAlias(xa: Transactor[IO], p: Principal, brandId: UUID, req: AddAliasReq): IO[Out[BrandView]] =
    if (req.alias.trim.isEmpty) IO.pure(Left(badReq("alias is required")))
    else {
      val payload = Json.obj("alias" -> req.alias.trim.asJson)
      val tx = for {
        allowed <- canModerate(p)
        res <-
          if (!allowed)
            MutationBoundary.deny[ApiError, BrandView](p, "brand.alias.add", "brand", Some(brandId), payload, forbidden)
          else
            BrandRepo.findActive(brandId).flatMap {
              case None => (Left(notFound): Out[BrandView]).pure[ConnectionIO]
              case Some(b) =>
                MutationBoundary
                  .audited(p, "brand.alias.add", "brand", Some(b.id), payload)(
                    BrandRepo.addAlias(b.id, req.alias.trim, p.userId).map(_.map(view).toRight(notFound))
                  )
            }
      } yield res
      tx.transact(xa)
    }

  def verify(xa: Transactor[IO], p: Principal, brandId: UUID): IO[Out[BrandView]] = {
    val tx = for {
      allowed <- canModerate(p)
      res <-
        if (!allowed)
          MutationBoundary.deny[ApiError, BrandView](p, "brand.verify", "brand", Some(brandId), Json.obj(), forbidden)
        else
          BrandRepo.findActive(brandId).flatMap {
            case None => (Left(notFound): Out[BrandView]).pure[ConnectionIO]
            case Some(b) =>
              MutationBoundary
                .audited(
                  p,
                  "brand.verify",
                  "brand",
                  Some(b.id),
                  Json.obj("name" -> b.name.asJson, "previousStatus" -> b.status.asJson)
                )(
                  BrandRepo.verify(b.id, p.userId).map(_.map(view).toRight(notFound))
                )
          }
    } yield res
    tx.transact(xa)
  }

  def merge(xa: Transactor[IO], p: Principal, sourceId: UUID, req: MergeReq): IO[Out[BrandView]] =
    if (sourceId == req.targetBrandId) IO.pure(Left(badReq("cannot merge a brand into itself")))
    else {
      val payload = Json.obj("sourceBrandId" -> sourceId.asJson, "targetBrandId" -> req.targetBrandId.asJson)
      val tx = for {
        allowed <- canModerate(p)
        res <-
          if (!allowed)
            MutationBoundary.deny[ApiError, BrandView](p, "brand.merge", "brand", Some(sourceId), payload, forbidden)
          else
            (BrandRepo.findActive(sourceId), BrandRepo.findActive(req.targetBrandId)).tupled.flatMap {
              case (Some(src), Some(tgt)) if src.id == tgt.id =>
                (Left(badReq("source brand is already merged into target brand")): Out[BrandView]).pure[ConnectionIO]
              case (Some(src), Some(tgt)) =>
                MutationBoundary
                  .audited(p, "brand.merge", "brand", Some(tgt.id), payload)(
                    BrandRepo.merge(src.id, tgt.id, p.userId).map(_.map(view).toRight(notFound))
                  )
              case _ => (Left(notFound): Out[BrandView]).pure[ConnectionIO]
            }
      } yield res
      tx.transact(xa)
    }

  private val err = statusCode.and(jsonBody[ApiError])

  val searchEndpoint
      : Endpoint[String, (String, Option[String], Option[Int]), (StatusCode, ApiError), List[BrandView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "brands")
      .in(query[String]("category"))
      .in(query[Option[String]]("q"))
      .in(query[Option[Int]]("limit"))
      .errorOut(err)
      .out(jsonBody[List[BrandView]])
      .summary("Search the brand catalogue with alias + prefix + fuzzy matching (zero cross-tenant usage leak)")

  val recordEndpoint: Endpoint[String, RecordReq, (StatusCode, ApiError), BrandView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "brands")
      .in(jsonBody[RecordReq])
      .errorOut(err)
      .out(jsonBody[BrandView])
      .summary("Add/resolve a brand in the global catalogue + record a tenant-scoped use")

  val modelsSearchEndpoint: Endpoint[
    String,
    (Option[String], Option[String], Option[String], Option[Int]),
    (StatusCode, ApiError),
    List[BrandModelView],
    Any
  ] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "brands" / "models")
      .in(query[Option[String]]("brand"))
      .in(query[Option[String]]("category"))
      .in(query[Option[String]]("q"))
      .in(query[Option[Int]]("limit"))
      .errorOut(err)
      .out(jsonBody[List[BrandModelView]])
      .summary("Autocomplete models by brand name/alias and optional category")

  val modelsByIdEndpoint: Endpoint[
    String,
    (UUID, Option[String], Option[Int]),
    (StatusCode, ApiError),
    List[BrandModelView],
    Any
  ] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "brands" / path[UUID]("id") / "models")
      .in(query[Option[String]]("q"))
      .in(query[Option[Int]]("limit"))
      .errorOut(err)
      .out(jsonBody[List[BrandModelView]])
      .summary("Autocomplete models for a specific brand")

  val addModelEndpoint: Endpoint[String, (UUID, AddModelReq), (StatusCode, ApiError), BrandModelView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "brands" / path[UUID]("id") / "models")
      .in(jsonBody[AddModelReq])
      .errorOut(err)
      .out(jsonBody[BrandModelView])
      .summary("Contribute or record a model under a brand")

  val addAliasEndpoint: Endpoint[String, (UUID, AddAliasReq), (StatusCode, ApiError), BrandView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "brands" / path[UUID]("id") / "aliases")
      .in(jsonBody[AddAliasReq])
      .errorOut(err)
      .out(jsonBody[BrandView])
      .summary("Register a brand alias/shorthand (Principal)")

  val verifyEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), BrandView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "brands" / path[UUID]("id") / "verify")
      .errorOut(err)
      .out(jsonBody[BrandView])
      .summary("Verify a community brand in the catalogue (Principal)")

  val mergeEndpoint: Endpoint[String, (UUID, MergeReq), (StatusCode, ApiError), BrandView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "brands" / path[UUID]("id") / "merge")
      .in(jsonBody[MergeReq])
      .errorOut(err)
      .out(jsonBody[BrandView])
      .summary("Merge a duplicate brand into a canonical brand without leaking tenant usage (Principal)")

  def serverEndpoints(a: Auth, xa: Transactor[IO]): List[ServerEndpoint[Any, IO]] = List(
    modelsSearchEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (brand, cat, q, lim) => searchModels(xa, p, brand, cat, q, lim) }),
    searchEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (cat, q, lim) => search(xa, p, cat, q, lim) }),
    recordEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (r: RecordReq) => record(xa, p, r)),
    modelsByIdEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, q, lim) => modelsByBrand(xa, p, id, q, lim) }),
    addModelEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => addModel(xa, p, id, r) }),
    addAliasEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => addAlias(xa, p, id, r) }),
    verifyEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => (id: UUID) => verify(xa, p, id)),
    mergeEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => merge(xa, p, id, r) })
  )

  val endpoints: List[AnyEndpoint] = List(
    modelsSearchEndpoint,
    searchEndpoint,
    recordEndpoint,
    modelsByIdEndpoint,
    addModelEndpoint,
    addAliasEndpoint,
    verifyEndpoint,
    mergeEndpoint
  )
}
