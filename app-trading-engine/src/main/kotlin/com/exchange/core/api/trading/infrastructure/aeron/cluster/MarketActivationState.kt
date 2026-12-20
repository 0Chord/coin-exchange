package com.exchange.core.api.trading.infrastructure.aeron.cluster

import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.trading.funding.recovery.FundsRoleRecoveryState
import com.exchange.core.trading.funding.state.FundsResultRecoveryState
import com.exchange.core.trading.funding.state.FundsResultStreamRecovery
import com.exchange.core.trading.history.checkpoint.BoundedFundingRecoveryState
import com.exchange.core.trading.history.checkpoint.TradingMarketProgressSnapshot
import com.exchange.core.trading.policy.PolicySnapshot
import com.exchange.core.trading.protocol.MatchingRoleRecoveryState
import com.exchange.core.trading.protocol.MatchingStreamRecovery
import com.exchange.core.trading.protocol.dispatch.FundsDispatchSnapshot
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStreamSnapshot
import com.exchange.core.trading.protocol.result.MatchingResultStream

/** 확정 전이에는 새 마켓의 빈 상태만 추가한다. 모든 기존 상태는 일반 복구 검사를 다시 거친다. */
internal class MarketActivationState(
    private val next: SplitTradingConfiguration,
) {
    fun expandFunds(
        current: FundsRoleRecoveryState,
        policy: PolicySnapshot? = current.financial.policySnapshot,
    ): FundsRoleRecoveryState {
        require(current.configuration == checkNotNull(next.previousConfiguration).dispatchConfiguration)
        val nextDispatch = next.dispatchConfiguration
        val before = current.financial
        val marketProgress = before.markets.associateBy { it.marketId }
        val deliveryProgress = current.dispatch.streams.associateBy { it.stream.marketId }
        val result = checkNotNull(current.results)
        val resultProgress = result.streams.associateBy { it.stream.marketId }

        val expandedFinancial =
            BoundedFundingRecoveryState(
                manifest = nextDispatch.manifest,
                lifecycle = before.lifecycle,
                balances = before.balances,
                feeRevenueByAsset = before.feeRevenueByAsset,
                usedBalances = before.usedBalances,
                preparations = before.preparations,
                accounts = before.accounts,
                liveOrders = before.liveOrders,
                markets =
                    nextDispatch.assignments.map { assignment ->
                        marketProgress[assignment.marketId] ?: TradingMarketProgressSnapshot(assignment.marketId, 0L, 0L, emptyList())
                    },
                inbox = before.inbox,
                lastAdmissionSequence = before.lastAdmissionSequence,
                lastPreparationSequence = before.lastPreparationSequence,
                preparationCanonicalBytes = before.preparationCanonicalBytes,
                incident = before.incident,
                policySnapshot = policy,
            )
        val expandedDispatch =
            FundsDispatchSnapshot(
                streams =
                    nextDispatch.assignments.map { assignment ->
                        deliveryProgress[assignment.marketId]
                            ?: FundsDispatchStreamSnapshot(nextDispatch.stream(assignment.marketId), 0L, 0L, emptyList(), 0L, 0, 0L)
                    },
                dispatchEntries = current.dispatch.dispatchEntries,
                dispatchBytes = current.dispatch.dispatchBytes,
                activeOrders = current.dispatch.activeOrders,
                activeBytes = current.dispatch.activeBytes,
            )
        val expandedResults =
            FundsResultRecoveryState(
                limits = result.limits,
                streams =
                    nextDispatch.assignments.map { assignment ->
                        resultProgress[assignment.marketId]?.let { return@map it }
                        val source = nextDispatch.stream(assignment.marketId)
                        val stream =
                            MatchingResultStream(
                                source.matchingLineage,
                                source.fundsLineage,
                                source.marketId,
                                source.ownershipEpoch,
                                source.configurationVersion,
                            )
                        FundsResultStreamRecovery(stream, 0L, 0L, 0L, 0L, 0, 0L)
                    },
                receipts = result.receipts,
                receiptBytes = result.receiptBytes,
            )
        return FundsRoleRecoveryState(
            configuration = nextDispatch,
            financial = expandedFinancial,
            dispatch = expandedDispatch,
            assetTotals = current.assetTotals,
            results = expandedResults,
            approvalInputs = current.approvalInputs,
            cancellations = current.cancellations,
            lastCancellationSequence = current.lastCancellationSequence,
            queryAdmissions = current.queryAdmissions,
            querySettlements = current.querySettlements,
            ledger = current.ledger,
        )
    }

    fun expandMatching(current: MatchingRoleRecoveryState): MatchingRoleRecoveryState {
        require(current.configuration == checkNotNull(next.previousConfiguration).matchingConfiguration)
        val configured = next.matchingConfiguration
        val previousStreams = current.streams.associateBy { it.stream.marketId }
        return MatchingRoleRecoveryState(
            configuration = configured,
            lifecycle = current.lifecycle,
            matching = current.matching,
            active = current.active,
            streams =
                configured.markets.map { context ->
                    val marketId = context.market.marketId
                    previousStreams[marketId]
                        ?: MatchingStreamRecovery(configured.stream(marketId), 0L, 0L, 0L, 0L, 0L, emptyList(), 0L, 0, 0L)
                },
            resultEntries = current.resultEntries,
            resultBytes = current.resultBytes,
            activeOrders = current.activeOrders,
            activeBytes = current.activeBytes,
            queryResults = current.queryResults,
            lastMatchingTimeEpochMillis = current.lastMatchingTimeEpochMillis,
        )
    }
}
