package com.exchange.core.api.marketdata.infrastructure.redis

import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.market.Candle
import com.exchange.core.api.trading.application.model.market.CandleInterval
import com.exchange.core.api.trading.application.model.market.CandleQueryWindow
import com.exchange.core.api.trading.application.model.market.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.model.market.PublicOrderBook
import com.exchange.core.api.trading.application.model.market.PublicOrderBookLevel
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult
import java.time.DateTimeException
import java.time.Instant

internal object MarketSnapshotValidator {
    private val SOURCE_STATUS_CODES =
        setOf(
            OrderQueryCode.QUERY_NOT_READY,
            OrderQueryCode.QUERY_CATCHING_UP,
            OrderQueryCode.QUERY_UNAVAILABLE,
            OrderQueryCode.QUERY_INCONSISTENT,
        )

    fun validBook(
        market: String,
        book: PublicOrderBookQueryResult,
    ): Boolean {
        if (book.code in SOURCE_STATUS_CODES) {
            return book.bids == null && book.asks == null && book.asOfMatchingResultSequence == null &&
                (book.marketId == null || book.marketId == market)
        }
        if (book.code != OrderQueryCode.ORDER_BOOK_FOUND || book.marketId != market) return false
        val through = book.asOfMatchingResultSequence ?: return false
        val bids = book.bids ?: return false
        val asks = book.asks ?: return false
        if (through < 0 || (through == 0L && (bids.isNotEmpty() || asks.isNotEmpty()))) return false
        if (!validLevels(bids, descending = true) || !validLevels(asks, descending = false)) return false
        return bids.isEmpty() || asks.isEmpty() || bids.first().price < asks.first().price
    }

    private fun validLevels(
        levels: List<PublicOrderBookLevel?>,
        descending: Boolean,
    ): Boolean {
        if (levels.size > PublicOrderBook.DEPTH) return false
        var previous: Long? = null
        for (level in levels) {
            if (level == null || level.price <= 0) return false
            if (previous != null) {
                if (descending && level.price >= previous) return false
                if (!descending && level.price <= previous) return false
            }
            val quantity = level.quantity
            if (quantity.isEmpty() || quantity.first() !in '1'..'9' || quantity.any { it !in '0'..'9' }) return false
            previous = level.price
        }
        return true
    }

    fun validTrade(
        market: String,
        result: LatestSettledTradeQueryResult,
    ): Boolean {
        if (result.code in SOURCE_STATUS_CODES) {
            return result.trade == null && result.asOfSettlementResultSequence == null &&
                (result.marketId == null || result.marketId == market)
        }
        val through = result.asOfSettlementResultSequence ?: return false
        if (result.marketId != market || through < 0) return false
        if (result.code == OrderQueryCode.NO_SETTLED_TRADE_AS_OF) return result.trade == null
        val trade = result.trade ?: return false
        return result.code == OrderQueryCode.LATEST_SETTLED_TRADE && through > 0 && trade.price > 0 && trade.quantity > 0
    }

    fun validCandleWindow(
        market: String,
        interval: CandleInterval,
        window: CandleQueryWindow,
    ): Boolean {
        val validRange =
            try {
                window.to == interval.start(window.to) &&
                    window.from == interval.shift(window.to, -RedisMarketDataCache.CANDLE_HISTORY_COUNT.toLong())
            } catch (_: DateTimeException) {
                false
            }
        if (!validRange) return false

        val result = window.result
        if (result.from != null || result.to != null ||
            (result.marketId != null && result.marketId != market) ||
            (result.interval != null && result.interval != interval.code)
        ) {
            return false
        }
        val projected = result.asOfSettlementResultSequence
        val source = result.sourceSettlementResultSequence
        val hasIdentity = result.marketId == market && result.interval == interval.code
        val validProgress = hasIdentity && projected != null && projected >= 0 && source != null && source >= projected
        if (result.code in SOURCE_STATUS_CODES) {
            val withoutProgress = result.code != OrderQueryCode.QUERY_CATCHING_UP && projected == null && source == null
            return result.candles == null && (withoutProgress || validProgress)
        }

        val candles: List<Candle?> = result.candles ?: return false
        if (result.code != OrderQueryCode.CANDLES_FOUND || !validProgress || candles.size > RedisMarketDataCache.CANDLE_HISTORY_COUNT) {
            return false
        }
        return validCandles(window, interval, candles)
    }

    private fun validCandles(
        window: CandleQueryWindow,
        interval: CandleInterval,
        candles: List<Candle?>,
    ): Boolean {
        var previousStart: Instant? = null
        for (candle in candles) {
            if (candle == null) return false
            val start = candle.startedAt
            if (start < window.from || start >= window.to || start != interval.start(start) ||
                (previousStart != null && start <= previousStart)
            ) {
                return false
            }
            if (candle.low <= 0 || candle.open !in candle.low..candle.high || candle.close !in candle.low..candle.high ||
                candle.volume.length !in 1..38 || candle.volume.first() !in '1'..'9' || candle.volume.any { it !in '0'..'9' }
            ) {
                return false
            }
            previousStart = start
        }
        return true
    }
}
