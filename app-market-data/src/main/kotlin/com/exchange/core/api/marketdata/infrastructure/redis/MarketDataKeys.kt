package com.exchange.core.api.marketdata.infrastructure.redis

import com.exchange.core.api.trading.application.model.market.CandleInterval
import com.exchange.core.trading.request.topology.ClusterLineage

internal class MarketDataKeys(
    lineage: ClusterLineage,
) {
    val prefix = "exchange:market-data:v1:${lineage.high}:${lineage.low}"
    val catalogKey = "$prefix:active-catalog"

    fun progress(version: String) = "$prefix:generation:$version:progress"

    fun key(
        market: String,
        channel: String,
        version: String?,
    ) = if (version == null) "$prefix:$market:$channel" else "$prefix:generation:$version:$market:$channel"

    fun candlesChannel(interval: CandleInterval) = "candles:v2:${interval.code}"
}
