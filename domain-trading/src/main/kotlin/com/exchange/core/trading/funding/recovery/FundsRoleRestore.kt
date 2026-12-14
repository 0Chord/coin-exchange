package com.exchange.core.trading.funding.recovery

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.ledger.account.LedgerAccounts
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.trading.funding.dispatch.FundsDispatchData
import com.exchange.core.trading.funding.ledger.FundsLedger
import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.funding.state.FundsResultData
import com.exchange.core.trading.funding.state.requireFundsOriginal
import com.exchange.core.trading.history.query.QueryFactRetention
import com.exchange.core.trading.protocol.MatchingInputValidation
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.settlement.OrderSettlementCalculator
import java.math.BigInteger

/** 모든 후보를 검사한 뒤 금융과 전달 상태를 함께 게시한다. 실패한 소유자는 재사용하지 않는다. */
internal fun FundingSession.restoreFundsRecoveryState(
    saved: FundsRoleRecoveryState,
    settlementCalculator: OrderSettlementCalculator,
) {
    check(!isBlocked && bounded == null) { "funds restore requires an empty owner" }
    boundedMutation {
        val configuration = checkNotNull(dispatchConfiguration) { "funds recovery requires a funds role" }
        require(saved.configuration == configuration) { "funds recovery configuration differs" }
        val financial = saved.financial
        val candidate = FundingSession(admissionCalculator, expectedManifest)
        candidate.restoreRecoveryState(
            financial,
            settlementCalculator,
            restoreActiveDispatchBytes = true,
            allowImmediateLimit = configuration.inputContractVersion == 2,
        )
        if (saved.results == null) {
            // 결과 상태가 없는 과거 v1은 최초 PENDING 형식만 허용한다.
            require(financial.markets.all { it.executedThrough == 0L }) { "legacy funds snapshot has settled progress" }
            require(financial.liveOrders.all { it.phase == LiveOrderPhase.PENDING }) { "legacy funds snapshot has settled orders" }
        }
        val reconstructed = validateAssetTotals(saved)
        val restoredDispatch = FundsDispatchData(configuration, directDispatchReads)
        restoredDispatch.restore(saved.dispatch, financial.liveOrders, financial.markets, saved.approvalInputs, saved.cancellations)
        val restoredResults = FundsResultData(configuration, resultLimits)
        saved.results?.let { restoredResults.restore(it, financial, saved.dispatch) }
        if (configuration.inputContractVersion == 2) {
            CancellationRecovery(configuration, saved, restoredResults).validate()
        } else {
            require(saved.approvalInputs.isEmpty() && saved.cancellations.isEmpty() && saved.lastCancellationSequence == 0L)
        }
        val restoredQuery = restoreQueryAdmissions(saved)
        val restoredSettlements = restoreQuerySettlements(saved, restoredResults)
        val savedLedger = saved.ledger
        require(persistRecoveryLedger || savedLedger == null) { "자금 원장 복구 설정이 다릅니다" }
        val restoredLedger =
            if (persistRecoveryLedger) {
                val restored = FundsLedger(financial.manifest.lineage, completeFromGenesis = savedLedger?.completeFromGenesis == true)
                if (savedLedger != null) restored.restore(savedLedger)
                restored
            } else {
                null
            }
        restorePendingOrders(reconstructed, saved.approvalInputs, saved.cancellations, saved.lastCancellationSequence)
        installRestoredState(
            checkNotNull(candidate.bounded),
            restoredDispatch,
            restoredResults,
            restoredQuery,
            restoredSettlements,
            restoredLedger,
        )
    }
}

private fun validateAssetTotals(saved: FundsRoleRecoveryState): Map<AssetId, Long> {
    val financial = saved.financial
    val totals = linkedMapOf<AssetId, BigInteger>()
    for (balance in financial.balances) {
        val amount =
            BigInteger
                .valueOf(balance.available.value)
                .add(BigInteger.valueOf(balance.hold.value))
        totals[balance.assetId] = (totals[balance.assetId] ?: BigInteger.ZERO).add(amount)
    }
    for ((asset, fee) in financial.feeRevenueByAsset) {
        totals[asset] = (totals[asset] ?: BigInteger.ZERO).add(fee)
    }
    val preparedAssets = financial.preparations.mapTo(hashSetOf()) { it.opening.assetId }
    val reconstructed = linkedMapOf<AssetId, Long>()
    for ((asset, total) in totals) {
        require(total.signum() >= 0 && total <= BigInteger.valueOf(Long.MAX_VALUE)) { "asset total limit exceeded" }
        // 준비가 없던 0 잔고 행은 총량 기록을 새로 만들지 않는다.
        if (asset in preparedAssets) reconstructed[asset] = total.longValueExact()
    }
    require(saved.assetTotals == reconstructed) { "funds asset total counters differ" }
    return reconstructed
}

private fun FundingSession.restoreQueryAdmissions(saved: FundsRoleRecoveryState): QueryFactRetention<FundsOrderDispatch>? {
    val financial = saved.financial
    val configuration = saved.configuration
    val restoredQuery = newQueryAdmissions()
    require((restoredQuery == null) == (saved.queryAdmissions == null)) { "funds query recovery capability differs" }
    saved.queryAdmissions?.let { retained ->
        require(retained.issued == financial.lastAdmissionSequence) { "query admission frontier differs" }
        val dispatchStreams = saved.dispatch.streams.associateBy { it.stream.marketId }
        val financialMarkets = financial.markets.associateBy { it.marketId }
        val financialLive = financial.liveOrders.associateBy { it.admissionSequence }
        val approvals = saved.approvalInputs.associateBy { it.admissionSequence }
        val retainedCounts = retained.entries.groupingBy { it.order.marketId }.eachCount()
        val marketAdmissions =
            financialMarkets
                .mapValues { (marketId, progress) ->
                    Math.subtractExact(progress.lastAssigned, retainedCounts[marketId]?.toLong() ?: 0L).also { require(it >= 0) }
                }.toMutableMap()
        val marketDispatches = mutableMapOf<MarketId, Long>()
        checkNotNull(restoredQuery).restore(null, retained) { fact ->
            require(!fact.isCancellation) { "query admission cannot be a cancellation" }
            val context = configuration.context(fact.order.marketId)
            MatchingInputValidation.requireValid(
                configuration.manifest,
                context,
                configuration.stream(fact.order.marketId),
                fact,
                configuration.inputContractVersion,
            )
            financialLive[fact.admissionSequence]?.let { requireFundsOriginal(fact, it) }
            require(fact.dispatchSequence <= dispatchStreams.getValue(fact.order.marketId).issued)
            val previousAdmission = marketAdmissions.getValue(fact.order.marketId)
            require(fact.marketAdmissionSequence == Math.addExact(previousAdmission, 1L)) {
                "query admission market suffix differs"
            }
            require(fact.dispatchSequence > (marketDispatches[fact.order.marketId] ?: 0L)) {
                "query admission dispatch order differs"
            }
            marketAdmissions[fact.order.marketId] = fact.marketAdmissionSequence
            marketDispatches[fact.order.marketId] = fact.dispatchSequence
            approvals[fact.admissionSequence]?.let { require(it == fact) }
            val outstanding = dispatchStreams.getValue(fact.order.marketId).outstanding
            val index = outstanding.binarySearchBy(fact.dispatchSequence) { it.dispatchSequence }
            if (index >= 0) require(outstanding[index] == fact)
        }
    }
    return restoredQuery
}

private fun FundingSession.restoreQuerySettlements(
    saved: FundsRoleRecoveryState,
    restoredResults: FundsResultData,
): QueryFactRetention<SettlementFact>? {
    val retained = newQuerySettlements()
    if (retained == null) {
        require(saved.querySettlements.isEmpty()) { "settlement query recovery capability differs" }
        return null
    }
    val configuration = saved.configuration
    require(saved.querySettlements.keys == configuration.settlementRetention?.marketLimits?.keys) {
        "settlement query recovery stream coverage differs"
    }
    val receipts = requireNotNull(saved.results).receipts.associateBy { it.result.stream.marketId to it.result.resultSequence }
    for ((marketId, savedStream) in saved.querySettlements) {
        val stream = restoredResults.stream(marketId)
        val context = configuration.context(marketId)
        val quoteAsset = context.market.quoteAssetId
        val feeAccount = LedgerAccounts.feeRevenue(quoteAsset)
        val engineThrough = restoredResults.engine(marketId)
        require(savedStream.issued == restoredResults.through(marketId)) { "settlement query frontier differs" }
        var previousEngine = 0L
        retained.restore(marketId, savedStream) { fact ->
            require(fact.stream == stream)
            val receipt = receipts[marketId to fact.resultSequence]
            if (receipt != null) {
                require(fact.fills.map { it.trade } == receipt.result.events.filterIsInstance<TradeExecuted>())
            }
            for (fill in fact.fills) {
                val engineSequence = fill.trade.engineSequence
                require(engineSequence > previousEngine && engineSequence <= engineThrough)
                previousEngine = engineSequence
                val transaction = fill.transaction
                require(
                    transaction.ledgerTransactionId ==
                        TradingIdentifiers.settlement(stream.fundsLineage, context.ordinal, engineSequence),
                )
                require(receipt == null || transaction.occurredAt == receipt.appliedAt)
                val fees = listOf(fill.makerFee, fill.takerFee).filter { !it.isZero() }
                val feePostings = transaction.postings.filter { it.accountId == feeAccount }
                require(feePostings.map { it.amount } == fees)
                require(feePostings.all { it.assetId == quoteAsset && it.side == LedgerPostingSide.CREDIT })
            }
        }
    }
    return retained
}
