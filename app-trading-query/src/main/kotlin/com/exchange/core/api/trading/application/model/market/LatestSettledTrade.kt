package com.exchange.core.api.trading.application.model.market

import java.time.Instant

data class LatestSettledTrade(
    val price: Long,
    val quantity: Long,
    val settledAt: Instant,
)
