package com.exchange.core.marketdata.book

data class PublicOrderBookSnapshot(
    val asOfMatchingResultSequence: Long,
    val bids: List<PublicOrderBookLevel>,
    val asks: List<PublicOrderBookLevel>,
)
