package com.exchange.core.api.trading.application.model.market

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle

data class LatestSettledTradeSnapshot(
    val lifecycle: OrderQueryLifecycle,
    val settlementThrough: Long?,
    val trade: LatestSettledTrade?,
)
