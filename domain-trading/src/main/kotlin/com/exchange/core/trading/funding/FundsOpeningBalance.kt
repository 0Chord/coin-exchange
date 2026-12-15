package com.exchange.core.trading.funding

import com.exchange.core.common.Amount
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.opening.OpeningBalanceRequestConflictException
import com.exchange.core.ledger.opening.OpeningBalanceResult
import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.TradingCapacityException
import com.exchange.core.trading.request.TradingFundingInputException
import com.exchange.core.trading.request.TradingFundingRejection
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.tradingTextBytes
import java.time.Instant

internal class FundsOpeningBalance(
    private val session: FundingSession,
) {
    fun prepare(
        opening: OpeningBalance,
        at: Instant,
        atLogPosition: Long,
    ): OpeningBalanceResult {
        val current = session.runningBounded()
        current.preparations[opening.preparationId]?.let {
            if (it.opening != opening) {
                throw OpeningBalanceRequestConflictException(
                    "same preparation ID has different funding content",
                )
            }
            return it.copy(alreadyPrepared = true)
        }
        val limits = current.manifest.limits
        if (opening.assetId !in current.assets) throw TradingFundingInputException(TradingFundingRejection.UNKNOWN_ASSET)
        if (tradingTextBytes(opening.userId.value) > limits.maxIdentifierBytes ||
            tradingTextBytes(opening.preparationId) > limits.maxIdentifierBytes
        ) {
            throw TradingFundingInputException(TradingFundingRejection.INVALID_IDENTIFIER)
        }
        val key = TradingBalanceKey(opening.userId, opening.assetId)
        val existing = current.balances[key]
        val old = existing ?: Balance(opening.userId, opening.assetId, Amount.ZERO, Amount.ZERO)
        opening.requireUnused(old, existing != null)
        val bytes = current.preparationBytes(opening)
        if (current.preparations.size >= limits.maxPreparations || bytes > limits.maxPreparationBytes - current.preparationBytes ||
            current.balances.size >= limits.maxBalanceKeys ||
            (opening.userId !in current.accounts && current.accounts.size >= limits.maxAccounts)
        ) {
            throw TradingCapacityException("development funding capacity exceeded")
        }
        val sequence = Math.addExact(current.lastPreparationSequence, 1L)
        val ledgerId = TradingIdentifiers.opening(current.manifest.lineage, sequence)
        val nextTotal =
            if (session.dispatch != null) {
                val previous = session.assetTotals[opening.assetId] ?: 0L
                if (opening.amount.value > Long.MAX_VALUE - previous) {
                    throw TradingFundingInputException(TradingFundingRejection.ASSET_TOTAL_LIMIT)
                }
                previous + opening.amount.value
            } else {
                null
            }
        val next = old.credit(opening.amount)
        val transaction = opening.transaction(ledgerId, at)
        val ledgerBatch =
            session.ledger?.let { journal ->
                journal.prepare(atLogPosition, listOf(transaction), leaveRoomForResult = true)
                    ?: throw TradingCapacityException("자금 원장 보존 공간이 부족합니다")
            }
        val result = OpeningBalanceResult(opening, ledgerId, at, alreadyPrepared = false)
        session.boundedMutation {
            current.accounts.add(opening.userId)
            current.balances[key] = next
            current.preparations[opening.preparationId] = result
            current.preparationBytes = Math.addExact(current.preparationBytes, bytes)
            current.lastPreparationSequence = sequence
            nextTotal?.let { session.recordAssetTotal(opening.assetId, it) }
            ledgerBatch?.let { checkNotNull(session.ledger).record(it) }
        }
        session.archiveFacts?.ledger(atLogPosition, listOf(transaction))
        return result
    }
}
