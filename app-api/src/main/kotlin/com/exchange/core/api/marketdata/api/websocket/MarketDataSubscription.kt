package com.exchange.core.api.marketdata.api.websocket

import com.exchange.core.api.trading.application.model.market.CandleInterval
import tools.jackson.databind.JsonNode

internal data class MarketDataSubscription(
    val id: String,
    val marketId: String,
    val topics: Set<MarketDataTopic>,
    val interval: CandleInterval?,
) {
    companion object {
        fun subscriptionId(request: JsonNode): String? =
            fieldText(request, "subscriptionId")?.takeIf { it.length in 1..64 && it.isNotBlank() }

        private fun fieldText(
            request: JsonNode,
            name: String,
        ): String? = request.path(name).takeIf(JsonNode::isString)?.asString()

        fun read(request: JsonNode): MarketDataSubscription? {
            val id = subscriptionId(request) ?: return null
            if (fieldText(request, "op") != "replaceSubscription") return null
            val market = fieldText(request, "marketId") ?: return null
            if (market.isBlank() || market.length > 256 || market.any { Character.isISOControl(it) }) return null
            val requestedTopics = request.path("topics")
            if (!requestedTopics.isArray || requestedTopics.size() !in 1..MarketDataTopic.entries.size) return null

            val topics = mutableSetOf<MarketDataTopic>()
            for (entry in requestedTopics) {
                val topic = MarketDataTopic.entries.firstOrNull { entry.isString && entry.asString() == it.code } ?: return null
                if (!topics.add(topic)) return null
            }
            val interval =
                if (MarketDataTopic.CANDLES in topics) {
                    CandleInterval.entries.firstOrNull { it.code == fieldText(request, "interval") } ?: return null
                } else {
                    null
                }
            return MarketDataSubscription(id, market, topics, interval)
        }
    }
}
