package com.exchange.core.trading.protocol.result

import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.trading.request.tradingTextBytes

internal fun matchingEventBytes(event: MatchingEvent): Long =
    when (event) {
        is TradeExecuted -> {
            36L + text(event.marketId.value) + text(event.makerOrderId.value) + text(event.takerOrderId.value) +
                text(event.makerUserId.value) +
                text(event.takerUserId.value)
        }

        is OrderEnteredBook -> {
            32L + text(event.marketId.value) + text(event.orderId.value) + text(event.userId.value)
        }

        is OrderCancelled -> {
            20L + text(event.marketId.value) + text(event.orderId.value) + text(event.userId.value)
        }

        is MarketOrderTerminated -> {
            88L + text(event.marketId.value) + text(event.orderId.value) + text(event.userId.value)
        }

        is LimitOrderTerminated -> {
            32L + text(event.marketId.value) + text(event.orderId.value)
        }

        is OrderCancelRejected -> {
            12L + text(event.marketId.value) + text(event.orderId.value) + text(event.userId.value) + text(event.reason)
        }
    }

private fun text(value: String): Long = 4L + tradingTextBytes(value)
