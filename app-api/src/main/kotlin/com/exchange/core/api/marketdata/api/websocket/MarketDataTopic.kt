package com.exchange.core.api.marketdata.api.websocket

internal enum class MarketDataTopic(
    val code: String,
) {
    ORDER_BOOK("orderBook"),
    CANDLES("candles"),
}
