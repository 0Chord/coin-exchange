package com.exchange.core.api.trading.application.model.market

import com.exchange.core.api.trading.application.model.OrderQueryCode

data class PublicOrderBookQueryResult(
    val code: OrderQueryCode,
    val marketId: String? = null,
    val asOfMatchingResultSequence: Long? = null,
    val bids: List<PublicOrderBookLevel>? = null,
    val asks: List<PublicOrderBookLevel>? = null,
)
