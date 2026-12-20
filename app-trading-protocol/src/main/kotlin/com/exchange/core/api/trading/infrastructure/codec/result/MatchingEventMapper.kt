package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.generated.SplitLimitOrderTerminated
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketOrderTerminated
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketTerminationReason
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingEvent
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderCancelRejected
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderCancelled
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderEnteredBook
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitTradeExecuted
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
import com.exchange.core.order.Side
import com.exchange.core.api.trading.infrastructure.codec.generated.Side as WireSide

internal class MatchingEventMapper(
    private val inputContractVersion: Int,
) {
    fun toWire(value: MatchingEvent): SplitMatchingEvent {
        val builder = SplitMatchingEvent.newBuilder()
        when (value) {
            is TradeExecuted -> {
                builder.trade = encodeTrade(value)
            }

            is OrderEnteredBook -> {
                builder.entered = encodeEntry(value)
            }

            is OrderCancelled -> {
                builder.cancelled = encodeCancellation(value)
            }

            is OrderCancelRejected -> {
                builder.cancelRejected = encodeRejection(value)
            }

            is LimitOrderTerminated -> {
                val termination = encodeLimitTermination(value)
                if (value is LimitFokTerminated) {
                    builder.limitFokTerminated = termination
                } else {
                    builder.limitIocTerminated = termination
                }
            }

            is MarketOrderTerminated -> {
                builder.marketTerminated = encodeMarketTermination(value)
            }
        }
        return builder.build()
    }

    fun fromWire(wire: SplitMatchingEvent): MatchingEvent =
        when (wire.bodyCase) {
            SplitMatchingEvent.BodyCase.TRADE -> {
                decodeTrade(wire.trade)
            }

            SplitMatchingEvent.BodyCase.ENTERED -> {
                decodeEntry(wire.entered)
            }

            SplitMatchingEvent.BodyCase.CANCELLED -> {
                decodeCancellation(wire.cancelled)
            }

            SplitMatchingEvent.BodyCase.CANCEL_REJECTED -> {
                decodeRejection(wire.cancelRejected)
            }

            SplitMatchingEvent.BodyCase.LIMIT_IOC_TERMINATED, SplitMatchingEvent.BodyCase.LIMIT_FOK_TERMINATED -> {
                decodeLimitTermination(
                    wire,
                )
            }

            SplitMatchingEvent.BodyCase.MARKET_TERMINATED -> {
                decodeMarketTermination(wire.marketTerminated)
            }

            else -> {
                throw IllegalArgumentException("missing result event body")
            }
        }

    private fun encodeTrade(value: TradeExecuted): SplitTradeExecuted =
        SplitTradeExecuted
            .newBuilder()
            .setMarketId(ResultWireChecks.text(value.marketId.value))
            .setEngineSequence(value.engineSequence)
            .setMakerOrderId(ResultWireChecks.text(value.makerOrderId.value))
            .setTakerOrderId(ResultWireChecks.text(value.takerOrderId.value))
            .setMakerUserId(ResultWireChecks.text(value.makerUserId.value))
            .setTakerUserId(ResultWireChecks.text(value.takerUserId.value))
            .setSide(WireSide.valueOf(value.side.name))
            .setPrice(value.price.value)
            .setQuantity(value.quantity.value)
            .build()

    private fun decodeTrade(event: SplitTradeExecuted): TradeExecuted {
        require(
            event.hasMarketId() && event.hasEngineSequence() && event.hasMakerOrderId() && event.hasTakerOrderId() &&
                event.hasMakerUserId() && event.hasTakerUserId() && event.hasSide() && event.hasPrice() && event.hasQuantity(),
        ) { "missing result SplitTradeExecuted field" }
        return TradeExecuted(
            marketId = MarketId(ResultWireChecks.text(event.marketId)),
            engineSequence = event.engineSequence,
            makerOrderId = OrderId(ResultWireChecks.text(event.makerOrderId)),
            takerOrderId = OrderId(ResultWireChecks.text(event.takerOrderId)),
            makerUserId = UserId(ResultWireChecks.text(event.makerUserId)),
            takerUserId = UserId(ResultWireChecks.text(event.takerUserId)),
            side = Side.valueOf(event.side.name),
            price = Price(event.price),
            quantity = Quantity(event.quantity),
        )
    }

    private fun encodeEntry(value: OrderEnteredBook): SplitOrderEnteredBook =
        SplitOrderEnteredBook
            .newBuilder()
            .setMarketId(ResultWireChecks.text(value.marketId.value))
            .setEngineSequence(value.engineSequence)
            .setOrderId(ResultWireChecks.text(value.orderId.value))
            .setUserId(ResultWireChecks.text(value.userId.value))
            .setSide(WireSide.valueOf(value.side.name))
            .setPrice(value.price.value)
            .setRemainingQuantity(value.remainingQuantity.value)
            .build()

    private fun decodeEntry(event: SplitOrderEnteredBook): OrderEnteredBook {
        ResultWireChecks.complete(event)
        return OrderEnteredBook(
            marketId = MarketId(ResultWireChecks.text(event.marketId)),
            engineSequence = event.engineSequence,
            orderId = OrderId(ResultWireChecks.text(event.orderId)),
            userId = UserId(ResultWireChecks.text(event.userId)),
            side = Side.valueOf(event.side.name),
            price = Price(event.price),
            remainingQuantity = Quantity(event.remainingQuantity),
        )
    }

    private fun encodeCancellation(value: OrderCancelled): SplitOrderCancelled {
        require(inputContractVersion == 2)
        return SplitOrderCancelled
            .newBuilder()
            .setMarketId(ResultWireChecks.text(value.marketId.value))
            .setEngineSequence(value.engineSequence)
            .setOrderId(ResultWireChecks.text(value.orderId.value))
            .setUserId(ResultWireChecks.text(value.userId.value))
            .setRemainingQuantity(value.remainingQuantity.value)
            .build()
    }

    private fun decodeCancellation(event: SplitOrderCancelled): OrderCancelled {
        require(inputContractVersion == 2)
        ResultWireChecks.complete(event)
        return OrderCancelled(
            marketId = MarketId(ResultWireChecks.text(event.marketId)),
            engineSequence = event.engineSequence,
            orderId = OrderId(ResultWireChecks.text(event.orderId)),
            userId = UserId(ResultWireChecks.text(event.userId)),
            remainingQuantity = Quantity(event.remainingQuantity),
        )
    }

    private fun encodeRejection(value: OrderCancelRejected): SplitOrderCancelRejected {
        require(inputContractVersion == 2)
        return SplitOrderCancelRejected
            .newBuilder()
            .setMarketId(ResultWireChecks.text(value.marketId.value))
            .setEngineSequence(value.engineSequence)
            .setOrderId(ResultWireChecks.text(value.orderId.value))
            .setUserId(ResultWireChecks.text(value.userId.value))
            .setReason(ResultWireChecks.text(value.reason))
            .build()
    }

    private fun decodeRejection(event: SplitOrderCancelRejected): OrderCancelRejected {
        require(inputContractVersion == 2)
        ResultWireChecks.complete(event)
        return OrderCancelRejected(
            marketId = MarketId(ResultWireChecks.text(event.marketId)),
            engineSequence = event.engineSequence,
            orderId = OrderId(ResultWireChecks.text(event.orderId)),
            userId = UserId(ResultWireChecks.text(event.userId)),
            reason = ResultWireChecks.text(event.reason),
        )
    }

    private fun encodeLimitTermination(value: LimitOrderTerminated): SplitLimitOrderTerminated {
        require(inputContractVersion == 2)
        return SplitLimitOrderTerminated
            .newBuilder()
            .setMarketId(ResultWireChecks.text(value.marketId.value))
            .setEngineSequence(value.engineSequence)
            .setOrderId(ResultWireChecks.text(value.orderId.value))
            .setFilledQuantity(value.filledQuantity.value)
            .setCancelledQuantity(value.cancelledQuantity.value)
            .build()
    }

    private fun decodeLimitTermination(wire: SplitMatchingEvent): LimitOrderTerminated {
        require(inputContractVersion == 2)
        val isFok = wire.bodyCase == SplitMatchingEvent.BodyCase.LIMIT_FOK_TERMINATED
        val event = if (isFok) wire.limitFokTerminated else wire.limitIocTerminated
        ResultWireChecks.complete(event)
        val marketId = MarketId(ResultWireChecks.text(event.marketId))
        val orderId = OrderId(ResultWireChecks.text(event.orderId))
        val filled = Quantity(event.filledQuantity)
        val cancelled = Quantity(event.cancelledQuantity)
        return if (isFok) {
            LimitFokTerminated(marketId, event.engineSequence, orderId, filled, cancelled)
        } else {
            LimitIocTerminated(marketId, event.engineSequence, orderId, filled, cancelled)
        }
    }

    private fun encodeMarketTermination(value: MarketOrderTerminated): SplitMarketOrderTerminated =
        SplitMarketOrderTerminated
            .newBuilder()
            .setMarketId(ResultWireChecks.text(value.marketId.value))
            .setEngineSequence(value.engineSequence)
            .setOrderId(ResultWireChecks.text(value.orderId.value))
            .setUserId(ResultWireChecks.text(value.userId.value))
            .setSide(WireSide.valueOf(value.side.name))
            .setReason(SplitMarketTerminationReason.valueOf("SPLIT_${value.reason.name}"))
            .setExecutedQuantity(value.executedQuantity.value)
            .setExecutedQuoteAmount(value.executedQuoteAmount.value)
            .setActualFee(value.actualFee.value)
            .apply {
                value.remainingQuantity?.let { remainingQuantity = it.value }
                value.unusedQuoteBudget?.let { unusedQuoteBudget = it.value }
                value.referencePrice?.let { referencePrice = it.value }
            }.build()

    private fun decodeMarketTermination(event: SplitMarketOrderTerminated): MarketOrderTerminated {
        ResultWireChecks.complete(event, setOf("remaining_quantity", "unused_quote_budget", "reference_price"))
        return MarketOrderTerminated(
            marketId = MarketId(ResultWireChecks.text(event.marketId)),
            engineSequence = event.engineSequence,
            orderId = OrderId(ResultWireChecks.text(event.orderId)),
            userId = UserId(ResultWireChecks.text(event.userId)),
            side = Side.valueOf(event.side.name),
            reason = MarketOrderTerminationReason.valueOf(event.reason.name.removePrefix("SPLIT_")),
            executedQuantity = Quantity(event.executedQuantity),
            executedQuoteAmount = Amount(event.executedQuoteAmount),
            actualFee = Amount(event.actualFee),
            remainingQuantity = if (event.hasRemainingQuantity()) Quantity(event.remainingQuantity) else null,
            unusedQuoteBudget = if (event.hasUnusedQuoteBudget()) Amount(event.unusedQuoteBudget) else null,
            referencePrice = if (event.hasReferencePrice()) Price(event.referencePrice) else null,
        )
    }
}
