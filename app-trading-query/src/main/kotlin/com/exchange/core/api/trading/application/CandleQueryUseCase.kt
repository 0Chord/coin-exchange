package com.exchange.core.api.trading.application

import com.exchange.core.api.trading.application.model.market.CandleQueryWindow
import com.exchange.core.marketdata.candle.CandleInterval

interface CandleQueryUseCase {
    fun get(
        marketId: String,
        interval: CandleInterval,
        count: Int,
    ): CandleQueryWindow
}
