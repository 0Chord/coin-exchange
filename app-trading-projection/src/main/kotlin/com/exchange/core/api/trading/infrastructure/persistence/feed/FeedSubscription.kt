package com.exchange.core.api.trading.infrastructure.persistence.feed

import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.topology.TradingMarketContext

internal class FeedSubscription(
    val consumerId: String,
    streams: Map<String, MatchingResultStream>,
    contexts: Map<String, TradingMarketContext>,
    val settlementEnabled: Boolean,
) {
    val streams = streams.toMap()
    val contexts = contexts.toMap()
}
