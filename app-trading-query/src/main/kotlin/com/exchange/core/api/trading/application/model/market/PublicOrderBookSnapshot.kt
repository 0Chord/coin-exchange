package com.exchange.core.api.trading.application.model.market

data class PublicOrderBookSnapshot(
    val asOfMatchingResultSequence: Long,
    val bids: List<PublicOrderBookLevel>,
    val asks: List<PublicOrderBookLevel>,
)
