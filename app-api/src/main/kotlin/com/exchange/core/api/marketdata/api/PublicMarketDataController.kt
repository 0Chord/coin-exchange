package com.exchange.core.api.marketdata.api

import com.exchange.core.api.common.TradingQueryHttp
import com.exchange.core.api.marketdata.application.PublicMarketDataUseCase
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalogRead
import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.market.CandleQueryResult
import com.exchange.core.api.trading.application.model.market.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult
import com.exchange.core.marketdata.candle.CandleInterval
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/trading/v3")
internal class PublicMarketDataController(
    private val marketData: PublicMarketDataUseCase,
) {
    @GetMapping("/markets", produces = [MediaType.APPLICATION_JSON_VALUE, "application/vnd.exchange.trading-policy.v1+json"])
    fun getMarkets(): ResponseEntity<Any> =
        when (val result = marketData.catalog()) {
            is PublicMarketCatalogRead.Ready -> {
                ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result.catalog)
            }

            is PublicMarketCatalogRead.Unavailable -> {
                ResponseEntity.status(503).cacheControl(CacheControl.noStore()).body(mapOf("code" to result.code))
            }
        }

    @GetMapping("/markets/{marketId}/trades/latest", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getLatestSettledTrade(
        @PathVariable @NotBlank @Size(max = 256) marketId: String,
    ): ResponseEntity<LatestSettledTradeQueryResult> {
        val result =
            try {
                marketData.latestTrade(marketId)
            } catch (error: RuntimeException) {
                LatestSettledTradeQueryResult(TradingQueryHttp.failure(error))
            }
        return ResponseEntity.status(TradingQueryHttp.status(result.code)).body(result)
    }

    @GetMapping("/markets/{marketId}/candles", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getCandles(
        @PathVariable @NotBlank @Size(max = 256) marketId: String,
        @RequestParam(required = false) interval: String?,
        @RequestParam(required = false) count: String?,
    ): ResponseEntity<CandleQueryResult> {
        val intervalCode = interval ?: "1m"
        val candleInterval =
            CandleInterval.entries.firstOrNull { it.code == intervalCode } ?: throw IllegalArgumentException("unsupported candle interval")
        val pageSize = if (count == null) 60 else requireNotNull(count.toIntOrNull()) { "invalid candle count" }
        require(pageSize in 1..200) { "invalid candle count" }
        val result =
            try {
                val window = marketData.candles(marketId, candleInterval, pageSize)
                if (window.result.code == OrderQueryCode.CANDLES_FOUND) {
                    window.result.copy(from = window.from, to = window.to)
                } else {
                    window.result
                }
            } catch (error: RuntimeException) {
                CandleQueryResult(TradingQueryHttp.failure(error))
            }
        return ResponseEntity.status(TradingQueryHttp.status(result.code)).body(result)
    }

    @GetMapping("/markets/{marketId}/order-book", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getOrderBook(
        @PathVariable @NotBlank @Size(max = 256) marketId: String,
    ): ResponseEntity<PublicOrderBookQueryResult> {
        val result = marketData.orderBook(marketId)
        return ResponseEntity.status(TradingQueryHttp.status(result.code)).body(result)
    }
}
