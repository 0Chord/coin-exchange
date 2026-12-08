package com.exchange.core.api.trading.application

/** 공개 HTTP 조회와 WebSocket이 같은 시세 원본을 사용한다. */
internal interface PublicMarketDataUseCase {
    fun validateMarket(market: String)

    fun orderBook(market: String): PublicOrderBookQueryResult

    fun latestTrade(market: String): LatestSettledTradeQueryResult

    fun candles(
        market: String,
        interval: CandleInterval,
        count: Int,
    ): CandleQueryWindow
}

internal class PublicMarketDataUseCaseImpl(
    private val namespace: OrderQueryNamespace,
    private val readBook: (String) -> PublicOrderBookQueryResult,
    private val readLatestTrade: (String) -> LatestSettledTradeQueryResult,
    private val readCandles: (String, CandleInterval, Int) -> CandleQueryWindow,
) : PublicMarketDataUseCase {
    override fun validateMarket(market: String) = namespace.validateMarket(market)

    override fun orderBook(market: String): PublicOrderBookQueryResult = readBook(market)

    override fun latestTrade(market: String): LatestSettledTradeQueryResult = readLatestTrade(market)

    override fun candles(
        market: String,
        interval: CandleInterval,
        count: Int,
    ): CandleQueryWindow = readCandles(market, interval, count)
}
