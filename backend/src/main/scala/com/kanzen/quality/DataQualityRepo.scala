package com.kanzen.quality

import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.util.UUID

final case class QualityFlag(
    id: UUID,
    assetId: Option[UUID],
    assetTitle: Option[String],
    kind: String,
    severity: String,
    status: String,
    createdAt: String
)
final case class RegistryHealth(total: Long, photographed: Long, categorised: Long, located: Long, proofed: Long)

/** F23 — data-quality detection + registry-health aggregates, strictly scoped to `tenantId`. */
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
    sql"""select f.id, f.asset_id, a.title, f.kind, f.severity, f.status, f.created_at::text
          from asset_quality_flags f
          left join assets a on a.id = f.asset_id and a.tenant_id = $tenantId
          where f.status = 'open' and f.tenant_id = $tenantId
          order by f.severity desc, f.created_at desc"""
      .query[QualityFlag]
      .to[List]

  def openFlags: ConnectionIO[List[QualityFlag]] = openFlags(Tenant.DefaultId)

  def setStatus(flagId: UUID, status: String, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Int] =
    sql"""update asset_quality_flags
          set status = $status, resolved_at = case when $status = 'open' then null else now() end
          where id = $flagId and tenant_id = $tenantId""".update.run

  private def raise(
      tenantId: UUID,
      assetId: UUID,
      ownerId: Option[UUID],
      kind: String,
      severity: String
  ): ConnectionIO[Int] =
    sql"""insert into asset_quality_flags (tenant_id, owner_id, asset_id, kind, severity)
          values ($tenantId, $ownerId, $assetId, $kind, $severity)
          on conflict (asset_id, kind) where status = 'open' do nothing""".update.run

  /** Scan all assets in `tenantId` and raise open flags for unmet checks (idempotent). Returns flags raised. */
  def scan(tenantId: UUID): ConnectionIO[Int] =
    for {
      assets <- sql"""select id, owner_id, acquisition_cost_minor from assets
                      where deleted_at is null and tenant_id = $tenantId"""
        .query[(UUID, Option[UUID], Option[Long])]
        .to[List]
      raised <- assets
        .traverse { case (id, owner, costMinor) =>
          checksFor(id, tenantId).flatMap {
            case None => 0.pure[ConnectionIO]
            case Some(c) =>
              val expensive = costMinor.exists(_ >= 150000L) // £1,500+ acquisition without proof
              List(
                (!c.hasPhoto) -> ("missing_photo", "low"),
                (!c.hasCategory) -> ("no_category", "medium"),
                (!c.hasLocation) -> ("missing_location", "low"),
                (!c.hasProof) -> ("missing_proof", "medium"),
                (expensive && !c.hasProof) -> ("expensive_no_proof", "high")
              ).collect { case (true, (k, sev)) => raise(tenantId, id, owner, k, sev) }.sequence.map(_.sum)
          }
        }
        .map(_.sum)
    } yield raised

  def scan: ConnectionIO[Int] = scan(Tenant.DefaultId)
}
