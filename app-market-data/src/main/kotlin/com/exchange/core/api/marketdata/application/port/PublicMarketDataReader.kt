package com.exchange.core.api.marketdata.application.port

import com.exchange.core.api.marketdata.application.model.PublicMarketAccess
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalogRead
import com.exchange.core.api.trading.application.model.market.CandleInterval
import com.exchange.core.api.trading.application.model.market.CandleQueryWindow
import com.exchange.core.api.trading.application.model.market.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult

interface PublicMarketDataReader {
    fun catalog(): PublicMarketCatalogRead

    fun marketAccess(market: String): PublicMarketAccess

    fun orderBook(market: String): PublicOrderBookQueryResult

    fun latestTrade(market: String): LatestSettledTradeQueryResult

    fun candles(
        market: String,
        interval: CandleInterval,
        count: Int,
    ): CandleQueryWindow
}
