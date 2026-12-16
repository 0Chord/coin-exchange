package com.exchange.core.api.marketdata.application

import com.exchange.core.api.marketdata.application.model.PublicMarketAccess
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalogRead
import com.exchange.core.api.marketdata.application.port.PublicMarketDataReader
import com.exchange.core.api.trading.application.model.market.CandleInterval
import com.exchange.core.api.trading.application.model.market.CandleQueryWindow
import com.exchange.core.api.trading.application.model.market.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult
import com.exchange.core.api.trading.application.model.requireOrderQueryText

class PublicMarketDataUseCaseImpl(
    private val reader: PublicMarketDataReader,
) : PublicMarketDataUseCase {
    override fun catalog(): PublicMarketCatalogRead = reader.catalog()

    override fun access(market: String): PublicMarketAccess = reader.marketAccess(market)

    override fun orderBook(market: String): PublicOrderBookQueryResult {
        requireOrderQueryText(market)
        return reader.orderBook(market)
    }

    override fun latestTrade(market: String): LatestSettledTradeQueryResult {
        requireOrderQueryText(market)
        return reader.latestTrade(market)
    }

    override fun candles(
        market: String,
        interval: CandleInterval,
        count: Int,
    ): CandleQueryWindow {
        requireOrderQueryText(market)
        return reader.candles(market, interval, count)
    }
}
