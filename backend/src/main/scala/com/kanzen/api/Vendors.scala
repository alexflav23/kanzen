package com.kanzen.api

import cats.data.NonEmptyList
import cats.effect.IO
import cats.syntax.all._
import com.kanzen.audit.MutationBoundary
import com.kanzen.auth.{Auth, Principal}
import com.kanzen.authz.{Actions, Authorizer, Authz, Level}
import com.kanzen.docs.{Document, DocumentRepo}
import com.kanzen.property.PropertyRepo
import com.kanzen.s3.ObjectStore
import com.kanzen.vendor.{Vendor, VendorAssetRoleRow, VendorFinanceRow, VendorMaintenanceRow, VendorRepo, VendorService}
import doobie.ConnectionIO
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.model.StatusCode
import sttp.tapir._
import sttp.tapir.generic.auto._
import sttp.tapir.json.circe._
import sttp.tapir.server.ServerEndpoint

import java.time.{Instant, LocalDate}
import java.util.UUID

/** F09 / Issue #35 — vendors & contacts, property-scoped approval, and permission-safe connected history across
  * Maintenance, Bills & Expenses, Documents, and Asset/Product Supply Roles.
  */
object Vendors {
  private type Out[A] = Either[(StatusCode, ApiError), A]
  private val DOC_PRESIGN_TTL = 300

  final case class VendorView(
      id: UUID,
      name: String,
      `type`: String,
      trade: Option[String],
      ndaUntil: Option[LocalDate],
      insuranceUntil: Option[LocalDate],
      rating: Option[BigDecimal]
  )
  final case class VendorDetail(vendor: VendorView, approvedProperties: List[UUID])
  final case class CreateReq(
      name: String,
      `type`: Option[String],
      trade: Option[String],
      ndaUntil: Option[LocalDate],
      insuranceUntil: Option[LocalDate],
      rating: Option[BigDecimal]
  )
  final case class ApproveReq(propertyId: UUID)
  final case class OkResult(ok: Boolean)

  // ---- Vendor Connected History DTOs (#35) ----
  final case class VendorMaintenanceItem(
      id: UUID,
      recordType: String, // plan | log | defect
      title: String,
      frequency: Option[String],
      date: Option[LocalDate],
      propertyId: Option[UUID],
      propertyName: Option[String],
      costMinor: Option[Long],
      currency: Option[String],
      notes: Option[String],
      route: String
  )

  final case class VendorFinanceItem(
      id: UUID,
      recordType: String, // bill | expense
      payee: String,
      description: Option[String],
      amountMinor: Long,
      currency: String,
      status: String,
      date: Option[LocalDate],
      varianceFlag: Boolean,
      propertyId: Option[UUID],
      propertyName: Option[String],
      route: String
  )

  final case class VendorDocumentItem(
      id: UUID,
      name: String,
      category: String,
      contentType: Option[String],
      sizeBytes: Option[Long],
      visibility: String,
      role: Option[String],
      url: Option[String],
      createdAt: Instant,
      route: String
  )

  final case class VendorAssetRoleItem(
      id: UUID,
      kind: String, // party | warranty | insurance | product_vendor
      role: String,
      targetId: UUID,
      title: String,
      propertyId: Option[UUID],
      propertyName: Option[String],
      detail: Option[String],
      date: Option[LocalDate],
      route: String
  )

  final case class HistorySection[A](
      items: List[A],
      total: Int,
      limit: Int,
      offset: Int,
      restricted: Boolean = false
  )

  final case class VendorHistoryResponse(
      vendor: VendorView,
      approvedProperties: List[UUID],
      maintenance: HistorySection[VendorMaintenanceItem],
      finance: HistorySection[VendorFinanceItem],
      documents: HistorySection[VendorDocumentItem],
      assetRoles: HistorySection[VendorAssetRoleItem]
  )

  private def view(v: Vendor): VendorView =
    VendorView(v.id, v.name, v.`type`, v.trade, v.ndaUntil, v.insuranceUntil, v.rating)

  private val forbidden: (StatusCode, ApiError) =
    (StatusCode.Forbidden, ApiError(403, "forbidden", "no access to vendors"))
  private val notFound: (StatusCode, ApiError) = (StatusCode.NotFound, ApiError(404, "not_found", "No such vendor."))
  private def badReq(m: String): (StatusCode, ApiError) = (StatusCode.BadRequest, ApiError(400, "bad_request", m))

  private def scopedIds(p: Principal): ConnectionIO[Set[UUID]] =
    PropertyRepo.listForPrincipal(p.tenantId, p.userId).map(_.map(_.id).toSet)

  private def hasExplicitUserPropScope(p: Principal): ConnectionIO[Boolean] =
    sql"""select exists(
            select 1 from user_property_scopes where user_id = ${p.userId} and tenant_id = ${p.tenantId}
            union all
            select 1 from team_property_scopes tps
            join team_members tm on tm.team_id = tps.team_id and tm.tenant_id = tps.tenant_id
            where tm.user_id = ${p.userId} and tps.tenant_id = ${p.tenantId}
          )""".query[Boolean].unique

  private def propertyAllowed(
      p: Principal,
      authz: Authorizer,
      scoped: Set[UUID],
      explicitScope: Boolean,
      resource: String,
      propertyId: Option[UUID]
  ): Boolean = {
    val grantScope = authz.propertyScope(resource)
    propertyId match {
      case Some(pid) =>
        scoped.contains(pid) &&
        authz.canInProperty(Level.Read, resource, pid) &&
        grantScope.forall(_.contains(pid))
      case None =>
        grantScope.isEmpty && !(p.role == "staff" && explicitScope && resource != "product")
    }
  }

  def list(xa: Transactor[IO], p: Principal): IO[Out[List[VendorView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedIds(p)
      rows <-
        if (!authz.can(Actions.byKey("vendor:view"))) List.empty[Vendor].pure[ConnectionIO]
        else if (p.role == "staff")
          NonEmptyList
            .fromList(scoped.toList)
            .fold(List.empty[Vendor].pure[ConnectionIO])(nel => VendorRepo.listForProperties(nel, p.tenantId))
        else VendorRepo.listAll(p.tenantId)
    } yield if (!authz.can(Actions.byKey("vendor:view"))) Left(forbidden) else Right(rows.map(view))
    tx.transact(xa)
  }

  def detail(xa: Transactor[IO], p: Principal, id: UUID): IO[Out[VendorDetail]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedIds(p)
      vendor <- VendorRepo.find(id, p.tenantId)
      props <- vendor.fold(List.empty[UUID].pure[ConnectionIO])(v => VendorRepo.propertiesOf(v.id, p.tenantId))
    } yield
      if (!authz.can(Actions.byKey("vendor:view"))) Left(forbidden)
      else
        vendor match {
          case None => Left(notFound)
          case Some(v) =>
            val approvedInScope = props.exists(scoped.contains)
            if (p.role == "staff" && !approvedInScope) Left(forbidden)
            else Right(VendorDetail(view(v), props.filter(scoped.contains)))
        }
    tx.transact(xa)
  }

  def history(
      xa: Transactor[IO],
      p: Principal,
      id: UUID,
      kind: Option[String] = None,
      q: Option[String] = None,
      limit: Option[Int] = None,
      offset: Option[Int] = None,
      store: Option[ObjectStore] = None
  ): IO[Out[VendorHistoryResponse]] =
    VendorService.normalizeHistoryKind(kind) match {
      case Left(msg) => IO.pure(Left(badReq(msg)))
      case Right(normKind) =>
        val lim = VendorService.clampLimit(limit)
        val off = VendorService.clampOffset(offset)
        val wantMaint = normKind == "all" || normKind == "maintenance"
        val wantFin = normKind == "all" || normKind == "finance"
        val wantDocs = normKind == "all" || normKind == "documents"
        val wantAssets = normKind == "all" || normKind == "assets"

        val tx = for {
          authz <- Authz.forUser(p.userId, p.role, p.tenantId)
          scoped <- scopedIds(p)
          explicitScope <- hasExplicitUserPropScope(p)
          vendorOpt <- VendorRepo.find(id, p.tenantId)
          props <- vendorOpt.fold(List.empty[UUID].pure[ConnectionIO])(v => VendorRepo.propertiesOf(v.id, p.tenantId))

          canMaint = authz.can(Actions.byKey("maintenance:view"))
          canDefect = authz.can(Actions.byKey("defect:view"))
          canBills = authz.can(Actions.byKey("bill:view"))
          canExpenses = authz.can(Actions.byKey("expense:view"))
          canDocs = authz.can(Actions.byKey("document:view"))
          canAssets = authz.can(Actions.byKey("asset:view"))
          canInsuredValue = authz.can(Level.Read, "asset", Some("insured_value"))
          canProducts = authz.can(Actions.byKey("product:view"))

          maintRows <- vendorOpt match {
            case Some(v) if wantMaint && (canMaint || canDefect) =>
              VendorRepo.maintenanceHistory(v.id, v.name, p.tenantId)
            case _ => List.empty[VendorMaintenanceRow].pure[ConnectionIO]
          }
          billRows <- vendorOpt match {
            case Some(v) if wantFin && canBills => VendorRepo.billsForVendor(v.name, p.tenantId)
            case _ => List.empty[VendorFinanceRow].pure[ConnectionIO]
          }
          expenseRows <- vendorOpt match {
            case Some(v) if wantFin && canExpenses => VendorRepo.expensesForVendor(v.name, p.tenantId)
            case _ => List.empty[VendorFinanceRow].pure[ConnectionIO]
          }
          docRows <- vendorOpt match {
            case Some(v) if wantDocs && canDocs => DocumentRepo.documentsForWithRole("vendor", v.id, p.tenantId)
            case _ => List.empty[(Document, Option[String])].pure[ConnectionIO]
          }
          partyRows <- vendorOpt match {
            case Some(v) if wantAssets && canAssets => VendorRepo.assetPartiesForVendor(v.name, p.tenantId)
            case _ => List.empty[VendorAssetRoleRow].pure[ConnectionIO]
          }
          warrantyRows <- vendorOpt match {
            case Some(v) if wantAssets && canAssets => VendorRepo.assetWarrantiesForVendor(v.name, p.tenantId)
            case _ => List.empty[VendorAssetRoleRow].pure[ConnectionIO]
          }
          insuranceRows <- vendorOpt match {
            case Some(v) if wantAssets && canAssets && canInsuredValue =>
              VendorRepo.assetInsuranceForVendor(v.name, p.tenantId)
            case _ => List.empty[VendorAssetRoleRow].pure[ConnectionIO]
          }
          productRows <- vendorOpt match {
            case Some(v) if wantAssets && canProducts => VendorRepo.productRolesForVendor(v.name, p.tenantId)
            case _ => List.empty[VendorAssetRoleRow].pure[ConnectionIO]
          }
        } yield {
          if (!authz.can(Actions.byKey("vendor:view"))) Left(forbidden)
          else
            vendorOpt match {
              case None => Left(notFound)
              case Some(v) =>
                val approvedInScope = props.exists(scoped.contains)
                if (p.role == "staff" && !approvedInScope) Left(forbidden)
                else {
                  val canSeeMaintCosts = canBills || canExpenses
                  val filteredMaint = maintRows
                    .filter { r =>
                      val res = if (r.recordType == "defect") "defect" else "maintenance"
                      val typeOk = if (r.recordType == "defect") canDefect else canMaint
                      typeOk &&
                      propertyAllowed(p, authz, scoped, explicitScope, res, r.propertyId) &&
                      VendorService.matchesQuery(q, Some(r.title), r.notes, r.propertyName, r.frequency)
                    }
                    .map { r =>
                      val route =
                        if (r.recordType == "defect") r.propertyId.fold("/properties")(pid => s"/properties/$pid")
                        else "/maintenance"
                      VendorMaintenanceItem(
                        r.id,
                        r.recordType,
                        r.title,
                        r.frequency,
                        r.date,
                        r.propertyId,
                        r.propertyName,
                        if (canSeeMaintCosts) r.costMinor else None,
                        if (canSeeMaintCosts) r.currency else None,
                        r.notes,
                        route
                      )
                    }
                  val (maintPage, maintTotal) = VendorService.slicePage(filteredMaint, lim, off)
                  val maintSec = HistorySection(
                    items = if (wantMaint) maintPage else Nil,
                    total = if (wantMaint) maintTotal else 0,
                    limit = lim,
                    offset = off,
                    restricted = !canMaint && !canDefect
                  )

                  val filteredFin = (billRows.filter(r =>
                    propertyAllowed(p, authz, scoped, explicitScope, "bill", r.propertyId)
                  ) ++ expenseRows.filter(r =>
                    propertyAllowed(p, authz, scoped, explicitScope, "expense", r.propertyId)
                  )).filter(r =>
                    VendorService.matchesQuery(q, Some(r.payee), r.description, r.propertyName, Some(r.status))
                  ).map { r =>
                    VendorFinanceItem(
                      r.id,
                      r.recordType,
                      r.payee,
                      r.description,
                      r.amountMinor,
                      r.currency,
                      r.status,
                      r.date,
                      r.varianceFlag,
                      r.propertyId,
                      r.propertyName,
                      "/finance"
                    )
                  }
                  val (finPage, finTotal) = VendorService.slicePage(filteredFin, lim, off)
                  val finSec = HistorySection(
                    items = if (wantFin) finPage else Nil,
                    total = if (wantFin) finTotal else 0,
                    limit = lim,
                    offset = off,
                    restricted = !canBills || !canExpenses
                  )

                  val filteredDocs = docRows.filter { case (d, linkRole) =>
                    DocumentRepo.canAccessDocument(p, authz, scoped, d) &&
                    VendorService.matchesQuery(q, Some(d.name), Some(d.category), linkRole)
                  }
                  val (docPageRaw, docTotal) = VendorService.slicePage(filteredDocs, lim, off)

                  val filteredAssets = (
                    (partyRows ++ warrantyRows ++ insuranceRows).filter(r =>
                      propertyAllowed(p, authz, scoped, explicitScope, "asset", r.propertyId)
                    ) ++ productRows.filter(r =>
                      propertyAllowed(p, authz, scoped, explicitScope, "product", r.propertyId)
                    )
                  ).filter(r => VendorService.matchesQuery(q, Some(r.title), Some(r.role), r.detail, r.propertyName))
                    .map { r =>
                      val route = if (r.kind == "product_vendor") "/supplies" else s"/inventory/${r.targetId}"
                      VendorAssetRoleItem(
                        r.id,
                        r.kind,
                        r.role,
                        r.targetId,
                        r.title,
                        r.propertyId,
                        r.propertyName,
                        r.detail,
                        r.date,
                        route
                      )
                    }
                  val (assetPage, assetTotal) = VendorService.slicePage(filteredAssets, lim, off)
                  val assetSec = HistorySection(
                    items = if (wantAssets) assetPage else Nil,
                    total = if (wantAssets) assetTotal else 0,
                    limit = lim,
                    offset = off,
                    restricted = !canAssets && !canProducts
                  )

                  Right((v, props.filter(scoped.contains), maintSec, finSec, docPageRaw, docTotal, canDocs, assetSec))
                }
            }
        }

        tx.transact(xa).flatMap {
          case Left(e) => IO.pure(Left(e))
          case Right((v, visibleProps, maintSec, finSec, docPageRaw, docTotal, canDocs, assetSec)) =>
            val docsIo: IO[List[VendorDocumentItem]] =
              if (!wantDocs) IO.pure(Nil)
              else
                docPageRaw.traverse { case (d, linkRole) =>
                  val urlIo: IO[Option[String]] = (store, d.s3Key) match {
                    case (Some(st), Some(key)) if key.nonEmpty =>
                      st.exists(key).flatMap {
                        case true => st.presignGet(key, DOC_PRESIGN_TTL).map(Some(_))
                        case false => IO.pure(None)
                      }
                    case _ => IO.pure(None)
                  }
                  urlIo.map { urlOpt =>
                    VendorDocumentItem(
                      d.id,
                      d.name,
                      d.category,
                      d.contentType,
                      d.sizeBytes,
                      d.visibility,
                      linkRole,
                      urlOpt,
                      d.createdAt,
                      "/documents"
                    )
                  }
                }
            docsIo.map { docItems =>
              val docSec = HistorySection(
                items = docItems,
                total = if (wantDocs) docTotal else 0,
                limit = lim,
                offset = off,
                restricted = !canDocs
              )
              Right(
                VendorHistoryResponse(
                  view(v),
                  visibleProps,
                  maintSec,
                  finSec,
                  docSec,
                  assetSec
                )
              ): Out[VendorHistoryResponse]
            }
        }
    }

  def create(xa: Transactor[IO], p: Principal, req: CreateReq): IO[Out[VendorView]] = {
    val tx = Authz.forUser(p.userId, p.role, p.tenantId).flatMap { authz =>
      if (!authz.can(Actions.byKey("vendor:create")))
        MutationBoundary.deny[ApiError, VendorView](
          p,
          "vendor.create",
          "vendor",
          detail = Json.obj("name" -> req.name.asJson),
          err = forbidden
        )
      else
        MutationBoundary
          .auditedResult(p, "vendor.create", "vendor")(
            VendorRepo
              .insert(
                p.userId,
                p.tenantId,
                req.name,
                req.`type`.getOrElse("business"),
                req.trade,
                req.ndaUntil,
                req.insuranceUntil,
                req.rating
              )
              .map(view)
          )(
            targetIdOf = v => Some(v.id),
            detailOf = v => Json.obj("name" -> v.name.asJson, "trade" -> v.trade.asJson)
          )
          .map(Right(_): Out[VendorView])
    }
    tx.transact(xa)
  }

  def approve(xa: Transactor[IO], p: Principal, vendorId: UUID, propertyId: UUID): IO[Out[OkResult]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedIds(p)
      vendor <- VendorRepo.find(vendorId, p.tenantId)
      res <-
        if (!authz.can(Actions.byKey("vendor:edit")))
          MutationBoundary.deny[ApiError, OkResult](
            p,
            "vendor.approve_property",
            "vendor",
            Some(vendorId),
            Json.obj("propertyId" -> propertyId.asJson),
            forbidden
          )
        else if (vendor.isEmpty) (Left(notFound): Out[OkResult]).pure[ConnectionIO]
        else if (!scoped.contains(propertyId)) (Left(notFound): Out[OkResult]).pure[ConnectionIO]
        else
          MutationBoundary
            .audited(
              p,
              "vendor.approve_property",
              "vendor",
              Some(vendorId),
              Json.obj("propertyId" -> propertyId.asJson)
            )(VendorRepo.approveForProperty(vendorId, propertyId, p.tenantId).as(OkResult(true)))
            .map(Right(_): Out[OkResult])
    } yield res
    tx.transact(xa)
  }

  def selectable(xa: Transactor[IO], p: Principal, propertyId: UUID): IO[Out[List[VendorView]]] = {
    val tx = for {
      authz <- Authz.forUser(p.userId, p.role, p.tenantId)
      scoped <- scopedIds(p)
      rows <-
        if (authz.can(Actions.byKey("vendor:view")) && scoped.contains(propertyId))
          VendorRepo.selectableFor(propertyId, p.tenantId)
        else List.empty[Vendor].pure[ConnectionIO]
    } yield
      if (!authz.can(Actions.byKey("vendor:view"))) Left(forbidden)
      else if (!scoped.contains(propertyId)) Left(notFound)
      else Right(rows.map(view))
    tx.transact(xa)
  }

  // ---- endpoints ----
  private val err = statusCode.and(jsonBody[ApiError])

  val listEndpoint: Endpoint[String, Unit, (StatusCode, ApiError), List[VendorView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "vendors")
      .errorOut(err)
      .out(jsonBody[List[VendorView]])
      .summary("Vendors (Staff see only their property's)")

  val selectableEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), List[VendorView], Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "vendors" / "selectable")
      .in(query[UUID]("property"))
      .errorOut(err)
      .out(jsonBody[List[VendorView]])
      .summary("Assignable vendors for a property (approved + insured)")

  val detailEndpoint: Endpoint[String, UUID, (StatusCode, ApiError), VendorDetail, Any] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "vendors" / path[UUID]("id"))
      .errorOut(err)
      .out(jsonBody[VendorDetail])
      .summary("A vendor + its approved properties")

  val historyEndpoint: Endpoint[
    String,
    (UUID, Option[String], Option[String], Option[Int], Option[Int]),
    (StatusCode, ApiError),
    VendorHistoryResponse,
    Any
  ] =
    sttp.tapir.endpoint.get
      .securityIn(auth.bearer[String]())
      .in("api" / "vendors" / path[UUID]("id") / "history")
      .in(query[Option[String]]("kind"))
      .in(query[Option[String]]("q"))
      .in(query[Option[Int]]("limit"))
      .in(query[Option[Int]]("offset"))
      .errorOut(err)
      .out(jsonBody[VendorHistoryResponse])
      .summary("Permission-filtered connected history for a vendor (maintenance, bills/expenses, documents, assets)")

  val createEndpoint: Endpoint[String, CreateReq, (StatusCode, ApiError), VendorView, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "vendors")
      .in(jsonBody[CreateReq])
      .errorOut(err)
      .out(jsonBody[VendorView])
      .summary("Add a vendor (Manager+)")

  val approveEndpoint: Endpoint[String, (UUID, ApproveReq), (StatusCode, ApiError), OkResult, Any] =
    sttp.tapir.endpoint.post
      .securityIn(auth.bearer[String]())
      .in("api" / "vendors" / path[UUID]("id") / "properties")
      .in(jsonBody[ApproveReq])
      .errorOut(err)
      .out(jsonBody[OkResult])
      .summary("Approve a vendor for a property (Manager+)")

  def serverEndpoints(
      a: Auth,
      xa: Transactor[IO],
      store: Option[ObjectStore] = None
  ): List[ServerEndpoint[Any, IO]] = List(
    listEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (_: Unit) => list(xa, p)),
    selectableEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (prop: UUID) => selectable(xa, p, prop)),
    detailEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (id: UUID) => detail(xa, p, id)),
    historyEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, kind, q, limit, offset) => history(xa, p, id, kind, q, limit, offset, store) }),
    createEndpoint.serverSecurityLogic(a.securityLogic).serverLogic(p => (r: CreateReq) => create(xa, p, r)),
    approveEndpoint
      .serverSecurityLogic(a.securityLogic)
      .serverLogic(p => { case (id, r) => approve(xa, p, id, r.propertyId) })
  )

  val endpoints: List[AnyEndpoint] =
    List(listEndpoint, selectableEndpoint, detailEndpoint, historyEndpoint, createEndpoint, approveEndpoint)
}
