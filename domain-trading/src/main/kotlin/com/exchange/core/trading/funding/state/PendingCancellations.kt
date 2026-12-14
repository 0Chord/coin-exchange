package com.exchange.core.trading.funding.state

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.funding.dispatch.FundsCancellationSnapshot
import com.exchange.core.trading.protocol.dispatch.FundsDispatchLimits
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.request.execution.TradingWriteGuard

internal class PendingCancellations(
    private val writes: TradingWriteGuard,
) {
    private val pending = linkedMapOf<Pair<MarketId, OrderId>, FundsCancellationSnapshot>()
    private var totalBytes = 0L
    var lastSequence = 0L
        private set

    operator fun get(key: Pair<MarketId, OrderId>): FundsCancellationSnapshot? = pending[key]

    fun snapshot(): List<FundsCancellationSnapshot> = pending.values.toList()

    fun restore(
        obligations: List<FundsCancellationSnapshot>,
        lastSequence: Long,
    ) {
        writes.checkActive()
        check(pending.isEmpty() && this.lastSequence == 0L)
        for (obligation in obligations) {
            val order = obligation.input.order
            add(order.marketId to order.orderId, obligation)
        }
        this.lastSequence = lastSequence
    }

    fun hasCapacity(
        obligation: FundsCancellationSnapshot,
        limits: FundsDispatchLimits,
    ): Boolean {
        val marketId = obligation.input.stream.marketId
        val local = limits.marketLimits.getValue(marketId)
        if (pending.size >= limits.maxDispatchEntries ||
            obligation.canonicalBytes > limits.maxDispatchBytes - totalBytes
        ) {
            return false
        }
        var entries = 0
        var bytes = 0L
        for (entry in pending.values) {
            if (entry.input.stream.marketId != marketId) continue
            entries++
            bytes += entry.canonicalBytes
        }
        return entries < local.maxDispatchEntries && obligation.canonicalBytes <= local.maxDispatchBytes - bytes
    }

    fun record(
        key: Pair<MarketId, OrderId>,
        obligation: FundsCancellationSnapshot,
    ) {
        writes.checkActive()
        add(key, obligation)
        lastSequence = checkNotNull(obligation.input.cancel).cancelSequence
    }

    fun finish(
        key: Pair<MarketId, OrderId>,
        obligation: FundsCancellationSnapshot,
    ) {
        writes.checkActive()
        check(pending.remove(key) == obligation)
        totalBytes -= obligation.canonicalBytes
    }

    fun retainTerminal(
        key: Pair<MarketId, OrderId>,
        reservation: OrderReservation,
        result: MatchingResultEnvelope,
    ) {
        writes.checkActive()
        val obligation = pending[key] ?: return
        pending[key] =
            obligation.copy(
                terminalReservation = reservation,
                terminalResultSequence = result.resultSequence,
                terminalEngineSequence = result.engineSequenceAfter,
            )
    }

    private fun add(
        key: Pair<MarketId, OrderId>,
        obligation: FundsCancellationSnapshot,
    ) {
        check(pending.put(key, obligation) == null)
        totalBytes = Math.addExact(totalBytes, obligation.canonicalBytes)
    }
}
