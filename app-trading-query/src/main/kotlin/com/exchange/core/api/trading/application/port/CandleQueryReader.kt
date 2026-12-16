package com.exchange.core.api.trading.application.port

import com.exchange.core.api.trading.application.model.market.CandleInterval
import com.exchange.core.api.trading.application.model.market.CandleQueryResult
import java.time.Instant

interface CandleQueryReader {
    fun read(
        marketId: String,
        interval: CandleInterval,
        from: Instant,
        until: Instant,
        count: Int,
    ): CandleQueryResult
}
