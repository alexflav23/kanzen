package com.kanzen.wealth

import cats.syntax.all._
import com.kanzen.fx.{FxObservation, FxRepo, MarketCalendar}
import com.kanzen.tenant.{Tenant, TenantPreferencesRepo}
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._

import java.time.LocalDate
import java.util.UUID

/** Issue #37 & #21 — Multi-currency display-currency preference resolution and historical statement translation engine:
  *   - **Never adds unlike currencies without conversion**: every converted roll-up preserves `nativeBreakdown`,
  *     `fxRatesUsed`, and `unconvertibleComponents` (when a historical rate is `unavailable` or `stale`).
  *   - **Balance Sheet**: monetary & asset/liability balances translate at the **closing spot rate** as of `asOfDate`
  *     (`effective_date <= asOfDate`); contributed equity & retained flows translate at **transaction-date historical
  *     rates** (`effective_date <= txDate`), with an explicit **FX Translation Reserve (`CTA`)** line so `Assets ==
  *     Liabilities + Equity` holds to the exact minor unit in `displayCurrency`!
  *   - **Income Statement**: revenue & expense flows translate at each transaction's **historical rate**
  *     (`effective_date <= txDate`), surfacing multi-currency `Trading:<CCY>` positions consistently with `#32`.
  *   - **Consolidation (`consolidated = true`)**: weights entities by `OwnershipGraph.consolidationWeights` and
  *     eliminates `inter_entity_counterparty_id` receivables/payables & inter-entity flows to prevent double-counting.
  */
object StatementTranslationService {

  val SupportedDisplayCurrencies: Set[String] = Set("GBP", "SGD", "USD", "EUR", "CHF")
  val FallbackDisplayCurrency: String = "GBP"

  final case class DisplayCurrencyResolution(
      displayCurrency: String,
      preferenceCurrency: String,
      fallbackApplied: Boolean
  )

  final case class NativeCurrencyTotal(
      currency: String,
      nativeAmountMinor: Long,
      convertedAmountMinor: Option[Long]
  )

  final case class FxRateUsedView(
      pair: String,
      baseCurrency: String,
      quoteCurrency: String,
      rate: Double,
      effectiveDate: LocalDate,
      provider: String,
      freshness: String,
      isOverride: Boolean
  )

  final case class UnconvertibleComponentView(
      component: String,
      currency: String,
      nativeAmountMinor: Long,
      status: String, // "unavailable" | "stale"
      reason: String
  )

  final case class StatementLineView(
      accountId: UUID,
      code: String,
      name: String,
      accountType: String,
      subkind: Option[String],
      entityId: Option[UUID],
      nativeCurrency: String,
      nativeAmountMinor: Long,
      ownershipWeight: Double,
      translatedAmountMinor: Option[Long]
  )

  final case class TradingPositionView(
      accountCode: String,
      currency: String,
      nativeBalanceMinor: Long,
      closingSpotTranslatedMinor: Option[Long]
  )

  final case class TranslatedBalanceSheetView(
      asOf: LocalDate,
      displayCurrency: String,
      assetsMinor: Long,
      liabilitiesMinor: Long,
      historicalEquityMinor: Long,
      ctaTranslationReserveMinor: Long,
      equityMinor: Long,
      eliminatedAssetsMinor: Long,
      eliminatedLiabilitiesMinor: Long,
      balances: Boolean,
      lines: List[StatementLineView],
      nativeBreakdown: List[NativeCurrencyTotal]
  )

  final case class TranslatedIncomeStatementView(
      from: LocalDate,
      to: LocalDate,
      displayCurrency: String,
      incomeMinor: Long,
      expenseMinor: Long,
      netMinor: Long,
      eliminatedIncomeMinor: Long,
      eliminatedExpenseMinor: Long,
      lines: List[StatementLineView],
      tradingPositions: List[TradingPositionView],
      nativeBreakdown: List[NativeCurrencyTotal]
  )

  final case class TranslatedNetWorthSummary(
      asOf: LocalDate,
      displayCurrency: String,
      preferenceCurrency: String,
      fallbackApplied: Boolean,
      cashAndOtherMinor: Long,
      investmentsMinor: Long,
      illiquidAssetsMinor: Long,
      assetsMinor: Long,
      liabilitiesMinor: Long,
      netMinor: Long,
      convertedTotalMinor: Long,
      illiquidAssetCount: Int,
      illiquidStaleCount: Int,
      staleQuoteCount: Int,
      illiquidItems: List[IlliquidAssetValuation],
      nativeBreakdown: List[NativeCurrencyTotal],
      fxRatesUsed: List[FxRateUsedView],
      unconvertibleComponents: List[UnconvertibleComponentView]
  )

  final case class TranslatedStatementPack(
      entityId: Option[UUID],
      entityLabel: String,
      consolidated: Boolean,
      asOf: LocalDate,
      from: LocalDate,
      to: LocalDate,
      displayCurrency: String,
      preferenceCurrency: String,
      fallbackApplied: Boolean,
      convertedTotalMinor: Long,
      balanceSheet: TranslatedBalanceSheetView,
      incomeStatement: TranslatedIncomeStatementView,
      netWorth: TranslatedNetWorthSummary,
      nativeBreakdown: List[NativeCurrencyTotal],
      fxRatesUsed: List[FxRateUsedView],
      unconvertibleComponents: List[UnconvertibleComponentView]
  )

  def resolveDisplayCurrency(
      tenantId: UUID,
      overrideCurrency: Option[String]
  ): ConnectionIO[Either[String, DisplayCurrencyResolution]] =
    TenantPreferencesRepo.get(tenantId).map { prefs =>
      val prefCcy = prefs.displayCurrency.trim
      overrideCurrency.map(_.trim).filter(_.nonEmpty) match {
        case Some(ov) if ov.equalsIgnoreCase("native") =>
          if (prefCcy.nonEmpty && !prefCcy.equalsIgnoreCase("native"))
            Right(DisplayCurrencyResolution(prefCcy.toUpperCase, prefCcy, fallbackApplied = false))
          else
            Right(DisplayCurrencyResolution(FallbackDisplayCurrency, prefCcy, fallbackApplied = true))
        case Some(ov) =>
          val up = ov.toUpperCase
          if (SupportedDisplayCurrencies.contains(up))
            Right(DisplayCurrencyResolution(up, prefCcy, fallbackApplied = false))
          else
            Left(s"displayCurrency must be one of ${SupportedDisplayCurrencies.toList.sorted.mkString(", ")}")
        case None =>
          if (
            prefCcy.nonEmpty && !prefCcy.equalsIgnoreCase("native") && SupportedDisplayCurrencies
              .contains(prefCcy.toUpperCase)
          )
            Right(DisplayCurrencyResolution(prefCcy.toUpperCase, prefCcy, fallbackApplied = false))
          else
            Right(DisplayCurrencyResolution(FallbackDisplayCurrency, prefCcy, fallbackApplied = true))
      }
    }

  private def toFxView(obs: FxObservation): FxRateUsedView =
    FxRateUsedView(
      pair = s"${obs.baseCurrency}/${obs.quoteCurrency}",
      baseCurrency = obs.baseCurrency,
      quoteCurrency = obs.quoteCurrency,
      rate = obs.rate,
      effectiveDate = obs.effectiveDate,
      provider = obs.provider,
      freshness = obs.freshness,
      isOverride = obs.isOverride
    )

  private def convertAmountOn(
      tenantId: UUID,
      componentLabel: String,
      nativeMinor: Long,
      fromCcyRaw: String,
      displayCcy: String,
      on: LocalDate
  ): ConnectionIO[(Option[Long], Option[FxRateUsedView], Option[UnconvertibleComponentView])] = {
    val fromCcy = fromCcyRaw.trim.toUpperCase
    if (nativeMinor == 0L)
      (Option(0L), Option.empty[FxRateUsedView], Option.empty[UnconvertibleComponentView]).pure[ConnectionIO]
    else if (fromCcy == displayCcy)
      (Option(nativeMinor), Option.empty[FxRateUsedView], Option.empty[UnconvertibleComponentView]).pure[ConnectionIO]
    else
      FxRepo.resolveCrossRateOn(Some(tenantId), fromCcy, displayCcy, on).map {
        case None =>
          (
            None,
            None,
            Some(
              UnconvertibleComponentView(
                component = componentLabel,
                currency = fromCcy,
                nativeAmountMinor = nativeMinor,
                status = MarketCalendar.Unavailable,
                reason = s"No historical FX rate available for $fromCcy/$displayCcy on or before $on"
              )
            )
          )
        case Some(obs) =>
          val conv = math.round(nativeMinor.toDouble * obs.rate)
          val staleWarning =
            if (obs.freshness == MarketCalendar.Stale)
              Some(
                UnconvertibleComponentView(
                  component = componentLabel,
                  currency = fromCcy,
                  nativeAmountMinor = nativeMinor,
                  status = MarketCalendar.Stale,
                  reason = s"Historical FX rate $fromCcy/$displayCcy (${obs.effectiveDate}) is stale relative to $on"
                )
              )
            else None
          (Some(conv), Some(toFxView(obs)), staleWarning)
      }
  }

  private final case class SplitHistoryRow(
      accountId: UUID,
      code: String,
      name: String,
      accountType: String,
      currency: String,
      subkind: Option[String],
      entityId: Option[UUID],
      occurredOn: LocalDate,
      amountMinor: Long,
      interEntityCounterpartyId: Option[UUID]
  )

  private def loadSplitHistory(
      ownerId: UUID,
      entityOpt: Option[UUID],
      upToDate: LocalDate,
      tenantId: UUID
  ): ConnectionIO[List[SplitHistoryRow]] = {
    val entCond = entityOpt.fold(Fragment.empty)(e => fr"and a.entity_id = $e")
    (fr"""select a.id, a.code, a.name, a.type, a.currency, a.subkind, a.entity_id,
                 t.occurred_on, s.amount_minor, s.inter_entity_counterparty_id
          from gl_accounts a
          join gl_splits s on s.account_id = a.id and s.tenant_id = $tenantId
          join gl_transactions t on t.id = s.transaction_id and t.tenant_id = $tenantId
          where a.owner_id = $ownerId
            and a.tenant_id = $tenantId
            and t.occurred_on <= $upToDate""" ++ entCond ++
      fr"order by a.code, t.occurred_on asc")
      .query[SplitHistoryRow]
      .to[List]
  }

  /** Compute multi-currency translated Net Worth (`GET /api/wealth/net-worth`) with native breakdown, FX rates, quote &
    * illiquid staleness, and ownership weighting when consolidated.
    */
  def translatedNetWorth(
      ownerId: UUID,
      entityOpt: Option[UUID],
      asOf: LocalDate = LocalDate.now(),
      displayCurrencyOverride: Option[String] = None,
      consolidated: Boolean = true,
      includeIlliquid: Boolean = true,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Either[String, TranslatedNetWorthSummary]] =
    resolveDisplayCurrency(tenantId, displayCurrencyOverride).flatMap {
      case Left(err) => err.asLeft[TranslatedNetWorthSummary].pure[ConnectionIO]
      case Right(res) =>
        val dispCcy = res.displayCurrency
        for {
          allEntities <- WealthRepo.entities(ownerId, tenantId)
          rawEdges <- WealthRepo.rawOwnershipEdges(tenantId)
          weights =
            if (entityOpt.isEmpty && consolidated) OwnershipGraph.consolidationWeights(allEntities, rawEdges)
            else Map.empty[UUID, Double]
          weightOf = (eidOpt: Option[UUID]) =>
            if (entityOpt.isDefined || !consolidated) 1.0 else eidOpt.flatMap(weights.get).getOrElse(1.0)

          splits <- loadSplitHistory(ownerId, entityOpt, asOf, tenantId)
          filteredSplits =
            if (entityOpt.isEmpty && consolidated) splits.filter(_.interEntityCounterpartyId.isEmpty)
            else splits

          // Group GL asset & liability balances per currency (weighted)
          glAssetByCcy = filteredSplits
            .filter(_.accountType == "asset")
            .groupMapReduce(_.currency.trim.toUpperCase)(r => math.round(r.amountMinor * weightOf(r.entityId)))(_ + _)
          glLiabByCcy = filteredSplits
            .filter(_.accountType == "liability")
            .groupMapReduce(_.currency.trim.toUpperCase)(r => math.round((-r.amountMinor) * weightOf(r.entityId)))(
              _ + _
            )

          holdingsWithEnt <- InvestmentRepo.holdingsWithEntity(ownerId, entityOpt, tenantId, asOf)
          staleQuoteCount = holdingsWithEnt.map(_._2).groupBy(_.securityId).values.count { hs =>
            val f = hs.head.freshness
            f == MarketCalendar.Stale || f == MarketCalendar.Unavailable
          }
          invByCcy = holdingsWithEnt.groupMapReduce(_._2.currency.trim.toUpperCase) { case (eidOpt, h) =>
            math.round(h.marketValueMinor * weightOf(eidOpt))
          }(_ + _)

          illiquidItems <-
            if (includeIlliquid) WealthRepo.illiquidAssetValuations(ownerId, entityOpt, asOf, tenantId)
            else List.empty[IlliquidAssetValuation].pure[ConnectionIO]
          illiquidByCcy = illiquidItems.groupMapReduce(_.currency)(_.amountMinor)(_ + _)
          illiquidStaleCount = illiquidItems.count(_.freshness == "illiquid_stale")

          cashConv <- glAssetByCcy.toList.sortBy(_._1).traverse { case (ccy, amt) =>
            convertAmountOn(tenantId, s"GL Cash & Assets ($ccy)", amt, ccy, dispCcy, asOf).map((ccy, amt, _))
          }
          invConv <- invByCcy.toList.sortBy(_._1).traverse { case (ccy, amt) =>
            convertAmountOn(tenantId, s"Market Investments ($ccy)", amt, ccy, dispCcy, asOf).map((ccy, amt, _))
          }
          illiqConv <- illiquidByCcy.toList.sortBy(_._1).traverse { case (ccy, amt) =>
            convertAmountOn(tenantId, s"Illiquid Registry Assets ($ccy)", amt, ccy, dispCcy, asOf).map((ccy, amt, _))
          }
          liabConv <- glLiabByCcy.toList.sortBy(_._1).traverse { case (ccy, amt) =>
            convertAmountOn(tenantId, s"Liabilities ($ccy)", amt, ccy, dispCcy, asOf).map((ccy, amt, _))
          }
        } yield {
          val cashMinor = cashConv.flatMap(_._3._1).sum
          val invMinor = invConv.flatMap(_._3._1).sum
          val illiqMinor = illiqConv.flatMap(_._3._1).sum
          val liabMinor = liabConv.flatMap(_._3._1).sum
          val totalAssets = cashMinor + invMinor + illiqMinor
          val netMinor = totalAssets - liabMinor

          val allCcys =
            (glAssetByCcy.keySet ++ invByCcy.keySet ++ illiquidByCcy.keySet ++ glLiabByCcy.keySet).toList.sorted
          val nativeBreakdown = allCcys.map { ccy =>
            val nativeNet =
              glAssetByCcy.getOrElse(ccy, 0L) +
                invByCcy.getOrElse(ccy, 0L) +
                illiquidByCcy.getOrElse(ccy, 0L) -
                glLiabByCcy.getOrElse(ccy, 0L)
            val legsForCcy =
              cashConv.filter(_._1 == ccy).map(_._3._1) ++
                invConv.filter(_._1 == ccy).map(_._3._1) ++
                illiqConv.filter(_._1 == ccy).map(_._3._1) ++
                liabConv.filter(_._1 == ccy).map(_._3._1.map(-_))
            val convOpt =
              if (legsForCcy.exists(_.isEmpty)) None
              else Some(legsForCcy.flatten.sum)
            NativeCurrencyTotal(ccy, nativeNet, convOpt)
          }

          val fxUsed = (cashConv ++ invConv ++ illiqConv ++ liabConv)
            .flatMap(_._3._2)
            .groupBy(_.pair)
            .values
            .map(_.head)
            .toList
            .sortBy(_.pair)

          val unconvertible = (cashConv ++ invConv ++ illiqConv ++ liabConv).flatMap(_._3._3)

          TranslatedNetWorthSummary(
            asOf = asOf,
            displayCurrency = dispCcy,
            preferenceCurrency = res.preferenceCurrency,
            fallbackApplied = res.fallbackApplied,
            cashAndOtherMinor = cashMinor,
            investmentsMinor = invMinor,
            illiquidAssetsMinor = illiqMinor,
            assetsMinor = totalAssets,
            liabilitiesMinor = liabMinor,
            netMinor = netMinor,
            convertedTotalMinor = netMinor,
            illiquidAssetCount = illiquidItems.size,
            illiquidStaleCount = illiquidStaleCount,
            staleQuoteCount = staleQuoteCount,
            illiquidItems = illiquidItems,
            nativeBreakdown = nativeBreakdown,
            fxRatesUsed = fxUsed,
            unconvertibleComponents = unconvertible
          ).asRight[String]
        }
    }

  /** Build the complete translated Statement Pack (`Balance Sheet` at closing spot + CTA, `Income Statement` at
    * transaction-date historical FX, `Trading:<CCY>` positions, `Net Worth`, and `FX Schedule`) for JSON, CSV, and PDF!
    */
  def buildStatementPack(
      ownerId: UUID,
      entityOpt: Option[UUID],
      asOf: LocalDate,
      from: LocalDate,
      to: LocalDate,
      displayCurrencyOverride: Option[String] = None,
      consolidated: Boolean = true,
      tenantId: UUID = Tenant.DefaultId
  ): ConnectionIO[Either[String, TranslatedStatementPack]] =
    resolveDisplayCurrency(tenantId, displayCurrencyOverride).flatMap {
      case Left(err) => err.asLeft[TranslatedStatementPack].pure[ConnectionIO]
      case Right(res) =>
        val dispCcy = res.displayCurrency
        for {
          allEntities <- WealthRepo.entities(ownerId, tenantId)
          rawEdges <- WealthRepo.rawOwnershipEdges(tenantId)
          entityLabel = entityOpt match {
            case Some(eid) => allEntities.find(_.id == eid).map(_.name).getOrElse(s"Entity ${eid.toString.take(8)}")
            case None =>
              if (consolidated) "Consolidated Household (Ownership-Weighted & Inter-Entity Eliminated)"
              else "All Entities (Unconsolidated Sum)"
          }
          weights =
            if (entityOpt.isEmpty && consolidated) OwnershipGraph.consolidationWeights(allEntities, rawEdges)
            else Map.empty[UUID, Double]
          weightOf = (eidOpt: Option[UUID]) =>
            if (entityOpt.isDefined || !consolidated) 1.0 else eidOpt.flatMap(weights.get).getOrElse(1.0)

          valEffectiveAsOf = if (asOf.isBefore(to)) to else asOf
          allSplits <- loadSplitHistory(ownerId, entityOpt, valEffectiveAsOf, tenantId)
          bsSplitsAll = allSplits.filter(!_.occurredOn.isAfter(asOf))

          // Separate inter-entity eliminations when consolidated
          isConsolidatedElim = entityOpt.isEmpty && consolidated
          bsEliminated = if (isConsolidatedElim) bsSplitsAll.filter(_.interEntityCounterpartyId.isDefined) else Nil
          bsActive = if (isConsolidatedElim) bsSplitsAll.filter(_.interEntityCounterpartyId.isEmpty) else bsSplitsAll

          elimAssetConv <- bsEliminated
            .filter(_.accountType == "asset")
            .traverse(r => convertAmountOn(tenantId, s"Eliminated ${r.code}", r.amountMinor, r.currency, dispCcy, asOf))
          elimLiabConv <- bsEliminated
            .filter(_.accountType == "liability")
            .traverse(r =>
              convertAmountOn(tenantId, s"Eliminated ${r.code}", -r.amountMinor, r.currency, dispCcy, asOf)
            )

          // 1. Balance Sheet Asset & Liability lines (closing spot rate on `asOf`)
          bsAccountsGrouped = bsActive.groupBy(_.accountId).toList.sortBy(_._2.head.code)
          bsMonetaryLines <- bsAccountsGrouped
            .filter { case (_, rows) => rows.head.accountType == "asset" || rows.head.accountType == "liability" }
            .traverse { case (accId, rows) =>
              val h = rows.head
              val w = weightOf(h.entityId)
              val rawSigned = rows.map(_.amountMinor).sum
              val displaySignedNative = if (h.accountType == "liability") -rawSigned else rawSigned
              val weightedNative = math.round(displaySignedNative * w)
              convertAmountOn(tenantId, s"BS ${h.code}", weightedNative, h.currency, dispCcy, asOf).map {
                case (convOpt, fxOpt, warnOpt) =>
                  (
                    StatementLineView(
                      accountId = accId,
                      code = h.code,
                      name = h.name,
                      accountType = h.accountType,
                      subkind = h.subkind,
                      entityId = h.entityId,
                      nativeCurrency = h.currency.trim.toUpperCase,
                      nativeAmountMinor = weightedNative,
                      ownershipWeight = w,
                      translatedAmountMinor = convOpt
                    ),
                    fxOpt,
                    warnOpt
                  )
              }
            }

          // 2. Balance Sheet Historical Equity & Retained P&L (translated at transaction-date historical rate!)
          bsHistSplits = bsActive.filter(r =>
            (r.accountType == "equity" && !r.subkind.contains("trading")) ||
              r.accountType == "income" ||
              r.accountType == "expense"
          )
          bsHistConverted <- bsHistSplits.traverse { r =>
            val w = weightOf(r.entityId)
            val contribNative = math.round((-r.amountMinor) * w) // credit-normal equity/retained earnings
            convertAmountOn(
              tenantId,
              s"Equity/Retained ${r.code} @ ${r.occurredOn}",
              contribNative,
              r.currency,
              dispCcy,
              r.occurredOn
            )
              .map { case (convOpt, fxOpt, warnOpt) => (r, contribNative, convOpt, fxOpt, warnOpt) }
          }

          bsEquityLines = bsHistConverted
            .filter(_._1.accountType == "equity")
            .groupBy(_._1.accountId)
            .toList
            .sortBy(_._2.head._1.code)
            .map { case (accId, items) =>
              val h = items.head._1
              val w = weightOf(h.entityId)
              val natSum = items.map(_._2).sum
              val convOpt = if (items.exists(_._3.isEmpty)) None else Some(items.flatMap(_._3).sum)
              StatementLineView(
                accId,
                h.code,
                h.name,
                "equity",
                h.subkind,
                h.entityId,
                h.currency.toUpperCase,
                natSum,
                w,
                convOpt
              )
            }

          // 3. Income Statement over [from, to] at transaction-date historical FX rates!
          isSplitsAll = allSplits.filter(r =>
            (r.accountType == "income" || r.accountType == "expense") &&
              !r.occurredOn.isBefore(from) &&
              !r.occurredOn.isAfter(to)
          )
          isEliminated = if (isConsolidatedElim) isSplitsAll.filter(_.interEntityCounterpartyId.isDefined) else Nil
          isActive = if (isConsolidatedElim) isSplitsAll.filter(_.interEntityCounterpartyId.isEmpty) else isSplitsAll

          elimIncConv <- isEliminated
            .filter(_.accountType == "income")
            .traverse(r =>
              convertAmountOn(tenantId, s"Eliminated ${r.code}", -r.amountMinor, r.currency, dispCcy, r.occurredOn)
            )
          elimExpConv <- isEliminated
            .filter(_.accountType == "expense")
            .traverse(r =>
              convertAmountOn(tenantId, s"Eliminated ${r.code}", r.amountMinor, r.currency, dispCcy, r.occurredOn)
            )

          isSplitConverted <- isActive.traverse { r =>
            val w = weightOf(r.entityId)
            val naturalMinor =
              if (r.accountType == "income") math.round((-r.amountMinor) * w)
              else math.round(r.amountMinor * w)
            convertAmountOn(
              tenantId,
              s"IS ${r.code} @ ${r.occurredOn}",
              naturalMinor,
              r.currency,
              dispCcy,
              r.occurredOn
            )
              .map { case (convOpt, fxOpt, warnOpt) => (r, naturalMinor, convOpt, fxOpt, warnOpt) }
          }

          isLines = isSplitConverted
            .groupBy(_._1.accountId)
            .toList
            .sortBy(_._2.head._1.code)
            .map { case (accId, items) =>
              val h = items.head._1
              val w = weightOf(h.entityId)
              val natSum = items.map(_._2).sum
              val convOpt = if (items.exists(_._3.isEmpty)) None else Some(items.flatMap(_._3).sum)
              StatementLineView(
                accId,
                h.code,
                h.name,
                h.accountType,
                h.subkind,
                h.entityId,
                h.currency.toUpperCase,
                natSum,
                w,
                convOpt
              )
            }

          // 4. Multi-Currency Trading:<CCY> accounts summary (#32 & #37)
          tradingGrouped = bsActive
            .filter(_.subkind.contains("trading"))
            .groupBy(_.accountId)
            .toList
            .sortBy(_._2.head.code)
          tradingViews <- tradingGrouped.traverse { case (_, rows) =>
            val h = rows.head
            val natBal = rows.map(_.amountMinor).sum
            convertAmountOn(tenantId, s"Trading ${h.code}", natBal, h.currency, dispCcy, asOf).map {
              case (convOpt, fxOpt, warnOpt) =>
                (
                  TradingPositionView(
                    accountCode = h.code,
                    currency = h.currency.trim.toUpperCase,
                    nativeBalanceMinor = natBal,
                    closingSpotTranslatedMinor = convOpt
                  ),
                  fxOpt,
                  warnOpt
                )
            }
          }

          nwEither <- translatedNetWorth(
            ownerId = ownerId,
            entityOpt = entityOpt,
            asOf = asOf,
            displayCurrencyOverride = Some(dispCcy),
            consolidated = consolidated,
            includeIlliquid = true,
            tenantId = tenantId
          )
        } yield nwEither.map { nw =>
          val bsLineViews = bsMonetaryLines.map(_._1) ++ bsEquityLines
          val bsAssets = bsMonetaryLines.map(_._1).filter(_.accountType == "asset").flatMap(_.translatedAmountMinor).sum
          val bsLiabs =
            bsMonetaryLines.map(_._1).filter(_.accountType == "liability").flatMap(_.translatedAmountMinor).sum
          val hasMissingBsFx =
            bsMonetaryLines.exists(_._1.translatedAmountMinor.isEmpty) || bsHistConverted.exists(_._3.isEmpty)
          val histEqTotal = bsHistConverted.flatMap(_._3).sum

          // CTA Reserve bridges closing-spot Assets/Liabilities vs historical-rate Equity/Retained flows & Trading splits
          val ctaReserve = if (hasMissingBsFx) 0L else bsAssets - bsLiabs - histEqTotal
          val totalEquity = histEqTotal + ctaReserve
          val bsBalances = !hasMissingBsFx && (bsAssets == bsLiabs + totalEquity)

          val bsNativeByCcy = bsActive
            .groupMapReduce(_.currency.trim.toUpperCase)(r =>
              if (r.accountType == "asset") math.round(r.amountMinor * weightOf(r.entityId))
              else if (r.accountType == "liability") -math.round((-r.amountMinor) * weightOf(r.entityId))
              else 0L
            )(_ + _)
            .toList
            .sortBy(_._1)
            .map { case (ccy, natNet) => NativeCurrencyTotal(ccy, natNet, None) }

          val bsView = TranslatedBalanceSheetView(
            asOf = asOf,
            displayCurrency = dispCcy,
            assetsMinor = bsAssets,
            liabilitiesMinor = bsLiabs,
            historicalEquityMinor = histEqTotal,
            ctaTranslationReserveMinor = ctaReserve,
            equityMinor = totalEquity,
            eliminatedAssetsMinor = elimAssetConv.flatMap(_._1).sum,
            eliminatedLiabilitiesMinor = elimLiabConv.flatMap(_._1).sum,
            balances = bsBalances,
            lines = bsLineViews,
            nativeBreakdown = bsNativeByCcy
          )

          val isIncome = isLines.filter(_.accountType == "income").flatMap(_.translatedAmountMinor).sum
          val isExpense = isLines.filter(_.accountType == "expense").flatMap(_.translatedAmountMinor).sum
          val isNativeByCcy = isSplitConverted
            .groupMapReduce(_._1.currency.trim.toUpperCase) { case (r, nat, _, _, _) =>
              if (r.accountType == "income") nat else -nat
            }(_ + _)
            .toList
            .sortBy(_._1)
            .map { case (ccy, natNet) => NativeCurrencyTotal(ccy, natNet, None) }

          val isView = TranslatedIncomeStatementView(
            from = from,
            to = to,
            displayCurrency = dispCcy,
            incomeMinor = isIncome,
            expenseMinor = isExpense,
            netMinor = isIncome - isExpense,
            eliminatedIncomeMinor = elimIncConv.flatMap(_._1).sum,
            eliminatedExpenseMinor = elimExpConv.flatMap(_._1).sum,
            lines = isLines,
            tradingPositions = tradingViews.map(_._1),
            nativeBreakdown = isNativeByCcy
          )

          val allFx = (
            bsMonetaryLines.flatMap(_._2) ++
              bsHistConverted.flatMap(_._4) ++
              isSplitConverted.flatMap(_._4) ++
              tradingViews.flatMap(_._2) ++
              nw.fxRatesUsed
          ).groupBy(f => (f.pair, f.effectiveDate))
            .values
            .map(_.head)
            .toList
            .sortBy(f => (f.pair, f.effectiveDate.toEpochDay))

          val allUnconv = (
            bsMonetaryLines.flatMap(_._3) ++
              bsHistConverted.flatMap(_._5) ++
              isSplitConverted.flatMap(_._5) ++
              tradingViews.flatMap(_._3) ++
              nw.unconvertibleComponents
          ).distinctBy(u => (u.component, u.currency, u.status))

          TranslatedStatementPack(
            entityId = entityOpt,
            entityLabel = entityLabel,
            consolidated = consolidated,
            asOf = asOf,
            from = from,
            to = to,
            displayCurrency = dispCcy,
            preferenceCurrency = res.preferenceCurrency,
            fallbackApplied = res.fallbackApplied,
            convertedTotalMinor = nw.convertedTotalMinor,
            balanceSheet = bsView,
            incomeStatement = isView,
            netWorth = nw,
            nativeBreakdown = nw.nativeBreakdown,
            fxRatesUsed = allFx,
            unconvertibleComponents = allUnconv
          )
        }
    }
}
