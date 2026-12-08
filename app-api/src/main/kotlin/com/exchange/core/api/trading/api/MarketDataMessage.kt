package com.exchange.core.api.trading.api

import com.exchange.core.api.trading.application.CandleInterval
import com.exchange.core.api.trading.application.CandleQueryWindow
import com.exchange.core.api.trading.application.OrderQueryCode
import com.exchange.core.api.trading.application.PublicOrderBookLevel
import com.exchange.core.api.trading.application.PublicOrderBookQueryResult
import tools.jackson.databind.JsonNode

internal enum class MarketDataTopic(
    val code: String,
) {
    ORDER_BOOK("orderBook"),
    CANDLES("candles"),
}

internal data class MarketDataSubscription(
    val id: String,
    val marketId: String,
    val topics: Set<MarketDataTopic>,
    val interval: CandleInterval?,
) {
    companion object {
        fun read(
            request: JsonNode,
            markets: Set<String>,
        ): MarketDataSubscription? {
            val id = request.subscriptionId() ?: return null
            if (request.fieldText("op") != "replaceSubscription") return null
            val market = request.fieldText("marketId") ?: return null
            if (market != "BTC-USDT" || market !in markets) return null
            val requestedTopics = request.path("topics")
            if (!requestedTopics.isArray || requestedTopics.size() !in 1..MarketDataTopic.entries.size) return null

            val topics = mutableSetOf<MarketDataTopic>()
            for (entry in requestedTopics) {
                val topic = MarketDataTopic.entries.firstOrNull { entry.isString && entry.asString() == it.code } ?: return null
                if (!topics.add(topic)) return null
            }
            val interval =
                if (MarketDataTopic.CANDLES in topics) {
                    CandleInterval.entries.firstOrNull { it.code == request.fieldText("interval") } ?: return null
                } else {
                    null
                }
            return MarketDataSubscription(id, market, topics, interval)
        }
    }
}

internal fun JsonNode.subscriptionId(): String? = fieldText("subscriptionId")?.takeIf { it.length in 1..64 && !it.isBlank() }

private fun JsonNode.fieldText(name: String): String? = path(name).takeIf(JsonNode::isString)?.asString()

/** 공유 조회 결과다. 송신 시에만 연결별 구독 ID를 붙인다. */
internal sealed interface MarketDataUpdate {
    fun fields(): Map<String, Any>

    data class Status(
        val state: String,
    ) : MarketDataUpdate {
        override fun fields(): Map<String, Any> = mapOf("type" to "status", "state" to state)
    }

    data class Snapshot(
        val state: String,
        val values: Map<String, Any>,
    ) : MarketDataUpdate {
        override fun fields(): Map<String, Any> = mapOf("type" to "snapshot", "state" to state) + values
    }

    companion object {
        val unavailable = Status("unavailable")

        fun orderBook(book: PublicOrderBookQueryResult): MarketDataUpdate =
            if (book.code == OrderQueryCode.ORDER_BOOK_FOUND) {
                Snapshot(
                    "ready",
                    mapOf(
                        "asOfMatchingResultSequence" to checkNotNull(book.asOfMatchingResultSequence).toString(),
                        "bids" to checkNotNull(book.bids).map(::level),
                        "asks" to checkNotNull(book.asks).map(::level),
                    ),
                )
            } else {
                status(book.code)
            }

        fun candles(window: CandleQueryWindow): MarketDataUpdate {
            val result = window.result
            if (result.code != OrderQueryCode.CANDLES_FOUND) return status(result.code)
            val projected = checkNotNull(result.asOfSettlementResultSequence)
            val source = checkNotNull(result.sourceSettlementResultSequence)
            return Snapshot(
                if (projected < source) "lagging" else "ready",
                mapOf(
                    "interval" to checkNotNull(result.interval),
                    "from" to window.from.toString(),
                    "to" to window.to.toString(),
                    "asOfSettlementResultSequence" to projected.toString(),
                    "sourceSettlementResultSequence" to source.toString(),
                    "candles" to
                        checkNotNull(result.candles).map { candle ->
                            mapOf(
                                "startedAt" to candle.startedAt.toString(),
                                "open" to candle.open.toString(),
                                "high" to candle.high.toString(),
                                "low" to candle.low.toString(),
                                "close" to candle.close.toString(),
                                "volume" to candle.volume,
                            )
                        },
                ),
            )
        }

        private fun level(level: PublicOrderBookLevel): Map<String, String> =
            mapOf("price" to level.price.toString(), "quantity" to level.quantity)

        private fun status(code: OrderQueryCode): Status =
            when (code) {
                OrderQueryCode.QUERY_NOT_READY, OrderQueryCode.QUERY_CATCHING_UP -> Status("notReady")
                OrderQueryCode.QUERY_UNAVAILABLE -> unavailable
                OrderQueryCode.QUERY_INCONSISTENT -> Status("inconsistent")
                else -> error("구독에서 처리할 수 없는 조회 결과입니다: $code")
            }
    }
}
