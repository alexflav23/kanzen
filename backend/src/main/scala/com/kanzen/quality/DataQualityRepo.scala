package com.kanzen.quality

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.asset.{RestructureRepo, TemplateRepo, TemplateService}
import com.kanzen.ext.CustomFieldRepo
import com.kanzen.obs.Observability
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json
import io.circe.syntax._

import java.util.UUID

final case class QualityFlag(
    id: UUID,
    assetId: Option[UUID],
    assetTitle: Option[String],
    kind: String,
    severity: String,
    status: String,
    createdAt: String,
    detail: Json = Json.obj()
)

final case class RegistryHealth(total: Long, photographed: Long, categorised: Long, located: Long, proofed: Long)

final case class ScanSummary(
    scanRunId: UUID,
    flagsRaised: Int,
    assetsScanned: Int,
    duplicatesFound: Int,
    anomaliesFound: Int,
    unknownKeysFound: Int,
    deduplicated: Boolean
)

final case class ScanRunRecord(
    id: UUID,
    triggerMode: String,
    idempotencyKey: Option[String],
    assetsScanned: Int,
    flagsRaised: Int,
    duplicatesFound: Int,
    anomaliesFound: Int,
    unknownKeysFound: Int,
    durationMs: Long,
    createdAt: String
)

/** F23 / #29 — tenant-safe completeness caching, schema-drift (`unknown_key`) detection, explainable duplicate &
  * anomaly scanning, flag routing (`resolve`, `dismiss`, `route_to_merge`), and idempotent scheduled scans.
  */
object DataQualityRepo {
  private val proofCats = fr"('receipt','invoice','proof','warranty')"

  private def photoExists(idCol: Fragment, tenantId: UUID): Fragment =
    fr"""exists(select 1 from document_links dl join documents d on d.id = dl.document_id
         where dl.target_type = 'asset' and dl.target_id =""" ++ idCol ++
      fr"and dl.tenant_id = $tenantId and d.tenant_id = $tenantId and d.category = 'photo' and d.deleted_at is null)"

  private def proofExists(idCol: Fragment, tenantId: UUID): Fragment =
    fr"""exists(select 1 from document_links dl join documents d on d.id = dl.document_id
         where dl.target_type = 'asset' and dl.target_id =""" ++ idCol ++
      fr"and dl.tenant_id = $tenantId and d.tenant_id = $tenantId and d.category in" ++ proofCats ++ fr"and d.deleted_at is null)"

  /** The four operational completeness checks for one asset within `tenantId`. */
  def checksFor(
      assetId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Option[CompletenessService.Checks]] = {
    val id = fr"$assetId"
    (fr"select" ++ photoExists(id, tenantId) ++ fr", a.category_id is not null, a.location_id is not null," ++
      proofExists(
        id,
        tenantId
      ) ++ fr"from assets a where a.id =" ++ id ++ fr"and a.tenant_id = $tenantId and a.deleted_at is null")
      .query[(Boolean, Boolean, Boolean, Boolean)]
      .option
      .map(_.map { case (p, c, l, pr) => CompletenessService.Checks(p, c, l, pr) })
  }

  /** Tenant-keyed completeness cache read-through (`asset_completeness_cache`), invalidated deterministically by DB
    * triggers whenever the asset, its linked documents, its valuations, or its schema changes.
    */
  def completenessCached(
      assetId: UUID,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Option[(Int, List[String], Boolean)]] =
    sql"""select c.score, c.missing_checks
          from asset_completeness_cache c
          join assets a on a.id = c.asset_id and a.tenant_id = $tenantId and a.deleted_at is null
          where c.tenant_id = $tenantId and c.asset_id = $assetId"""
      .query[(Int, Json)]
      .option
      .flatMap {
        case Some((sc, missingJson)) =>
          val miss = missingJson.asArray.toList.flatten.flatMap(_.asString)
          (Some((sc, miss, true)): Option[(Int, List[String], Boolean)]).pure[ConnectionIO]
        case None =>
          checksFor(assetId, tenantId).flatMap {
            case None => Option.empty[(Int, List[String], Boolean)].pure[ConnectionIO]
            case Some(checks) =>
              val sc = CompletenessService.score(checks)
              val miss = CompletenessService.missing(checks)
              val missJson = Json.fromValues(miss.map(Json.fromString))
              sql"""insert into asset_completeness_cache (tenant_id, asset_id, score, missing_checks, computed_at)
                    values ($tenantId, $assetId, $sc, $missJson, now())
                    on conflict (tenant_id, asset_id)
                    do update set score = excluded.score, missing_checks = excluded.missing_checks, computed_at = now()""".update.run
                .as(Some((sc, miss, false)))
          }
      }

  def invalidateAssetCache(assetId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"delete from asset_completeness_cache where tenant_id = $tenantId and asset_id = $assetId".update.run

  def invalidateTenantCache(tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"delete from asset_completeness_cache where tenant_id = $tenantId".update.run

  def registryHealth(tenantId: UUID): ConnectionIO[RegistryHealth] =
    (fr"""select count(*),
            count(*) filter (where""" ++ photoExists(fr"a.id", tenantId) ++ fr"""),
            count(*) filter (where a.category_id is not null),
            count(*) filter (where a.location_id is not null),
            count(*) filter (where""" ++ proofExists(fr"a.id", tenantId) ++ fr""")
          from assets a where a.deleted_at is null and a.tenant_id = $tenantId""")
      .query[(Long, Long, Long, Long, Long)]
      .unique
      .map { case (t, ph, c, l, pr) => RegistryHealth(t, ph, c, l, pr) }

  def registryHealth: ConnectionIO[RegistryHealth] = registryHealth(Tenant.DefaultId)

  def openFlags(tenantId: UUID): ConnectionIO[List[QualityFlag]] =
    sql"""select f.id, f.asset_id, a.title, f.kind, f.severity, f.status, f.created_at::text, f.detail
          from asset_quality_flags f
          left join assets a on a.id = f.asset_id and a.tenant_id = $tenantId
          where f.status = 'open' and f.tenant_id = $tenantId
          order by
            case f.severity when 'high' then 3 when 'medium' then 2 else 1 end desc,
            f.created_at desc"""
      .query[QualityFlag]
      .to[List]

  def openFlags: ConnectionIO[List[QualityFlag]] = openFlags(Tenant.DefaultId)

  def getFlag(flagId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[QualityFlag]] =
    sql"""select f.id, f.asset_id, a.title, f.kind, f.severity, f.status, f.created_at::text, f.detail
          from asset_quality_flags f
          left join assets a on a.id = f.asset_id and a.tenant_id = $tenantId
          where f.id = $flagId and f.tenant_id = $tenantId"""
      .query[QualityFlag]
      .option

  def setStatus(
      flagId: UUID,
      status: String,
      tenantId: UUID = Tenant.DefaultId,
      note: Option[String] = None,
      routedOpId: Option[UUID] = None
  ): ConnectionIO[Int] =
    sql"""update asset_quality_flags
          set status = $status,
              resolution_note = coalesce($note, resolution_note),
              routed_op_id = coalesce($routedOpId, routed_op_id),
              resolved_at = case when $status = 'open' then null else now() end
          where id = $flagId and tenant_id = $tenantId""".update.run

  /** Route a `suspected_duplicate` flag to a non-destructive asset merge within `tenantId`, preserving combined cost
    * basis & lineage and closing the flag as `merged`.
    */
  def routeFlagToMerge(
      flagId: UUID,
      explicitSurvivorId: Option[UUID],
      note: Option[String],
      tenantId: UUID
  ): ConnectionIO[Either[String, UUID]] =
    getFlag(flagId, tenantId).flatMap {
      case None => (Left("not_found"): Either[String, UUID]).pure[ConnectionIO]
      case Some(flag) =>
        val detailSurvivor = flag.detail.hcursor.get[UUID]("duplicateAssetId").toOption
        val survivorOpt = explicitSurvivorId.orElse(detailSurvivor)
        (flag.assetId, survivorOpt) match {
          case (Some(mergedId), Some(survivorId)) if mergedId != survivorId =>
            for {
              sExists <-
                sql"select exists(select 1 from assets where id = $survivorId and tenant_id = $tenantId and deleted_at is null)"
                  .query[Boolean]
                  .unique
              mExists <-
                sql"select exists(select 1 from assets where id = $mergedId and tenant_id = $tenantId and deleted_at is null)"
                  .query[Boolean]
                  .unique
              alreadySup <- RestructureRepo.isSuperseded(mergedId, tenantId)
              res <-
                if (!sExists || !mExists) (Left("not_found"): Either[String, UUID]).pure[ConnectionIO]
                else if (alreadySup) (Left("conflict"): Either[String, UUID]).pure[ConnectionIO]
                else
                  for {
                    sv <- RestructureRepo.assetCost(survivorId, tenantId).map(_.getOrElse(0L))
                    mc <- RestructureRepo.assetCost(mergedId, tenantId).map(_.getOrElse(0L))
                    combined = sv + mc
                    before = Json.obj(
                      "survivor" -> Json.obj("id" -> survivorId.asJson, "costMinor" -> sv.asJson),
                      "merged" -> Json.obj("id" -> mergedId.asJson, "costMinor" -> mc.asJson),
                      "routedFromFlagId" -> flagId.asJson
                    )
                    after = Json.obj(
                      "survivor" -> Json.obj("id" -> survivorId.asJson, "costMinor" -> combined.asJson)
                    )
                    _ <- RestructureRepo.setCost(survivorId, Some(combined), tenantId)
                    _ <- RestructureRepo.setRestructuredFrom(survivorId, List(survivorId, mergedId).asJson, tenantId)
                    _ <- RestructureRepo.supersede(mergedId, survivorId, tenantId)
                    opId <- RestructureRepo.recordFull("merge", before, after, before, after, tenantId)
                    _ <- setStatus(flagId, "merged", tenantId, note, Some(opId))
                  } yield Right(opId): Either[String, UUID]
            } yield res
          case _ =>
            (Left("bad_request"): Either[String, UUID]).pure[ConnectionIO]
        }
    }

  private def upsertOpenFlag(
      tenantId: UUID,
      assetId: UUID,
      ownerId: Option[UUID],
      kind: String,
      severity: String,
      detail: Json = Json.obj()
  ): ConnectionIO[Int] =
    sql"""insert into asset_quality_flags (tenant_id, owner_id, asset_id, kind, severity, detail)
          values ($tenantId, $ownerId, $assetId, $kind, $severity, $detail)
          on conflict (tenant_id, asset_id, kind) where status = 'open'
          do update set severity = excluded.severity, detail = excluded.detail""".update.run

  private def autoResolveOpenFlag(tenantId: UUID, assetId: UUID, kind: String): ConnectionIO[Int] =
    sql"""update asset_quality_flags
          set status = 'resolved', resolved_at = now(), resolution_note = 'auto-resolved by scan'
          where tenant_id = $tenantId and asset_id = $assetId and kind = $kind and status = 'open'""".update.run

  def listScanRuns(tenantId: UUID, limit: Int = 20): ConnectionIO[List[ScanRunRecord]] =
    sql"""select id, trigger_mode, idempotency_key, assets_scanned, flags_raised, duplicates_found,
                 anomalies_found, unknown_keys_found, duration_ms, created_at::text
          from quality_scan_runs
          where tenant_id = $tenantId
          order by created_at desc
          limit $limit"""
      .query[ScanRunRecord]
      .to[List]

  private def findRunByIdempotency(tenantId: UUID, key: String): ConnectionIO[Option[ScanSummary]] =
    sql"""select id, flags_raised, assets_scanned, duplicates_found, anomalies_found, unknown_keys_found
          from quality_scan_runs
          where tenant_id = $tenantId and idempotency_key = $key"""
      .query[(UUID, Int, Int, Int, Int, Int)]
      .option
      .map(_.map { case (id, fr, as, dup, an, uk) =>
        ScanSummary(id, fr, as, dup, an, uk, deduplicated = true)
      })

  private type AssetScanRow =
    (
        UUID,
        Option[UUID],
        String,
        Option[String],
        Option[UUID],
        Option[String],
        Option[Long],
        Option[String],
        Json,
        Option[Long]
    )

  /** Full idempotent, observable tenant-scoped scan raising completeness, `unknown_key` schema drift, explainable
    * `suspected_duplicate`, and `anomaly` flags, refreshing `asset_completeness_cache`, and recording a
    * `quality_scan_runs` row.
    */
  def scanDetailed(
      tenantId: UUID,
      triggerMode: String = "manual",
      idempotencyKey: Option[String] = None,
      triggeredBy: Option[UUID] = None
  ): ConnectionIO[ScanSummary] = {
    val cleanKey = idempotencyKey.map(_.trim).filter(_.nonEmpty)
    cleanKey.fold(Option.empty[ScanSummary].pure[ConnectionIO])(k => findRunByIdempotency(tenantId, k)).flatMap {
      case Some(existing) =>
        Observability.recordDelivery("data_quality_scan", "deduplicated")
        existing.pure[ConnectionIO]
      case None =>
        val t0 = System.currentTimeMillis()
        for {
          rows <-
            sql"""select a.id, a.owner_id, a.title, a.maker, a.category_id, a.vertical,
                         a.acquisition_cost_minor, a.acquisition_currency, a.attributes,
                         (select v.amount_minor from asset_valuation_snapshots v
                          where v.asset_id = a.id and v.tenant_id = $tenantId and v.kind = 'market'
                          order by v.valued_at desc, v.created_at desc limit 1) as latest_market
                  from assets a
                  where a.deleted_at is null and a.superseded_at is null and a.tenant_id = $tenantId
                  order by a.created_at asc, a.id asc"""
              .query[AssetScanRow]
              .to[List]

          customFieldDefs <- CustomFieldRepo.listFor("asset", tenantId)
          customFieldKeys = customFieldDefs.map(_.key).toSet

          distinctVerticals = rows.flatMap(_._6).distinct
          verticalKeyMap <- distinctVerticals
            .traverse { v =>
              TemplateRepo
                .schemaFor(v, tenantId)
                .map(sOpt => v -> sOpt.map(TemplateService.parseSchema).getOrElse(Nil).map(_.key).toSet)
            }
            .map(_.toMap)

          ownersById = rows.map(r => r._1 -> r._2).toMap

          // 1. Completeness checks + cache population + unknown_key schema-drift flags
          perAssetCounts <- rows.traverse { case (id, owner, _, _, _, verticalOpt, costMinor, _, attrs, _) =>
            for {
              cached <- completenessCached(id, tenantId)
              compCount <- cached match {
                case None => 0.pure[ConnectionIO]
                case Some((_, miss, _)) =>
                  val missSet = miss.toSet
                  val expensive = costMinor.exists(_ >= 150000L)
                  List(
                    missSet.contains("photo") -> ("missing_photo", "low", "Asset has no linked photo document."),
                    missSet.contains("category") -> ("no_category", "medium", "Asset has no assigned category."),
                    missSet.contains("location") -> ("missing_location", "low", "Asset has no assigned location."),
                    missSet.contains("proof") -> (
                      "missing_proof",
                      "medium",
                      "Asset has no linked receipt, invoice, proof, or warranty."
                    ),
                    (expensive && missSet.contains("proof")) -> (
                      "expensive_no_proof",
                      "high",
                      "High-value asset (>= 1,500 minor-unit threshold) lacks proof of value."
                    )
                  ).collect { case (true, (k, sev, exp)) =>
                    upsertOpenFlag(tenantId, id, owner, k, sev, Json.obj("explanation" -> exp.asJson))
                  }.sequence
                    .map(_.sum)
              }

              // 2. Unknown JSON/custom keys (`unknown_key` flag) — never silently ignored!
              tplKeys = verticalOpt.flatMap(verticalKeyMap.get).getOrElse(Set.empty[String])
              allowedKeys = tplKeys ++ customFieldKeys
              driftKeys = CompletenessService.unknownKeys(attrs, allowedKeys)
              ukCount <-
                if (driftKeys.nonEmpty) {
                  val detail = Json.obj(
                    "unknownKeys" -> driftKeys.asJson,
                    "vertical" -> verticalOpt.asJson,
                    "explanation" ->
                      s"Attributes contain undeclared key(s) [${driftKeys.mkString(", ")}] not present in vertical template or custom fields.".asJson
                  )
                  upsertOpenFlag(tenantId, id, owner, "unknown_key", "low", detail)
                } else {
                  autoResolveOpenFlag(tenantId, id, "unknown_key").as(0)
                }
            } yield (compCount + ukCount, if (driftKeys.nonEmpty) 1 else 0)
          }

          // 3. Explainable duplicate detection
          dupFindings = CompletenessService.detectDuplicates(
            rows.map { case (id, _, title, maker, catId, _, _, _, attrs, _) =>
              CompletenessService.AssetCandidate(id, title, maker, catId, attrs)
            }
          )
          dupRaised <- dupFindings
            .traverse { df =>
              val detail = Json.obj(
                "duplicateAssetId" -> df.duplicateAssetId.asJson,
                "duplicateAssetTitle" -> df.duplicateAssetTitle.asJson,
                "matchedOn" -> df.matchedOn.asJson,
                "similarityScore" -> df.similarityScore.asJson,
                "explanation" -> df.explanation.asJson
              )
              upsertOpenFlag(
                tenantId,
                df.assetId,
                ownersById.get(df.assetId).flatten,
                "suspected_duplicate",
                df.severity,
                detail
              )
            }
            .map(_.sum)

          // 4. Explainable valuation/cost anomaly detection
          anomFindings = CompletenessService.detectAnomalies(
            rows.map { case (id, _, title, _, catId, _, costMinor, ccy, _, mktVal) =>
              CompletenessService.AssetFinancialSnapshot(id, title, catId, costMinor, ccy, mktVal)
            }
          )
          anomRaised <- anomFindings
            .traverse { af =>
              val detail = Json.obj(
                "reasons" -> af.reasons.asJson,
                "categoryMedianMinor" -> af.categoryMedianMinor.asJson,
                "explanation" -> af.explanation.asJson
              )
              upsertOpenFlag(tenantId, af.assetId, ownersById.get(af.assetId).flatten, "anomaly", af.severity, detail)
            }
            .map(_.sum)

          baseRaised = perAssetCounts.map(_._1).sum
          ukFound = perAssetCounts.map(_._2).sum
          totalRaised = baseRaised + dupRaised + anomRaised
          elapsedMs = math.max(0L, System.currentTimeMillis() - t0)

          runId <-
            sql"""insert into quality_scan_runs
                    (tenant_id, trigger_mode, idempotency_key, assets_scanned, flags_raised,
                     duplicates_found, anomalies_found, unknown_keys_found, duration_ms, triggered_by)
                  values
                    ($tenantId, $triggerMode, $cleanKey, ${rows.size}, $totalRaised,
                     ${dupFindings.size}, ${anomFindings.size}, $ukFound, $elapsedMs, $triggeredBy)
                  returning id""".query[UUID].unique
        } yield {
          Observability.recordDelivery("data_quality_scan", "ok")
          ScanSummary(
            scanRunId = runId,
            flagsRaised = totalRaised,
            assetsScanned = rows.size,
            duplicatesFound = dupFindings.size,
            anomaliesFound = anomFindings.size,
            unknownKeysFound = ukFound,
            deduplicated = false
          )
        }
    }
  }

  /** Scan all assets in `tenantId` and raise open flags for unmet checks (idempotent). Returns flags raised. */
  def scan(tenantId: UUID): ConnectionIO[Int] =
    scanDetailed(tenantId, triggerMode = "manual").map(_.flagsRaised)

  def scan: ConnectionIO[Int] = scan(Tenant.DefaultId)
}

/** Issue #29 AC6 — Idempotent, observable, tenant-scoped scheduled scan runner. */
object QualityScanScheduler {
  def runScheduledForTenant(xa: Transactor[IO], tenantId: UUID, windowKey: String): IO[ScanSummary] =
    DataQualityRepo
      .scanDetailed(tenantId, triggerMode = "scheduled", idempotencyKey = Some(s"scheduled:$windowKey"))
      .transact(xa)

  def runAllTenantsOnce(xa: Transactor[IO], windowKey: String): IO[List[(UUID, ScanSummary)]] =
    for {
      tenantIds <- sql"select id from tenants order by created_at asc".query[UUID].to[List].transact(xa)
      results <- tenantIds.traverse(tid => runScheduledForTenant(xa, tid, windowKey).map(tid -> _))
    } yield results
}
