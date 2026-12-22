package com.exchange.core.api.order.api

import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted

object MatchingEventResponseMapper {
    fun toResponse(event: MatchingEvent): MatchingEventResponse =
        when (event) {
            is TradeExecuted -> {
                MatchingEventResponse(
                    type = "TRADE_EXECUTED",
                    marketId = event.marketId.value,
                    engineSequence = event.engineSequence,
                    makerOrderId = event.makerOrderId.value,
                    takerOrderId = event.takerOrderId.value,
                    side = event.side.name,
                    price = event.price.value,
                    quantity = event.quantity.value,
                )
            }

            is OrderEnteredBook -> {
                MatchingEventResponse(
                    type = "ORDER_ENTERED_BOOK",
                    marketId = event.marketId.value,
                    engineSequence = event.engineSequence,
                    orderId = event.orderId.value,
                    userId = event.userId.value,
                    side = event.side.name,
                    price = event.price.value,
                    remainingQuantity = event.remainingQuantity.value,
                )
            }

            is OrderCancelled -> {
                MatchingEventResponse(
                    type = "ORDER_CANCELLED",
                    marketId = event.marketId.value,
                    engineSequence = event.engineSequence,
                    orderId = event.orderId.value,
                    userId = event.userId.value,
                    remainingQuantity = event.remainingQuantity.value,
                )
            }

            is OrderCancelRejected -> {
                MatchingEventResponse(
                    type = "ORDER_CANCEL_REJECTED",
                    marketId = event.marketId.value,
                    engineSequence = event.engineSequence,
                    orderId = event.orderId.value,
                    userId = event.userId.value,
                    reason = event.reason,
                )
            }

            is LimitOrderTerminated -> {
                MatchingEventResponse(
                    type = if (event is LimitFokTerminated) "LIMIT_FOK_TERMINATED" else "LIMIT_IOC_TERMINATED",
                    marketId = event.marketId.value,
                    engineSequence = event.engineSequence,
                    orderId = event.orderId.value,
                    quantity = event.filledQuantity.value,
                    remainingQuantity = event.cancelledQuantity.value,
                )
            }

            is MarketOrderTerminated -> {
                MatchingEventResponse(
                    type = "MARKET_ORDER_TERMINATED",
                    marketId = event.marketId.value,
                    engineSequence = event.engineSequence,
                    orderId = event.orderId.value,
                    userId = event.userId.value,
                    side = event.side.name,
                    reason = event.reason.name,
                    quantity = event.executedQuantity.value,
                    remainingQuantity = event.remainingQuantity?.value,
                    executedQuoteAmount = event.executedQuoteAmount.value,
                    actualFee = event.actualFee.value,
                    unusedQuoteBudget = event.unusedQuoteBudget?.value,
                    referencePrice = event.referencePrice?.value,
                )
            }
        }
}
