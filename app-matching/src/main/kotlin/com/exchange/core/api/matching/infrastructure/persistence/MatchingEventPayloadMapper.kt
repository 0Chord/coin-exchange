package com.exchange.core.api.matching.infrastructure.persistence

import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted

internal object MatchingEventPayloadMapper {
    fun from(event: MatchingEvent): MatchingEventPayload =
        when (event) {
            is TradeExecuted -> {
                MatchingEventPayload(
                    type = MatchingEventType.TRADE_EXECUTED,
                    marketId = event.marketId.value,
                    engineSequence = event.engineSequence,
                    makerOrderId = event.makerOrderId.value,
                    takerOrderId = event.takerOrderId.value,
                    makerUserId = event.makerUserId.value,
                    takerUserId = event.takerUserId.value,
                    side = event.side.name,
                    price = event.price.value,
                    quantity = event.quantity.value,
                )
            }

            is OrderEnteredBook -> {
                MatchingEventPayload(
                    type = MatchingEventType.ORDER_ENTERED_BOOK,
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
                MatchingEventPayload(
                    type = MatchingEventType.ORDER_CANCELLED,
                    marketId = event.marketId.value,
                    engineSequence = event.engineSequence,
                    orderId = event.orderId.value,
                    userId = event.userId.value,
                    remainingQuantity = event.remainingQuantity.value,
                )
            }

            is OrderCancelRejected -> {
                MatchingEventPayload(
                    type = MatchingEventType.ORDER_CANCEL_REJECTED,
                    marketId = event.marketId.value,
                    engineSequence = event.engineSequence,
                    orderId = event.orderId.value,
                    userId = event.userId.value,
                    reason = event.reason,
                )
            }

            is LimitOrderTerminated -> {
                MatchingEventPayload(
                    type =
                        when (event) {
                            is LimitIocTerminated -> MatchingEventType.LIMIT_IOC_TERMINATED
                            is LimitFokTerminated -> MatchingEventType.LIMIT_FOK_TERMINATED
                        },
                    marketId = event.marketId.value,
                    engineSequence = event.engineSequence,
                    orderId = event.orderId.value,
                    quantity = event.filledQuantity.value,
                    remainingQuantity = event.cancelledQuantity.value,
                )
            }

            is MarketOrderTerminated -> {
                MatchingEventPayload(
                    type = MatchingEventType.MARKET_ORDER_TERMINATED,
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
