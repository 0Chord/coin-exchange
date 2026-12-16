package com.exchange.core.api.trading.application.port

import com.exchange.core.api.trading.application.model.market.CandleQueryResult
import com.exchange.core.marketdata.candle.CandleInterval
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
