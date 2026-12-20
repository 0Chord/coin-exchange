package com.exchange.core.api.trading.application.model.market

import java.time.Instant

data class CandleQueryWindow(
    val from: Instant,
    val to: Instant,
    val result: CandleQueryResult,
)
