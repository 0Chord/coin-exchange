package com.exchange.core.api.trading.application

/** 공개 HTTP 조회와 WebSocket이 같은 시세 원본을 사용한다. */
internal interface PublicMarketDataUseCase {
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

internal class PublicMarketDataUseCaseImpl(
    private val marketAccess: (String) -> PublicMarketAccess,
    private val readBook: (String) -> PublicOrderBookQueryResult,
    private val readLatestTrade: (String) -> LatestSettledTradeQueryResult,
    private val readCandles: (String, CandleInterval, Int) -> CandleQueryWindow,
    private val readCatalog: () -> PublicMarketCatalogRead = { PublicMarketCatalogRead.Unavailable(OrderQueryCode.QUERY_NOT_READY) },
) : PublicMarketDataUseCase {
    override fun catalog(): PublicMarketCatalogRead = readCatalog()

    override fun access(market: String): PublicMarketAccess = marketAccess(market)

    override fun orderBook(market: String): PublicOrderBookQueryResult {
        requireOrderQueryText(market)
        return readBook(market)
    }

    override fun latestTrade(market: String): LatestSettledTradeQueryResult {
        requireOrderQueryText(market)
        return readLatestTrade(market)
    }

    override fun candles(
        market: String,
        interval: CandleInterval,
        count: Int,
    ): CandleQueryWindow {
        requireOrderQueryText(market)
        return readCandles(market, interval, count)
    }
}
