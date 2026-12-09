package com.exchange.core.api.trading.api

import com.exchange.core.api.trading.application.CandleInterval
import com.exchange.core.api.trading.application.CandleQueryResult
import com.exchange.core.api.trading.application.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.OrderQueryCode
import com.exchange.core.api.trading.application.PublicMarketCatalogRead
import com.exchange.core.api.trading.application.PublicMarketDataUseCase
import com.exchange.core.api.trading.application.PublicOrderBookQueryResult
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.dao.DataAccessException
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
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
    @GetMapping("/markets", produces = [MediaType.APPLICATION_JSON_VALUE])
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
                LatestSettledTradeQueryResult(queryFailure(error))
            }
        return ResponseEntity.status(queryStatus(result.code)).body(result)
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
                CandleQueryResult(queryFailure(error))
            }
        return ResponseEntity.status(queryStatus(result.code)).body(result)
    }

    @GetMapping("/markets/{marketId}/order-book", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getOrderBook(
        @PathVariable @NotBlank @Size(max = 256) marketId: String,
    ): ResponseEntity<PublicOrderBookQueryResult> {
        val result = marketData.orderBook(marketId)
        return ResponseEntity.status(queryStatus(result.code)).body(result)
    }
}

internal fun queryFailure(error: RuntimeException): OrderQueryCode =
    when (error) {
        is TransactionException, is DataAccessException -> OrderQueryCode.QUERY_UNAVAILABLE
        else -> throw error
    }

internal fun queryStatus(code: OrderQueryCode): Int =
    when (code) {
        OrderQueryCode.ORDER_FOUND, OrderQueryCode.LATEST_SETTLED_TRADE, OrderQueryCode.NO_SETTLED_TRADE_AS_OF -> 200
        OrderQueryCode.ORDER_LIST_FOUND, OrderQueryCode.CANDLES_FOUND, OrderQueryCode.ORDER_BOOK_FOUND -> 200
        OrderQueryCode.QUERY_CATCHING_UP -> 202
        OrderQueryCode.ORDER_NOT_FOUND_AS_OF -> 404
        OrderQueryCode.QUERY_NOT_READY, OrderQueryCode.QUERY_UNAVAILABLE, OrderQueryCode.QUERY_INCONSISTENT -> 503
    }
