package com.exchange.core.api.marketdata.infrastructure.query

import com.exchange.core.api.marketdata.application.model.PublicMarketAccess
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalogRead
import com.exchange.core.api.marketdata.application.port.PublicMarketDataReader
import com.exchange.core.api.trading.application.CandleQueryUseCase
import com.exchange.core.api.trading.application.OrderQueryUseCase
import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.market.CandleInterval
import com.exchange.core.api.trading.application.model.market.CandleQueryWindow
import com.exchange.core.api.trading.application.model.market.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace

class ProjectedMarketDataReader(
    private val orders: OrderQueryUseCase,
    private val candleQuery: CandleQueryUseCase,
    private val namespace: OrderQueryNamespace,
) : PublicMarketDataReader {
    override fun catalog(): PublicMarketCatalogRead = PublicMarketCatalogRead.Unavailable(OrderQueryCode.QUERY_NOT_READY)

    override fun marketAccess(market: String): PublicMarketAccess =
        if (market in namespace.markets) PublicMarketAccess.ACTIVE else PublicMarketAccess.UNKNOWN

    override fun orderBook(market: String): PublicOrderBookQueryResult = orders.getOrderBook(market)

    override fun latestTrade(market: String): LatestSettledTradeQueryResult {
        require(market in namespace.markets) { "unsupported query market" }
        return orders.getLatestSettledTrade(market)
    }

    override fun candles(
        market: String,
        interval: CandleInterval,
        count: Int,
    ): CandleQueryWindow {
        require(market in namespace.markets) { "unsupported query market" }
        return candleQuery.get(market, interval, count)
    }
}
