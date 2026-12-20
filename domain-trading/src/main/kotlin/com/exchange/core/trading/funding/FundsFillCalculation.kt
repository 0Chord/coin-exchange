package com.exchange.core.trading.funding

import com.exchange.core.ledger.balance.TradingBalanceKey
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.Side
import com.exchange.core.order.TradingOrderKey
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.settlement.DirectFill
import com.exchange.core.settlement.IndexedFills
import com.exchange.core.settlement.NoFills
import com.exchange.core.settlement.OrderSettlementCalculator
import com.exchange.core.settlement.OrderSettlementCandidate
import com.exchange.core.settlement.SettlementExecution
import com.exchange.core.settlement.SettlementRelease
import com.exchange.core.settlement.SingleFillLedgerMode
import com.exchange.core.trading.funding.state.BoundedLiveOrder
import com.exchange.core.trading.funding.state.BoundedTradingData
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.TradingMarketContext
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
    private val ledgerMode: SingleFillLedgerMode,
) {
    private val termination = result.events.lastOrNull() as? MarketOrderTerminated
    private val limitTermination = result.events.lastOrNull() as? LimitOrderTerminated
    var releaseTransaction: LedgerTransaction? = null
        private set

    fun settle(
        tradeCount: Int,
        directSingleFill: Boolean,
    ): OrderSettlementCandidate {
        val settlement =
            when {
                result.outcome == MatchingOutcome.NOT_EXECUTED -> {
                    releaseUnexecuted()
                }

                tradeCount == 0 -> {
                    current.settlementChecks.validateParticipantBalances(taker.order, taker.reservation, context)
                    settlementCalculator.calculateForParticipants(
                        taker.order,
                        context.market,
                        NoFills,
                        allowedImmediateLimit = limitTermination?.timeInForce,
                    )
                }

                directSingleFill -> {
                    singleFill()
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
        val balance = requireNotNull(current.balances[TradingBalanceKey(previous.userId, previous.assetId)])
        val settlement = SettlementRelease.unexecuted(taker.order, context.market, previous, balance)
        releaseTransaction = fundsResultReleaseTransaction(result, previous, appliedAt)
        return settlement
    }

    private fun execution(index: Int): SettlementExecution {
        val trade = result.events[index] as TradeExecuted
        return settlementExecution(
            trade,
            appliedAt,
            TradingIdentifiers.settlement(current.manifest.lineage, context.ordinal, trade.engineSequence),
        )
    }

    private fun singleFill(): OrderSettlementCandidate =
        settlementCalculator.calculateForParticipants(
            taker.order,
            context.market,
            DirectFill(
                execution(0),
                participants[1].reservation,
                taker.reservation,
                expectedTakerFee = termination?.actualFee,
                ledgerMode = ledgerMode,
                makerMarket =
                    result.effects[1]
                        .origin.context.market,
                balances = current,
            ),
            allowedImmediateLimit = limitTermination?.timeInForce,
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
            IndexedFills(
                executions,
                reservations,
                current.balances,
                makerMarkets =
                    if (context.stamp == null) {
                        emptyMap()
                    } else {
                        participants
                            .drop(
                                1,
                            ).associate { it.key to (it.appliedContext ?: current.contexts.getValue(it.key.marketId)).market }
                    },
            ),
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
        val released = SettlementRelease.remainder(settlement, taker.reservation, current.balances)
        releaseTransaction = fundsResultReleaseTransaction(result, afterFills, appliedAt)
        return released
    }
}
