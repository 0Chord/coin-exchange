package com.exchange.core.trading.funding

import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.Side
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.funding.state.BoundedLiveOrder
import com.exchange.core.trading.funding.state.BoundedTradingData
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.TradingOrderKey
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.settlement.BalanceChange
import com.exchange.core.trading.settlement.OrderSettlementCalculator
import com.exchange.core.trading.settlement.OrderSettlementCandidate
import com.exchange.core.trading.settlement.ProvedSingleFillLedger
import com.exchange.core.trading.settlement.ReservationChange
import com.exchange.core.trading.settlement.SettlementExecution
import com.exchange.core.trading.settlement.SingleFillProofRecorder
import com.exchange.core.trading.settlement.settlementExecution
import java.time.Instant

/** 한 결과의 정산 후보를 만든다. 검사가 끝나기 전까지 잔고와 예약을 변경하지 않는다. */
internal class FundsFillCalculation(
    private val current: BoundedTradingData,
    private val result: MatchingResultEnvelope,
    private val context: TradingMarketContext,
    private val taker: BoundedLiveOrder,
    private val participants: List<BoundedLiveOrder>,
    private val appliedAt: Instant,
    private val settlementCalculator: OrderSettlementCalculator,
    override val deferLedger: Boolean,
) : SingleFillProofRecorder {
    private val termination = result.events.lastOrNull() as? MarketOrderTerminated
    private val limitTermination = result.events.lastOrNull() as? LimitOrderTerminated
    var releaseTransaction: LedgerTransaction? = null
        private set
    var singleFillFee: Long? = null
        private set
    var provedLedger: ProvedSingleFillLedger? = null
        private set

    override fun record(
        fee: Long,
        ledger: ProvedSingleFillLedger?,
    ) {
        singleFillFee = fee
        provedLedger = ledger
    }

    fun settle(
        tradeCount: Int,
        directSingleFill: Boolean,
        canUseSingleFillFeeProof: Boolean,
    ): OrderSettlementCandidate {
        val settlement =
            when {
                result.outcome == MatchingOutcome.NOT_EXECUTED -> {
                    releaseUnexecuted()
                }

                tradeCount == 0 -> {
                    current.settlementChecks.validateParticipantBalances(taker.order, taker.reservation, context)
                    settlementCalculator.calculateEmpty(
                        taker.order,
                        context.market,
                        allowedImmediateLimit = limitTermination?.timeInForce,
                    )
                }

                directSingleFill -> {
                    singleFill(canUseSingleFillFeeProof)
                }

                else -> {
                    settleAll(tradeCount)
                }
            }
        if (termination == null && limitTermination == null) return settlement
        return releaseRemainderIfNeeded(settlement, directSingleFill)
    }

    private fun releaseUnexecuted(): OrderSettlementCandidate {
        val previous = taker.reservation
        require(
            previous.remainingQuantity == previous.initialQuantity && previous.remainingAmount == previous.reservedAmount,
        )
        val key = TradingBalanceKey(previous.userId, previous.assetId)
        val balance = requireNotNull(current.balances[key])
        val released = previous.release()
        val nextBalance = balance.release(previous.remainingAmount)
        releaseTransaction = fundsResultReleaseTransaction(result, previous, appliedAt)
        return OrderSettlementCandidate(
            taker.order,
            context.market,
            emptyList(),
            java.util.List.of(BalanceChange(balance, nextBalance)),
            java.util.List.of(ReservationChange(previous, released)),
        )
    }

    private fun execution(index: Int): SettlementExecution {
        val trade = result.events[index] as TradeExecuted
        return settlementExecution(
            trade,
            appliedAt,
            TradingIdentifiers.settlement(current.manifest.lineage, context.ordinal, trade.engineSequence),
        )
    }

    private fun singleFill(canUseSingleFillFeeProof: Boolean): OrderSettlementCandidate =
        settlementCalculator.calculateSingleFill(
            taker.order,
            context.market,
            execution(0),
            participants[1].reservation,
            taker.reservation,
            proof = if (canUseSingleFillFeeProof) this else null,
            expectedTakerFee = termination?.actualFee,
            allowedImmediateLimit = limitTermination?.timeInForce,
            balances = current,
        )

    private fun settleAll(tradeCount: Int): OrderSettlementCandidate {
        val executions = List(tradeCount) { execution(it) }
        val reservations = HashMap.newHashMap<TradingOrderKey, OrderReservation>(participants.size)
        for (live in participants) {
            require(live.reservation.marketId == live.key.marketId && live.reservation.orderId == live.key.orderId)
            current.settlementChecks.validateParticipantBalances(live.order, live.reservation, context)
            val previous = reservations.put(live.key, live.reservation)
            require(previous == null) { "duplicate settlement input key" }
        }
        return settlementCalculator.calculateForParticipants(
            taker.order,
            context.market,
            executions,
            reservations,
            current.balances,
            allowedImmediateLimit = limitTermination?.timeInForce,
        )
    }

    private fun releaseRemainderIfNeeded(
        settlement: OrderSettlementCandidate,
        directSingleFill: Boolean,
    ): OrderSettlementCandidate {
        val takerChange = settlement.reservationChanges.singleOrNull { it.next.orderId == taker.order.orderId }
        val afterFills = takerChange?.next ?: taker.reservation
        if (termination != null && !directSingleFill) {
            val actualFee =
                settlement.settlements.fold(0L) { total, fill ->
                    Math.addExact(total, fill.takerPlan.actualFeeAmount.value)
                }
            require(termination.actualFee.value == actualFee) { "market fee proof differs" }
        }
        if (termination != null && taker.order.side == Side.BUY) {
            require(termination.unusedQuoteBudget == afterFills.remainingAmount) { "market budget proof differs" }
        }
        if (limitTermination != null) {
            require(
                afterFills.remainingQuantity == limitTermination.cancelledQuantity,
            ) { "immediate limit cancelled quantity differs" }
        }
        if (afterFills.status != OrderReservationStatus.ACTIVE) return settlement
        val released = afterFills.release()
        val key = TradingBalanceKey(afterFills.userId, afterFills.assetId)
        val balanceChange =
            settlement.balanceChanges.singleOrNull {
                it.next.userId == key.userId && it.next.assetId == key.assetId
            }
        val previousBalance = balanceChange?.previous ?: requireNotNull(current.balances[key])
        val balanceAfterFills = balanceChange?.next ?: previousBalance
        val releasedBalance = balanceAfterFills.release(afterFills.remainingAmount)
        releaseTransaction = fundsResultReleaseTransaction(result, afterFills, appliedAt)
        return OrderSettlementCandidate(
            taker.order,
            context.market,
            settlement.settlements,
            withRelease(settlement.balanceChanges, BalanceChange(previousBalance, releasedBalance)) {
                it.next.userId == key.userId && it.next.assetId == key.assetId
            },
            withRelease(settlement.reservationChanges, ReservationChange(taker.reservation, released)) {
                it.next.orderId == taker.order.orderId
            },
        )
    }

    private inline fun <T : Any> withRelease(
        original: List<T>,
        release: T,
        replaced: (T) -> Boolean,
    ): List<T> {
        if (original.isEmpty()) return java.util.List.of(release)
        val changes = original.filterNotTo(ArrayList(original.size + 1), replaced)
        changes.add(release)
        return changes
    }
}
