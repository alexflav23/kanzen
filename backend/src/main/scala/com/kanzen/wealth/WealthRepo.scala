package com.kanzen.wealth

import cats.syntax.all._
import com.kanzen.tenant.Tenant
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.temporal.{ChronoUnit, WeekFields}
import java.time.{Instant, LocalDate}
import java.util.{Locale, UUID}

final case class Entity(
    id: UUID,
    name: String,
    kind: String,
    jurisdiction: Option[String],
    baseCurrency: String,
    parentEntityId: Option[UUID],
    ownershipPct: Double = 100.0
)

final case class WealthAccount(
    id: UUID,
    code: String,
    name: String,
    accountType: String,
    currency: String,
    balanceMinor: Long,
    subkind: Option[String],
    entityId: Option[UUID] = None
)

final case class OwnershipEdge(
    id: UUID,
    tenantId: UUID,
    parentEntityId: UUID,
    parentName: String,
    childEntityId: UUID,
    childName: String,
    ownershipPct: Double,
    effectiveFrom: LocalDate,
    notes: Option[String]
)

final case class BeneficialOwnershipEntry(
    ultimateOwnerId: UUID,
    ultimateOwnerName: String,
    ultimateOwnerKind: String,
    targetEntityId: UUID,
    targetEntityName: String,
    targetEntityKind: String,
    targetJurisdiction: Option[String],
    effectiveOwnershipPct: Double,
    pathDescription: String
)

final case class IlliquidAssetValuation(
    assetId: UUID,
    title: String,
    vertical: Option[String],
    amountMinor: Long,
    currency: String,
    valuedAt: Option[LocalDate],
    valuationKind: String,
    ageDays: Option[Long],
    freshness: String // "fresh" | "illiquid_stale"
)

final case class WealthLiability(
    id: UUID,
    tenantId: UUID,
    entityId: UUID,
    glAccountId: Option[UUID],
    name: String,
    kind: String,
    currency: String,
    principalOutstandingMinor: Long,
    creditLimitMinor: Option[Long],
    collateralValueMinor: Option[Long],
    ltvLimitPct: Option[Double],
    ltvWarningPct: Option[Double],
    interestRateBps: Int,
    counterpartyEntityId: Option[UUID],
    createdAt: Instant
)

final case class LiabilityRepaymentRecord(
    id: UUID,
    liabilityId: UUID,
    eventKind: String,
    principalMinor: Long,
    interestMinor: Long,
    currency: String,
    occurredOn: LocalDate,
    glTransactionId: Option[UUID],
    memo: Option[String],
    createdAt: Instant
)

final case class PeriodLockRecord(
    id: UUID,
    tenantId: UUID,
    entityId: Option[UUID],
    periodEndDate: LocalDate,
    status: String,
    lockedBy: UUID,
    lockedAt: Instant,
    unlockedBy: Option[UUID],
    unlockedAt: Option[Instant],
    unlockReason: Option[String],
    notes: Option[String]
)

final case class NetWorthSnapshotPoint(
    id: UUID,
    entityId: Option[UUID],
    asOf: LocalDate,
    assetsMinor: Long,
    liabilitiesMinor: Long,
    netMinor: Long,
    currency: String
)

/** Issue #21 — Pure ownership DAG validator (arbitrary-depth DFS circular-ownership detection + <=100% cap) and
  * transitive beneficial-ownership / consolidation-weight calculator.
  */
object OwnershipGraph {

  def validateEdge(
      existingEdges: List[(UUID, UUID, Double)],
      parentId: UUID,
      childId: UUID,
      ownershipPct: Double
  ): Either[(String, String), Unit] = {
    if (ownershipPct <= 0.0 || ownershipPct > 100.0 || ownershipPct.isNaN || ownershipPct.isInfinite)
      Left("invalid_ownership_pct" -> "ownershipPct must be strictly > 0 and <= 100")
    else if (parentId == childId)
      Left("circular_ownership" -> "An entity cannot own itself")
    else {
      val withoutSamePair = existingEdges.filterNot { case (p, c, _) => p == parentId && c == childId }
      val nextEdges = withoutSamePair :+ (parentId, childId, ownershipPct)

      // Check sum(ownership_pct) <= 100% per child entity
      val incomingSum = nextEdges.collect { case (_, c, pct) if c == childId => pct }.sum
      if (incomingSum > 100.0001)
        Left(
          "ownership_exceeds_100" -> f"Total ownership of child entity ($incomingSum%.4f%%) cannot exceed 100%%"
        )
      else {
        // Deep DFS cycle check: starting from childId, can we reach parentId via existing outgoing edges?
        val adj: Map[UUID, List[UUID]] =
          withoutSamePair.groupMap(_._1)(_._2)

        def canReach(from: UUID, target: UUID, visited: Set[UUID]): Boolean =
          if (from == target) true
          else if (visited.contains(from)) false
          else {
            val nexts = adj.getOrElse(from, Nil)
            nexts.exists(n => canReach(n, target, visited + from))
          }

        if (canReach(childId, parentId, Set.empty))
          Left(
            "circular_ownership" -> "Circular ownership detected across the entity ownership graph"
          )
        else Right(())
      }
    }
  }

  /** Compute transitive beneficial ownership from ultimate root owners to all owned entities. */
  def computeBeneficialOwnership(
      entities: List[Entity],
      edges: List[(UUID, UUID, Double)]
  ): List[BeneficialOwnershipEntry] = {
    val byId = entities.map(e => e.id -> e).toMap
    val mergedEdges: List[(UUID, UUID, Double)] = {
      val explicitPairs = edges.map { case (p, c, _) => (p, c) }.toSet
      val fallbackFromParentCol = entities.flatMap { e =>
        e.parentEntityId.collect {
          case pid if !explicitPairs.contains((pid, e.id)) && byId.contains(pid) =>
            (pid, e.id, e.ownershipPct)
        }
      }
      edges ++ fallbackFromParentCol
    }

    val adj: Map[UUID, List[(UUID, Double)]] =
      mergedEdges.groupMap(_._1)(row => (row._2, row._3))
    val hasIncoming: Set[UUID] = mergedEdges.map(_._2).toSet
    val roots = entities.filterNot(e => hasIncoming.contains(e.id)).sortBy(_.name)

    def dfsPaths(
        root: Entity,
        curId: UUID,
        curFactor: Double,
        pathNames: List[String],
        visited: Set[UUID]
    ): List[(UUID, Double, String)] = {
      adj.getOrElse(curId, Nil).flatMap { case (childId, pct) =>
        if (visited.contains(childId)) Nil
        else {
          val childName = byId.get(childId).map(_.name).getOrElse(childId.toString.take(8))
          val nextFactor = curFactor * (pct / 100.0)
          val nextPath = pathNames :+ f"$childName (${pct}%.2f%%)"
          val here = (childId, nextFactor * 100.0, nextPath.mkString(" -> "))
          here :: dfsPaths(root, childId, nextFactor, nextPath, visited + childId)
        }
      }
    }

    roots.flatMap { root =>
      val rawPaths = dfsPaths(root, root.id, 1.0, List(root.name), Set(root.id))
      rawPaths
        .groupBy(_._1)
        .toList
        .flatMap { case (targetId, paths) =>
          byId.get(targetId).map { target =>
            val totalPct = math.min(100.0, paths.map(_._2).sum)
            val roundedPct = BigDecimal(totalPct).setScale(4, BigDecimal.RoundingMode.HALF_UP).toDouble
            BeneficialOwnershipEntry(
              ultimateOwnerId = root.id,
              ultimateOwnerName = root.name,
              ultimateOwnerKind = root.kind,
              targetEntityId = target.id,
              targetEntityName = target.name,
              targetEntityKind = target.kind,
              targetJurisdiction = target.jurisdiction,
              effectiveOwnershipPct = roundedPct,
              pathDescription = paths.map(_._3).mkString(" + ")
            )
          }
        }
        .sortBy(_.targetEntityName)
    }
  }

  /** Effective household consolidation weight in `(0.0, 1.0]` per entity: root entities carry `1.0` (`100%`), while
    * subsidiaries carry the sum of transitive ownership percentages from roots (e.g. `0.60` for a 60%-owned SPV).
    */
  def consolidationWeights(
      entities: List[Entity],
      edges: List[(UUID, UUID, Double)]
  ): Map[UUID, Double] = {
    val beneficial = computeBeneficialOwnership(entities, edges)
    val ownedSums = beneficial.groupMapReduce(_.targetEntityId)(_.effectiveOwnershipPct / 100.0)(_ + _)
    entities.map { e =>
      val w = ownedSums.getOrElse(e.id, 1.0)
      e.id -> math.min(1.0, math.max(0.0, w))
    }.toMap
  }
}

/** Wave G (F42/F39/F41/F43) + Issue #21 — entity-scoped chart of accounts, ownership graph, inter-entity eliminations,
  * illiquid registry valuations, liabilities/LTV, period locks, statements and net worth.
  */
object WealthRepo {

  val IlliquidStaleThresholdDays: Long = 365L

  def createEntity(
      ownerId: UUID,
      name: String,
      kind: String,
      jurisdiction: Option[String],
      baseCurrency: String,
      parent: Option[UUID],
      tenantId: UUID = Tenant.DefaultId,
      ownershipPct: Double = 100.0
  ): ConnectionIO[UUID] =
    for {
      id <- sql"""insert into wealth_entities (
                    tenant_id, owner_id, name, kind, jurisdiction, base_currency, parent_entity_id, ownership_pct
                  )
                  values ($tenantId, $ownerId, $name, $kind, $jurisdiction, $baseCurrency, $parent, $ownershipPct)
                  returning id"""
        .query[UUID]
        .unique
      _ <- parent.traverse_ { pid =>
        sql"""insert into entity_ownership_edges (tenant_id, owner_id, parent_entity_id, child_entity_id, ownership_pct)
              values ($tenantId, $ownerId, $pid, $id, $ownershipPct)
              on conflict (tenant_id, parent_entity_id, child_entity_id) do update set
                ownership_pct = excluded.ownership_pct""".update.run
      }
    } yield id

  def entities(ownerId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[List[Entity]] =
    sql"""select id, name, kind, jurisdiction, base_currency, parent_entity_id, ownership_pct::double precision
          from wealth_entities
          where owner_id = $ownerId and tenant_id = $tenantId
          order by name"""
      .query[Entity]
      .to[List]

  def findEntity(id: UUID, ownerId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Option[Entity]] =
    sql"""select id, name, kind, jurisdiction, base_currency, parent_entity_id, ownership_pct::double precision
          from wealth_entities
          where id = $id and owner_id = $ownerId and tenant_id = $tenantId"""
      .query[Entity]
      .option

  def updateEntity(
      id: UUID,
      ownerId: UUID,
      name: String,
      kind: String,
      jurisdiction: Option[String],
      parent: Option[UUID],
      tenantId: UUID = Tenant.DefaultId,
      ownershipPct: Double = 100.0
  ): ConnectionIO[Int] =
    for {
      oldParentOpt <-
        sql"select parent_entity_id from wealth_entities where id = $id and owner_id = $ownerId and tenant_id = $tenantId"
          .query[Option[UUID]]
          .option
          .map(_.flatten)
      n <- sql"""update wealth_entities
                 set name = $name, kind = $kind, jurisdiction = $jurisdiction,
                     parent_entity_id = $parent, ownership_pct = $ownershipPct
                 where id = $id and owner_id = $ownerId and tenant_id = $tenantId""".update.run
      _ <- oldParentOpt.filterNot(parent.contains).traverse_ { oldPid =>
        sql"""delete from entity_ownership_edges
              where tenant_id = $tenantId and parent_entity_id = $oldPid and child_entity_id = $id""".update.run
      }
      _ <- parent.traverse_ { pid =>
        sql"""insert into entity_ownership_edges (tenant_id, owner_id, parent_entity_id, child_entity_id, ownership_pct)
              values ($tenantId, $ownerId, $pid, $id, $ownershipPct)
              on conflict (tenant_id, parent_entity_id, child_entity_id) do update set
                ownership_pct = excluded.ownership_pct""".update.run
      }
    } yield n

  def entityExists(id: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from wealth_entities where id = $id and tenant_id = $tenantId)".query[Boolean].unique

  def entityOwnedBy(id: UUID, ownerId: UUID, tenantId: UUID = Tenant.DefaultId): ConnectionIO[Boolean] =
    sql"select exists(select 1 from wealth_entities where id = $id and owner_id = $ownerId and tenant_id = $tenantId)"
      .query[Boolean]
      .unique

  // ---- Ownership Edges (#21) ----

  def rawOwnershipEdges(tenantId: UUID): ConnectionIO[List[(UUID, UUID, Double)]] =
    sql"""select parent_entity_id, child_entity_id, ownership_pct::double precision
          from entity_ownership_edges
          where tenant_id = $tenantId"""
      .query[(UUID, UUID, Double)]
      .to[List]

  def listOwnershipEdges(ownerId: UUID, tenantId: UUID): ConnectionIO[List[OwnershipEdge]] =
    sql"""select e.id, e.tenant_id, e.parent_entity_id, p.name, e.child_entity_id, c.name,
                 e.ownership_pct::double precision, e.effective_from, e.notes
          from entity_ownership_edges e
          join wealth_entities p on p.id = e.parent_entity_id and p.tenant_id = $tenantId
          join wealth_entities c on c.id = e.child_entity_id and c.tenant_id = $tenantId
          where e.tenant_id = $tenantId and p.owner_id = $ownerId and c.owner_id = $ownerId
          order by p.name, c.name"""
      .query[OwnershipEdge]
      .to[List]

  def upsertOwnershipEdge(
      ownerId: UUID,
      parentEntityId: UUID,
      childEntityId: UUID,
      ownershipPct: Double,
      effectiveFrom: LocalDate,
      notes: Option[String],
      tenantId: UUID
  ): ConnectionIO[Either[(String, String), OwnershipEdge]] =
    for {
      existing <- rawOwnershipEdges(tenantId)
      res <- OwnershipGraph.validateEdge(existing, parentEntityId, childEntityId, ownershipPct) match {
        case Left(err) => Left(err).pure[ConnectionIO]
        case Right(()) =>
          for {
            edgeId <- sql"""insert into entity_ownership_edges (
                              tenant_id, owner_id, parent_entity_id, child_entity_id, ownership_pct, effective_from, notes
                            )
                            values ($tenantId, $ownerId, $parentEntityId, $childEntityId, $ownershipPct, $effectiveFrom, $notes)
                            on conflict (tenant_id, parent_entity_id, child_entity_id) do update set
                              ownership_pct = excluded.ownership_pct,
                              effective_from = excluded.effective_from,
                              notes = excluded.notes
                            returning id""".query[UUID].unique
            _ <- sql"""update wealth_entities
                       set parent_entity_id = $parentEntityId, ownership_pct = $ownershipPct
                       where id = $childEntityId and tenant_id = $tenantId
                         and (parent_entity_id is null or parent_entity_id = $parentEntityId)""".update.run
            edge <- sql"""select e.id, e.tenant_id, e.parent_entity_id, p.name, e.child_entity_id, c.name,
                                 e.ownership_pct::double precision, e.effective_from, e.notes
                          from entity_ownership_edges e
                          join wealth_entities p on p.id = e.parent_entity_id and p.tenant_id = $tenantId
                          join wealth_entities c on c.id = e.child_entity_id and c.tenant_id = $tenantId
                          where e.id = $edgeId and e.tenant_id = $tenantId""".query[OwnershipEdge].unique
          } yield Right(edge)
      }
    } yield res

  def deleteOwnershipEdge(id: UUID, ownerId: UUID, tenantId: UUID): ConnectionIO[Boolean] =
    sql"""delete from entity_ownership_edges
          where id = $id and tenant_id = $tenantId
            and exists(select 1 from wealth_entities p where p.id = parent_entity_id and p.owner_id = $ownerId and p.tenant_id = $tenantId)
          returning parent_entity_id, child_entity_id"""
      .query[(UUID, UUID)]
      .option
      .flatMap {
        case None => false.pure[ConnectionIO]
        case Some((pid, cid)) =>
          sql"""update wealth_entities set parent_entity_id = null, ownership_pct = 100
                where id = $cid and parent_entity_id = $pid and tenant_id = $tenantId""".update.run.as(true)
      }

  // ---- Accounts & Statements ----

  def createAccount(
      ownerId: UUID,
      entityId: UUID,
      code: String,
      name: String,
      accountType: String,
      currency: String,
      subkind: Option[String],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[UUID] =
    sql"""insert into gl_accounts (tenant_id, owner_id, entity_id, code, name, type, currency, subkind)
          values ($tenantId, $ownerId, $entityId, $code, $name, $accountType, $currency, $subkind) returning id"""
      .query[UUID]
      .unique

  private def entityCond(entity: Option[UUID]): Fragment =
    entity.map(e => fr"and a.entity_id = $e").getOrElse(Fragment.empty)

  def accounts(
      ownerId: UUID,
      entity: Option[UUID],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[WealthAccount]] =
    (fr"""select a.id, a.code, a.name, a.type, a.currency,
            coalesce((select sum(s.amount_minor) from gl_splits s where s.account_id = a.id and s.tenant_id = $tenantId), 0),
            a.subkind, a.entity_id
          from gl_accounts a where a.owner_id = $ownerId and a.tenant_id = $tenantId""" ++ entityCond(
      entity
    ) ++ fr"order by a.code")
      .query[WealthAccount]
      .to[List]

  /** Signed balance per account type (the basis for balance sheet + net worth). */
  def balanceByType(
      ownerId: UUID,
      entity: Option[UUID],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Map[String, Long]] =
    (fr"""select a.type, coalesce(sum(s.amount_minor), 0)
          from gl_accounts a left join gl_splits s on s.account_id = a.id and s.tenant_id = $tenantId
          where a.owner_id = $ownerId and a.tenant_id = $tenantId""" ++ entityCond(entity) ++ fr"group by a.type")
      .query[(String, Long)]
      .to[List]
      .map(_.toMap)

  /** Income/expense totals over a period (income statement). */
  def flowByType(
      ownerId: UUID,
      entity: Option[UUID],
      from: LocalDate,
      to: LocalDate,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Map[String, Long]] =
    (fr"""select a.type, coalesce(sum(s.amount_minor), 0)
          from gl_accounts a join gl_splits s on s.account_id = a.id and s.tenant_id = $tenantId
          join gl_transactions t on t.id = s.transaction_id and t.tenant_id = $tenantId
          where a.owner_id = $ownerId and a.tenant_id = $tenantId and a.type in ('income','expense')""" ++ entityCond(
      entity
    ) ++ fr"and t.occurred_on between $from and $to group by a.type")
      .query[(String, Long)]
      .to[List]
      .map(_.toMap)

  /** Eligible F04/F20 illiquid registry asset valuations with 365-day staleness classification (#21). */
  def illiquidAssetValuations(
      ownerId: UUID,
      entityOpt: Option[UUID],
      asOf: LocalDate,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[IlliquidAssetValuation]] = {
    val entFilter = entityOpt match {
      case Some(eid) => fr"and a.attributes->>'entityId' = ${eid.toString}"
      case None => Fragment.empty
    }
    (fr"""select a.id, a.title, a.vertical,
                 coalesce(v.amount_minor, a.acquisition_cost_minor, 0) as val_minor,
                 coalesce(v.currency, a.acquisition_currency, 'GBP') as val_ccy,
                 coalesce(v.valued_at, a.acquisition_date) as val_date,
                 coalesce(v.kind, 'acquisition') as val_kind
          from assets a
          left join lateral (
            select s.kind, s.amount_minor, s.currency, s.valued_at
            from asset_valuation_snapshots s
            where s.asset_id = a.id and s.tenant_id = $tenantId and s.valued_at <= $asOf
            order by
              case when s.kind = 'market' then 0 when s.kind = 'appraisal' then 1 else 2 end,
              s.valued_at desc, s.created_at desc
            limit 1
          ) v on true
          where a.owner_id = $ownerId
            and a.tenant_id = $tenantId
            and a.deleted_at is null
            and a.ownership_status = 'owned'
            and coalesce(v.amount_minor, a.acquisition_cost_minor, 0) > 0""" ++ entFilter ++
      fr"order by a.title")
      .query[(UUID, String, Option[String], Long, String, Option[LocalDate], String)]
      .to[List]
      .map(_.map { case (aid, title, vert, amt, ccy, valDateOpt, kind) =>
        val ageOpt = valDateOpt.map(d => ChronoUnit.DAYS.between(d, asOf))
        val fresh = ageOpt match {
          case Some(days) if days <= IlliquidStaleThresholdDays => "fresh"
          case _ => "illiquid_stale"
        }
        IlliquidAssetValuation(
          assetId = aid,
          title = title,
          vertical = vert,
          amountMinor = amt,
          currency = ccy.trim.toUpperCase,
          valuedAt = valDateOpt,
          valuationKind = kind,
          ageDays = ageOpt,
          freshness = fresh
        )
      })
  }

  // ---- Liabilities, Credit Lines, Margin LTV & Repayments (#21) ----

  private val liabilityCols =
    fr"""id, tenant_id, entity_id, gl_account_id, name, kind, currency,
         principal_outstanding_minor, credit_limit_minor, collateral_value_minor,
         ltv_limit_pct::double precision, ltv_warning_pct::double precision,
         interest_rate_bps, counterparty_entity_id, created_at"""

  def createLiability(
      ownerId: UUID,
      entityId: UUID,
      glAccountId: Option[UUID],
      name: String,
      kind: String,
      currency: String,
      principalOutstandingMinor: Long,
      creditLimitMinor: Option[Long],
      collateralValueMinor: Option[Long],
      ltvLimitPct: Option[Double],
      ltvWarningPct: Option[Double],
      interestRateBps: Int,
      counterpartyEntityId: Option[UUID],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[WealthLiability] =
    (fr"""insert into wealth_liabilities (
            tenant_id, owner_id, entity_id, gl_account_id, name, kind, currency,
            principal_outstanding_minor, credit_limit_minor, collateral_value_minor,
            ltv_limit_pct, ltv_warning_pct, interest_rate_bps, counterparty_entity_id
          )
          values (
            $tenantId, $ownerId, $entityId, $glAccountId, ${name.trim}, $kind, ${currency.trim.toUpperCase},
            $principalOutstandingMinor, $creditLimitMinor, $collateralValueMinor,
            $ltvLimitPct, $ltvWarningPct, $interestRateBps, $counterpartyEntityId
          )
          returning""" ++ liabilityCols).query[WealthLiability].unique

  def findLiability(id: UUID, ownerId: UUID, tenantId: UUID): ConnectionIO[Option[WealthLiability]] =
    (fr"select" ++ liabilityCols ++ fr"from wealth_liabilities where id = $id and owner_id = $ownerId and tenant_id = $tenantId")
      .query[WealthLiability]
      .option

  def listLiabilities(
      ownerId: UUID,
      entityOpt: Option[UUID],
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[WealthLiability]] = {
    val entCond = entityOpt.fold(Fragment.empty)(e => fr"and entity_id = $e")
    (fr"select" ++ liabilityCols ++ fr"from wealth_liabilities where owner_id = $ownerId and tenant_id = $tenantId" ++ entCond ++
      fr"order by created_at desc")
      .query[WealthLiability]
      .to[List]
  }

  def recordLiabilityEvent(
      ownerId: UUID,
      liability: WealthLiability,
      eventKind: String,
      principalMinor: Long,
      interestMinor: Long,
      occurredOn: LocalDate,
      glTransactionId: Option[UUID],
      memo: Option[String],
      tenantId: UUID
  ): ConnectionIO[(WealthLiability, LiabilityRepaymentRecord)] = {
    val nextPrincipal =
      if (eventKind == "drawdown") liability.principalOutstandingMinor + principalMinor
      else math.max(0L, liability.principalOutstandingMinor - principalMinor)
    for {
      updated <- (fr"""update wealth_liabilities
                       set principal_outstanding_minor = $nextPrincipal
                       where id = ${liability.id} and tenant_id = $tenantId
                       returning""" ++ liabilityCols).query[WealthLiability].unique
      rep <- sql"""insert into liability_repayments (
                     tenant_id, owner_id, liability_id, event_kind, principal_minor,
                     interest_minor, currency, occurred_on, gl_transaction_id, memo
                   )
                   values (
                     $tenantId, $ownerId, ${liability.id}, $eventKind, $principalMinor,
                     $interestMinor, ${liability.currency}, $occurredOn, $glTransactionId, $memo
                   )
                   returning id, liability_id, event_kind, principal_minor, interest_minor,
                             currency, occurred_on, gl_transaction_id, memo, created_at"""
        .query[LiabilityRepaymentRecord]
        .unique
    } yield (updated, rep)
  }

  def listLiabilityRepayments(
      liabilityId: UUID,
      ownerId: UUID,
      tenantId: UUID
  ): ConnectionIO[List[LiabilityRepaymentRecord]] =
    sql"""select id, liability_id, event_kind, principal_minor, interest_minor,
                 currency, occurred_on, gl_transaction_id, memo, created_at
          from liability_repayments
          where liability_id = $liabilityId and owner_id = $ownerId and tenant_id = $tenantId
          order by occurred_on desc, created_at desc"""
      .query[LiabilityRepaymentRecord]
      .to[List]

  // ---- Accounting Period Close / Lock (#21) ----

  private val lockCols =
    fr"""id, tenant_id, entity_id, period_end_date, status, locked_by, locked_at,
         unlocked_by, unlocked_at, unlock_reason, notes"""

  def lockPeriod(
      tenantId: UUID,
      entityId: Option[UUID],
      periodEndDate: LocalDate,
      lockedBy: UUID,
      notes: Option[String]
  ): ConnectionIO[PeriodLockRecord] =
    (fr"""insert into accounting_period_locks (
            tenant_id, entity_id, period_end_date, status, locked_by, notes
          )
          values ($tenantId, $entityId, $periodEndDate, 'locked', $lockedBy, $notes)
          returning""" ++ lockCols).query[PeriodLockRecord].unique

  def unlockPeriod(
      id: UUID,
      tenantId: UUID,
      unlockedBy: UUID,
      reason: String
  ): ConnectionIO[Option[PeriodLockRecord]] =
    (fr"""update accounting_period_locks
          set status = 'unlocked',
              unlocked_by = $unlockedBy,
              unlocked_at = now(),
              unlock_reason = ${reason.trim}
          where id = $id and tenant_id = $tenantId
          returning""" ++ lockCols).query[PeriodLockRecord].option

  def listPeriodLocks(tenantId: UUID, entityOpt: Option[UUID]): ConnectionIO[List[PeriodLockRecord]] = {
    val entCond = entityOpt.fold(Fragment.empty)(e => fr"and (entity_id = $e or entity_id is null)")
    (fr"select" ++ lockCols ++ fr"from accounting_period_locks where tenant_id = $tenantId" ++ entCond ++
      fr"order by period_end_date desc, created_at desc")
      .query[PeriodLockRecord]
      .to[List]
  }

  // ---- Snapshots & Downsampling (#21) ----

  def saveSnapshot(
      ownerId: UUID,
      entity: Option[UUID],
      assets: Long,
      liabilities: Long,
      net: Long,
      currency: String,
      tenantId: UUID = Tenant.DefaultId,
      asOf: LocalDate = LocalDate.now()
  ): ConnectionIO[UUID] =
    sql"""insert into net_worth_snapshots (tenant_id, owner_id, entity_id, as_of, assets_minor, liabilities_minor, net_minor, currency)
          values ($tenantId, $ownerId, $entity, $asOf, $assets, $liabilities, $net, $currency) returning id"""
      .query[UUID]
      .unique

  /** Retention/downsampling policy:
    *   - `daily`: latest snapshot per calendar day
    *   - `weekly`: latest snapshot per ISO year-week
    *   - `monthly`: latest snapshot per year-month
    *   - `auto`: daily within 90 days of `referenceDate`, weekly within 365 days, monthly older than 365 days.
    */
  def downsampleSnapshots(
      points: List[NetWorthSnapshotPoint],
      granularity: String,
      referenceDate: LocalDate = LocalDate.now()
  ): List[NetWorthSnapshotPoint] = {
    val wf = WeekFields.of(Locale.UK)
    def bucketKey(d: LocalDate): String = {
      val mode = granularity.toLowerCase match {
        case "daily" | "weekly" | "monthly" => granularity.toLowerCase
        case _ =>
          val age = ChronoUnit.DAYS.between(d, referenceDate)
          if (age <= 90L) "daily" else if (age <= 365L) "weekly" else "monthly"
      }
      mode match {
        case "daily" => d.toString
        case "weekly" => f"${d.get(wf.weekBasedYear())}%04d-W${d.get(wf.weekOfWeekBasedYear())}%02d"
        case _ => f"${d.getYear}%04d-${d.getMonthValue}%02d"
      }
    }
    points
      .groupBy(p => bucketKey(p.asOf))
      .values
      .map(_.maxBy(_.asOf.toEpochDay))
      .toList
      .sortBy(_.asOf.toEpochDay)
  }

  def netWorthSnapshots(
      ownerId: UUID,
      entityOpt: Option[UUID],
      fromOpt: Option[LocalDate],
      toOpt: Option[LocalDate],
      granularity: String = "auto",
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[List[NetWorthSnapshotPoint]] = {
    val eCond = entityOpt match {
      case Some(e) => fr"and entity_id = $e"
      case None => fr"and entity_id is null"
    }
    val fCond = fromOpt.fold(Fragment.empty)(f => fr"and as_of >= $f")
    val tCond = toOpt.fold(Fragment.empty)(t => fr"and as_of <= $t")
    (fr"""select id, entity_id, as_of, assets_minor, liabilities_minor, net_minor, currency
          from net_worth_snapshots
          where owner_id = $ownerId and tenant_id = $tenantId""" ++ eCond ++ fCond ++ tCond ++
      fr"order by as_of asc, created_at asc")
      .query[NetWorthSnapshotPoint]
      .to[List]
      .map(rows => downsampleSnapshots(rows, granularity, toOpt.getOrElse(LocalDate.now())))
  }
}
