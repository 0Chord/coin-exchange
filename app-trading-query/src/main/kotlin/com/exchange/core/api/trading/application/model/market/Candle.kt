package com.exchange.core.api.trading.application.model.market

import java.time.Instant

data class Candle(
    val startedAt: Instant,
    val open: Long,
    val high: Long,
    val low: Long,
    val close: Long,
    val volume: String,
)
