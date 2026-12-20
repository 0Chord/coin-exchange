package com.exchange.core.api.trading.application.model.market

import com.exchange.core.api.trading.application.model.OrderQueryCode

data class LatestSettledTradeQueryResult(
    val code: OrderQueryCode,
    val marketId: String? = null,
    val asOfSettlementResultSequence: Long? = null,
    val trade: LatestSettledTrade? = null,
)
