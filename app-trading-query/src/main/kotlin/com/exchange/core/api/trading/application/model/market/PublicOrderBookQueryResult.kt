package com.exchange.core.api.trading.application.model.market

import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.marketdata.book.PublicOrderBookLevel

data class PublicOrderBookQueryResult(
    val code: OrderQueryCode,
    val marketId: String? = null,
    val asOfMatchingResultSequence: Long? = null,
    val bids: List<PublicOrderBookLevel>? = null,
    val asks: List<PublicOrderBookLevel>? = null,
)
