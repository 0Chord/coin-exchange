package com.exchange.core.api.marketdata.application

import com.exchange.core.api.marketdata.application.model.PublicMarketAccess
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalogRead
import com.exchange.core.api.trading.application.model.market.CandleInterval
import com.exchange.core.api.trading.application.model.market.CandleQueryWindow
import com.exchange.core.api.trading.application.model.market.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult

/** 공개 HTTP 조회와 WebSocket이 같은 시세 원본을 사용한다. */
interface PublicMarketDataUseCase {
    fun catalog(): PublicMarketCatalogRead

    fun access(market: String): PublicMarketAccess

    fun orderBook(market: String): PublicOrderBookQueryResult

    fun latestTrade(market: String): LatestSettledTradeQueryResult

    fun candles(
        market: String,
        interval: CandleInterval,
        count: Int,
    ): CandleQueryWindow
}
