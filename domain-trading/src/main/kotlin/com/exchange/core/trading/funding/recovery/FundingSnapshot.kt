package com.exchange.core.trading.funding.recovery

import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.history.BoundedMarketExecutionProgress
import com.exchange.core.trading.history.BoundedTradingProgress
import com.exchange.core.trading.history.checkpoint.BoundedFundingRecoveryState
import com.exchange.core.trading.history.checkpoint.TradingMarketProgressSnapshot
import com.exchange.core.trading.request.execution.TradingLifecycle

internal class FundingSnapshot(
    private val session: FundingSession,
) {
    fun recoveryState(): BoundedFundingRecoveryState {
        check(!session.isBlocked) { "cannot snapshot a failed or legacy owner" }
        val current = checkNotNull(session.bounded) { "trading is not initialized" }
        return BoundedFundingRecoveryState(
            current.manifest,
            current.lifecycle,
            current.balances.values.sortedWith(compareBy({ it.userId.value }, { it.assetId.value })),
            current.feeRevenue.toSortedMap(compareBy { it.value }),
            current.balances.keys.sortedWith(compareBy({ it.userId.value }, { it.assetId.value })),
            current.preparations.values.toList(),
            current.accounts.sortedBy { it.value },
            current.liveBySequence.values
                .sortedBy { it.admissionSequence }
                .map { it.snapshot() },
            current.markets.entries.sortedBy { it.key.value }.map { (market, progress) ->
                TradingMarketProgressSnapshot(
                    market,
                    progress.lastAssigned,
                    progress.executedThrough,
                    progress.pending.map { it.admissionSequence },
                )
            },
            current.inbox.snapshot(),
            current.lastAdmissionSequence,
            current.lastPreparationSequence,
            current.preparationBytes,
            current.incident,
            current.policies?.snapshot(),
        )
    }

    fun progress(): BoundedTradingProgress {
        check(!session.isBlocked)
        val current = session.bounded ?: return BoundedTradingProgress(TradingLifecycle.UNINITIALIZED, 0L, emptyList())
        return BoundedTradingProgress(
            current.lifecycle,
            current.lastAdmissionSequence,
            current.markets.entries.map { (market, state) ->
                BoundedMarketExecutionProgress(
                    marketId = market,
                    lastAssigned = state.lastAssigned,
                    executedThrough = state.executedThrough,
                    dispatchIssued = session.dispatch?.issued(market),
                    settledResultThrough = session.results?.through(market),
                    settledDispatchThrough = session.results?.dispatchedThrough(market),
                )
            },
        )
    }

    fun fundsRecoveryState(): FundsRoleRecoveryState {
        val configuration = checkNotNull(session.dispatchConfiguration) { "funds recovery requires a funds role" }
        val financial = recoveryState()
        return FundsRoleRecoveryState(
            configuration,
            financial,
            checkNotNull(session.dispatch).snapshot(),
            session.assetTotals,
            checkNotNull(session.results).snapshot(),
            if (configuration.inputContractVersion == 2) {
                session.approvalInputs.values.toList()
            } else {
                emptyList()
            },
            session.cancellations.snapshot(),
            session.cancellations.lastSequence,
            session.queryAdmissions?.snapshot(),
            session.querySettlements
                ?.let { retained ->
                    configuration.assignments.associate { it.marketId to retained.snapshot(it.marketId) }
                }.orEmpty(),
            session.ledger?.snapshot(),
        )
    }

    fun recoveryAccounts(
        offset: Int,
        maxRows: Int,
    ): FundsRecoveryAccounts? {
        require(offset >= 0 && maxRows > 0)
        val current = session.runningBounded()
        val orderCount = current.liveBySequence.size
        val totalRows = orderCount.toLong() + current.balances.size
        if (offset > totalRows || totalRows > Int.MAX_VALUE) return null
        val reservations =
            if (offset < orderCount) {
                current.liveBySequence.values
                    .asSequence()
                    .drop(offset)
                    .take(maxRows)
                    .map { it.reservation }
                    .toList()
            } else {
                emptyList()
            }
        val balanceOffset = (offset - orderCount).coerceAtLeast(0)
        val balances =
            current.balances.values
                .asSequence()
                .drop(balanceOffset)
                .take(maxRows - reservations.size)
                .toList()
        val endOffset = offset + reservations.size + balances.size
        return FundsRecoveryAccounts(balances, reservations, endOffset.takeIf { it < totalRows })
    }
}
