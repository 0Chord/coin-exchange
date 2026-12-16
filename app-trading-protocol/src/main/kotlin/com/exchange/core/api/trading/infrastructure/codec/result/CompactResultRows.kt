package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketTerminationReason
import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream

internal class CompactResultRows(
    private val input: CompactBatchInput,
    private val origins: CompactOrderOrigins,
    private val stream: MatchingResultStream,
    private val format: CompactResultFormat,
) {
    private val market = format == CompactResultFormat.MARKET
    private val takerType = if (market) OrderType.MARKET else OrderType.LIMIT
    private var containsLimitIoc = false
    private var containsLimitFok = false

    fun read(
        resultSequence: Long,
        dispatchSequence: Long,
        engineBefore: Long,
    ): MatchingResultEnvelope {
        val taker = origins.order(origins.readReference())
        val makerRef = origins.readReference()
        val maker = origins.order(makerRef)
        val before = origins.readMakerQuantity(makerRef)
        require(
            taker.dispatchSequence == dispatchSequence && maker.dispatchSequence < taker.dispatchSequence &&
                maker.order.side != taker.order.side && taker.order.orderType == takerType &&
                maker.order.orderType == OrderType.LIMIT && maker.order.timeInForce == TimeInForce.GTC,
        ) { "invalid compact result order or quantity" }
        val makerPrice = checkNotNull(maker.order.price)
        val timeInForce = taker.order.timeInForce
        val eventCount = if (market || timeInForce != TimeInForce.GTC) 2 else 1
        require(engineBefore <= Long.MAX_VALUE - eventCount) { "compact engine frontier overflows" }
        val engineAfter = engineBefore + eventCount
        containsLimitIoc = containsLimitIoc || (!market && timeInForce == TimeInForce.IOC)
        containsLimitFok = containsLimitFok || (!market && timeInForce == TimeInForce.FOK)
        val termination = if (market) readCompactTermination(taker, makerPrice, engineAfter) else null
        val quantity = termination?.executedQuantity ?: checkNotNull(taker.order.quantity)
        requireFill(taker, maker, before, quantity, makerPrice, termination)
        origins.recordMakerQuantity(makerRef, before)
        val trade =
            TradeExecuted(
                stream.marketId,
                engineBefore + 1,
                maker.order.orderId,
                taker.order.orderId,
                maker.order.userId,
                taker.order.userId,
                taker.order.side,
                makerPrice,
                quantity,
            )
        return MatchingResultEnvelope(
            stream = stream,
            resultSequence = resultSequence,
            input = taker,
            outcome = MatchingOutcome.MATCHED,
            reason = null,
            engineSequenceBefore = engineBefore,
            engineSequenceAfter = engineAfter,
            events = events(trade, termination, timeInForce, engineAfter),
            effects = effects(taker, maker, before, quantity, termination),
        )
    }

    fun requireComplete() {
        require(format != CompactResultFormat.LIMIT_WITH_IOC || containsLimitIoc) { "limit IOC result batch has no IOC" }
        require(format != CompactResultFormat.LIMIT_WITH_FOK || containsLimitFok) { "limit FOK result batch has no FOK" }
        origins.requireComplete()
    }

    private fun requireFill(
        taker: FundsOrderDispatch,
        maker: FundsOrderDispatch,
        before: Long,
        quantity: Quantity,
        makerPrice: Price,
        termination: MarketOrderTerminated?,
    ) {
        require(quantity.value > 0 && before in quantity.value..checkNotNull(maker.order.quantity).value)
        if (!market) {
            val takerPrice = checkNotNull(taker.order.price)
            require(if (taker.order.side == Side.BUY) makerPrice <= takerPrice else makerPrice >= takerPrice)
        } else if (taker.order.side == Side.SELL) {
            require(quantity.value == minOf(checkNotNull(taker.order.quantity).value, before))
        } else if (before != quantity.value) {
            require(termination?.reason == MarketOrderTerminationReason.BUDGET_EXHAUSTED)
        }
    }

    private fun effects(
        taker: FundsOrderDispatch,
        maker: FundsOrderDispatch,
        before: Long,
        quantity: Quantity,
        termination: MarketOrderTerminated?,
    ): List<MatchingOrderEffect> {
        val timeInForce = taker.order.timeInForce
        val after = before - quantity.value
        return listOf(
            if (termination == null) {
                MatchingOrderEffect(taker, quantity, Quantity.ZERO, CompactResultRules.limitTakerDisposition(timeInForce))
            } else {
                MatchingOrderEffect(
                    taker,
                    taker.order.quantity,
                    termination.remainingQuantity,
                    MatchingOrderDisposition.MARKET_TERMINATED,
                )
            },
            MatchingOrderEffect(maker, Quantity(before), Quantity(after), CompactResultRules.makerDisposition(after)),
        )
    }

    private fun events(
        trade: TradeExecuted,
        termination: MarketOrderTerminated?,
        timeInForce: TimeInForce,
        engineAfter: Long,
    ): List<MatchingEvent> =
        when {
            termination != null -> {
                listOf(trade, termination)
            }

            timeInForce == TimeInForce.IOC -> {
                listOf(trade, LimitIocTerminated(stream.marketId, engineAfter, trade.takerOrderId, trade.quantity, Quantity.ZERO))
            }

            timeInForce == TimeInForce.FOK -> {
                listOf(trade, LimitFokTerminated(stream.marketId, engineAfter, trade.takerOrderId, trade.quantity, Quantity.ZERO))
            }

            else -> {
                listOf(trade)
            }
        }

    private fun readCompactTermination(
        taker: FundsOrderDispatch,
        makerPrice: Price,
        engineAfter: Long,
    ): MarketOrderTerminated {
        val reason =
            when (input.readUnsigned()) {
                SplitMarketTerminationReason.SPLIT_QUANTITY_FILLED_VALUE.toLong() -> MarketOrderTerminationReason.QUANTITY_FILLED
                SplitMarketTerminationReason.SPLIT_BUDGET_EXHAUSTED_VALUE.toLong() -> MarketOrderTerminationReason.BUDGET_EXHAUSTED
                SplitMarketTerminationReason.SPLIT_NO_LIQUIDITY_VALUE.toLong() -> MarketOrderTerminationReason.NO_LIQUIDITY
                SplitMarketTerminationReason.SPLIT_PRICE_PROTECTION_VALUE.toLong() -> MarketOrderTerminationReason.PRICE_PROTECTION
                else -> throw IllegalArgumentException("invalid compact market termination reason")
            }
        val quantity = Quantity(input.readUnsigned())
        val quote = Amount(input.readUnsigned())
        val fee = Amount(input.readUnsigned())
        val order = taker.order
        val remaining = requireNotNull(CompactResultRules.marketRemaining(order, quantity, quote, fee)) { "invalid compact market totals" }
        require(CompactResultRules.validCompactTerminationReason(order.side, reason, remaining))
        return MarketOrderTerminated(
            order.marketId,
            engineAfter,
            order.orderId,
            order.userId,
            order.side,
            reason,
            quantity,
            quote,
            fee,
            if (order.side == Side.SELL) Quantity(remaining) else null,
            if (order.side == Side.BUY) Amount(remaining) else null,
            makerPrice,
        )
    }
}
