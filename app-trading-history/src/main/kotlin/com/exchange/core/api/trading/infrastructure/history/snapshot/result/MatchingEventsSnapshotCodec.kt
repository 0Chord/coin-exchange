package com.exchange.core.api.trading.infrastructure.history.snapshot.result

import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotInput
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotOutput
import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.topology.TradingMarketContext

internal class MatchingEventsSnapshotCodec(
    private val dispatches: DispatchSnapshotCodec,
) {
    fun writeResult(
        output: SnapshotOutput,
        value: MatchingResultEnvelope,
        version: Int,
    ) {
        require(version in 1..2 && value.formatVersion == version) { "matching result contract differs" }
        if (version == 2) output.writeInt(version)
        output.writeLong(value.resultSequence)
        dispatches.writeDispatch(output, value.input, version)
        output.writeInt(value.outcome.ordinal)
        output.writeInt(value.reason?.ordinal ?: -1)
        if (value.outcome == MatchingOutcome.EXPIRED || value.reason == MatchingNotExecutedReason.EXPIRED) {
            require(version == 2)
            val expiresAt = requireNotNull(value.input.order.expiresAtEpochMillis)
            val expiredAt = requireNotNull(value.expiredAtEpochMillis)
            require(expiredAt >= expiresAt)
            output.writeLong(expiredAt)
        } else {
            require(value.expiredAtEpochMillis == null)
        }
        output.writeLong(value.engineSequenceBefore)
        output.writeLong(value.engineSequenceAfter)
        output.writeInt(value.events.size)
        for (event in value.events) writeEvent(output, event, version)
        output.writeInt(value.effects.size)
        for (effect in value.effects) {
            dispatches.writeDispatch(output, effect.origin, version)
            output.writeLong(effect.beforeQuantity?.value ?: -1L)
            output.writeLong(effect.afterQuantity?.value ?: -1L)
            output.writeInt(effect.disposition.ordinal)
        }
    }

    private fun writeEvent(
        output: SnapshotOutput,
        event: MatchingEvent,
        version: Int,
    ) {
        when (event) {
            is TradeExecuted -> {
                output.writeInt(1)
                output.writeLong(event.engineSequence)
                output.text(event.makerOrderId.value)
                output.text(event.takerOrderId.value)
                output.text(event.makerUserId.value)
                output.text(event.takerUserId.value)
                output.writeInt(event.side.ordinal)
                output.writeLong(event.price.value)
                output.writeLong(event.quantity.value)
            }

            is OrderEnteredBook -> {
                output.writeInt(2)
                output.writeLong(event.engineSequence)
                output.text(event.orderId.value)
                output.text(event.userId.value)
                output.writeInt(event.side.ordinal)
                output.writeLong(event.price.value)
                output.writeLong(event.remainingQuantity.value)
            }

            is OrderCancelled -> {
                require(version == 2) { "legacy result cannot contain a cancellation" }
                output.writeInt(3)
                output.writeLong(event.engineSequence)
                output.text(event.orderId.value)
                output.text(event.userId.value)
                output.writeLong(event.remainingQuantity.value)
            }

            is OrderCancelRejected -> {
                require(version == 2) { "legacy result cannot contain a cancellation" }
                output.writeInt(4)
                output.writeLong(event.engineSequence)
                output.text(event.orderId.value)
                output.text(event.userId.value)
                output.text(event.reason)
            }

            is LimitOrderTerminated -> {
                require(version == 2)
                output.writeInt(if (event is LimitFokTerminated) 7 else 6)
                output.writeLong(event.engineSequence)
                output.text(event.orderId.value)
                output.writeLong(event.filledQuantity.value)
                output.writeLong(event.cancelledQuantity.value)
            }

            is MarketOrderTerminated -> {
                output.writeInt(5)
                output.writeLong(event.engineSequence)
                output.text(event.orderId.value)
                output.text(event.userId.value)
                output.writeInt(event.side.ordinal)
                output.writeInt(event.reason.ordinal)
                output.writeLong(event.executedQuantity.value)
                output.writeLong(event.executedQuoteAmount.value)
                output.writeLong(event.actualFee.value)
                output.nullableLong(event.remainingQuantity?.value)
                output.nullableLong(event.unusedQuoteBudget?.value)
                output.nullableLong(event.referencePrice?.value)
            }
        }
    }

    fun readResult(
        input: SnapshotInput,
        stream: FundsDispatchStream,
        context: TradingMarketContext,
        maximumEvents: Int,
        version: Int,
    ): MatchingResultEnvelope {
        require(version in 1..2) { "unsupported matching result contract" }
        if (version == 2) require(input.readInt() == version) { "matching result version differs" }
        val market = stream.marketId

        fun expectedStream(actual: MarketId): FundsDispatchStream {
            require(actual == market) { "result snapshot dispatch market differs" }
            return stream
        }
        val sequence = input.readLong()
        val original = dispatches.readDispatch(input, ::expectedStream, { context }, version)
        val outcome = input.enum<MatchingOutcome>()
        val reasonCode = input.readInt()
        val reason =
            if (reasonCode == -1) {
                null
            } else {
                requireNotNull(MatchingNotExecutedReason.entries.getOrNull(reasonCode)) { "invalid matching rejection reason" }
            }
        val expiredAt =
            if (outcome == MatchingOutcome.EXPIRED || reason == MatchingNotExecutedReason.EXPIRED) {
                require(version == 2)
                input.readLong().also { require(it >= requireNotNull(original.order.expiresAtEpochMillis)) }
            } else {
                null
            }
        val before = input.readLong()
        val after = input.readLong()
        val events = List(input.count(maximumEvents)) { readEvent(input, market, version) }
        val effects =
            List(input.count(Math.addExact(maximumEvents, 1))) {
                MatchingOrderEffect(
                    dispatches.readDispatch(input, ::expectedStream, { context }, version),
                    input.readLong().takeIf { it != -1L }?.let(::Quantity),
                    input.readLong().takeIf { it != -1L }?.let(::Quantity),
                    input.enum(),
                )
            }
        return MatchingResultEnvelope(
            MatchingResultStream(stream.matchingLineage, stream.fundsLineage, market, stream.ownershipEpoch, stream.configurationVersion),
            sequence,
            original,
            outcome,
            reason,
            before,
            after,
            events,
            effects,
            expiredAtEpochMillis = expiredAt,
        )
    }

    private fun readEvent(
        input: SnapshotInput,
        market: MarketId,
        version: Int,
    ): MatchingEvent =
        when (val kind = input.readInt()) {
            1 -> {
                TradeExecuted(
                    market,
                    input.readLong(),
                    OrderId(input.text()),
                    OrderId(input.text()),
                    UserId(input.text()),
                    UserId(input.text()),
                    input.enum(),
                    Price(input.readLong()),
                    Quantity(input.readLong()),
                )
            }

            2 -> {
                OrderEnteredBook(
                    market,
                    input.readLong(),
                    OrderId(input.text()),
                    UserId(input.text()),
                    input.enum(),
                    Price(input.readLong()),
                    Quantity(input.readLong()),
                )
            }

            3 -> {
                require(version == 2) { "legacy result cannot contain a cancellation" }
                OrderCancelled(market, input.readLong(), OrderId(input.text()), UserId(input.text()), Quantity(input.readLong()))
            }

            4 -> {
                require(version == 2) { "legacy result cannot contain a cancellation" }
                OrderCancelRejected(market, input.readLong(), OrderId(input.text()), UserId(input.text()), input.text())
            }

            5 -> {
                MarketOrderTerminated(
                    market,
                    input.readLong(),
                    OrderId(input.text()),
                    UserId(input.text()),
                    input.enum(),
                    input.enum<MarketOrderTerminationReason>(),
                    Quantity(input.readLong()),
                    Amount(input.readLong()),
                    Amount(input.readLong()),
                    input.nullableLong()?.let(::Quantity),
                    input.nullableLong()?.let(::Amount),
                    input.nullableLong()?.let(::Price),
                )
            }

            6, 7 -> {
                require(version == 2)
                val engineSequence = input.readLong()
                val orderId = OrderId(input.text())
                val filled = Quantity(input.readLong())
                val cancelled = Quantity(input.readLong())
                if (kind == 7) {
                    LimitFokTerminated(market, engineSequence, orderId, filled, cancelled)
                } else {
                    LimitIocTerminated(market, engineSequence, orderId, filled, cancelled)
                }
            }

            else -> {
                throw IllegalArgumentException("invalid matching event type")
            }
        }
}
