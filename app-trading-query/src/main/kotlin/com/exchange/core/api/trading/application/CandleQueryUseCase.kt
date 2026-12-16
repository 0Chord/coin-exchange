package com.exchange.core.api.trading.application

import com.exchange.core.api.trading.application.model.market.CandleInterval
import com.exchange.core.api.trading.application.model.market.CandleQueryWindow

interface CandleQueryUseCase {
    fun get(
        marketId: String,
        interval: CandleInterval,
        count: Int,
    ): CandleQueryWindow
}
