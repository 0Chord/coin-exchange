package com.exchange.core.trading.funding

import com.exchange.core.common.Amount
import com.exchange.core.common.Quantity
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.funding.dispatch.FundsCancellationSnapshot
import com.exchange.core.trading.funding.state.BoundedLiveOrder
import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.funding.state.FundsResultData
import com.exchange.core.trading.funding.state.FundsResultReceipt
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.funding.state.requireFundsOriginal
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.TradingOrderKey
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.settlement.BalanceChange
import com.exchange.core.trading.settlement.OrderSettlementCandidate
import com.exchange.core.trading.settlement.ReservationChange
import java.time.Instant

internal class FundsOrderRelease(
    private val session: FundingSession,
) {
    fun apply(
        result: MatchingResultEnvelope,
        appliedAt: Instant,
        atLogPosition: Long,
        context: TradingMarketContext,
    ): FundsResultReply {
        val archiveFacts = session.archiveFacts
        val current = session.runningBounded()
        val currentResults = checkNotNull(session.results)
        val key = TradingOrderKey(result.input.order.marketId, result.input.order.orderId)
        val automaticExpiration = result.outcome == MatchingOutcome.EXPIRED
        val obligation = session.cancellations[key]
        if (!automaticExpiration && obligation == null) return FundsResultReply(FundsResultStatus.INVALID_RESULT)
        val live = current.liveByOrder[key]
        var released: OrderReservation? = null
        var nextBalance: Balance? = null
        var releaseTransaction: LedgerTransaction? = null
        val settlementFact =
            if (session.querySettlements != null || archiveFacts != null) {
                SettlementFact(result.stream, result.resultSequence, emptyList())
            } else {
                null
            }
        try {
            currentResults.requireResult(result)
            require(result.engineSequenceBefore == currentResults.engine(key.marketId))
            if (!automaticExpiration) require(obligation?.input == result.input) { "cancellation input differs from recorded obligation" }
            settlementFact?.let {
                if (session.querySettlements?.canRecord(key.marketId, it.canonicalBytes) == false) {
                    return FundsResultReply(FundsResultStatus.RETRYABLE_CAPACITY)
                }
            }
            when (result.outcome) {
                MatchingOutcome.CANCELLED, MatchingOutcome.EXPIRED -> {
                    require(live != null && obligation?.terminalStatus == null && live.phase == LiveOrderPhase.RESTING)
                    requireReleaseEffect(result, live)
                    val previous = live.reservation
                    val balance = requireNotNull(current.balances[TradingBalanceKey(previous.userId, previous.assetId)])
                    released = previous.release()
                    nextBalance = balance.release(previous.remainingAmount)
                    releaseTransaction = fundsResultReleaseTransaction(result, previous, appliedAt)
                    val settlement =
                        OrderSettlementCandidate(
                            live.order,
                            context.market,
                            emptyList(),
                            listOf(BalanceChange(balance, nextBalance)),
                            listOf(ReservationChange(previous, released)),
                        )
                    current.settlementChecks.validateSettlementCurrent(settlement)
                    current.settlementChecks.validateResultConservation(settlement, context.market.quoteAssetId, null)
                }

                MatchingOutcome.CANCEL_REJECTED -> {
                    requireRejectedCancellation(result, live, obligation, currentResults)
                }

                else -> {
                    return FundsResultReply(FundsResultStatus.INVALID_RESULT)
                }
            }
        } catch (_: IllegalArgumentException) {
            return FundsResultReply(FundsResultStatus.INVALID_RESULT)
        } catch (_: IllegalStateException) {
            return FundsResultReply(FundsResultStatus.INVALID_RESULT)
        } catch (_: ArithmeticException) {
            return FundsResultReply(FundsResultStatus.INVALID_RESULT)
        }
        val ledgerBatch =
            session.ledger?.let { journal ->
                releaseTransaction?.let { release ->
                    journal.prepare(atLogPosition, listOf(release)) ?: return FundsResultReply(FundsResultStatus.RETRYABLE_CAPACITY)
                }
            }
        val receipt = FundsResultReceipt(result, appliedAt)
        session.boundedMutation {
            if (released != null) {
                val order = checkNotNull(live)
                current.balances[TradingBalanceKey(released.userId, released.assetId)] = checkNotNull(nextBalance)
                order.reservation = released
                current.removeActive(order, current.markets.getValue(key.marketId))
                checkNotNull(session.dispatch).finish(order.order.marketId, order.activeDispatchBytes)
                session.finishApproval(order.admissionSequence)
            }
            if (obligation != null) {
                if (automaticExpiration) {
                    session.cancellations.retainTerminal(key, checkNotNull(released), result)
                } else {
                    session.cancellations.finish(key, obligation)
                }
            }
            currentResults.record(receipt)
            settlementFact?.let { session.querySettlements?.record(it) }
            ledgerBatch?.let { checkNotNull(session.ledger).record(it) }
            if (!automaticExpiration) checkNotNull(session.dispatch).acknowledgeSettled(key.marketId, result.input.dispatchSequence)
        }
        if (archiveFacts != null) {
            archiveFacts.settlement(checkNotNull(settlementFact), atLogPosition, listOfNotNull(releaseTransaction))
            archiveFacts.appliedResult(result)
        }
        return appliedFundsResult
    }

    private fun requireReleaseEffect(
        result: MatchingResultEnvelope,
        live: BoundedLiveOrder,
    ) {
        val automaticExpiration = result.outcome == MatchingOutcome.EXPIRED
        val effect = result.effects.single()
        require(effect.origin == session.approvalInputs[live.admissionSequence])
        requireFundsOriginal(effect.origin, live.snapshot())
        require(effect.beforeQuantity == live.reservation.remainingQuantity)
        val expectedDisposition =
            if (automaticExpiration) MatchingOrderDisposition.EXPIRED else MatchingOrderDisposition.CANCELLED
        require(effect.afterQuantity == Quantity.ZERO && effect.disposition == expectedDisposition)
        require(live.reservation.status == OrderReservationStatus.ACTIVE)
    }

    private fun requireRejectedCancellation(
        result: MatchingResultEnvelope,
        live: BoundedLiveOrder?,
        obligation: FundsCancellationSnapshot?,
        currentResults: FundsResultData,
    ) {
        require(live == null && obligation != null && obligation.terminalReservation != null)
        require(obligation.terminalReservation.remainingAmount == Amount.ZERO)
        require(obligation.terminalReservation.remainingFeeReserveAmount == Amount.ZERO)
        require(checkNotNull(obligation.terminalResultSequence) <= currentResults.through(result.input.order.marketId))
        require(checkNotNull(obligation.terminalEngineSequence) <= result.engineSequenceBefore)
        require(result.effects.isEmpty())
    }
}
