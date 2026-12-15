package com.exchange.core.trading.protocol.result

import com.exchange.core.common.MarketId
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.tradingTextBytes

data class MatchingResultStream(
    val matchingLineage: ClusterLineage,
    val fundsLineage: ClusterLineage,
    val marketId: MarketId,
    val ownershipEpoch: Long,
    val configurationVersion: Long,
) {
    val direction: MatchingResultDirection get() = MatchingResultDirection.MATCHING_TO_FUNDS

    init {
        require(matchingLineage != fundsLineage && ownershipEpoch > 0 && configurationVersion > 0)
    }

    @Volatile private var cachedFixedResultTextBytes = 0L

    internal fun fixedResultTextBytes(): Long {
        val cached = cachedFixedResultTextBytes
        if (cached != 0L) return cached
        val marketBytes = tradingTextBytes(marketId.value)
        val bytes =
            2L * (Int.SIZE_BYTES.toLong() + marketBytes) + 9L +
                decimalWidth(matchingLineage.high) + decimalWidth(matchingLineage.low) +
                decimalWidth(fundsLineage.high) + decimalWidth(fundsLineage.low) +
                decimalWidth(ownershipEpoch) + decimalWidth(configurationVersion)
        cachedFixedResultTextBytes = bytes
        return bytes
    }
}

internal fun decimalWidth(value: Long): Int {
    var remaining = if (value > 0L) -value else value
    var width = if (value < 0L) 2 else 1
    while (remaining <= -10L) {
        remaining /= 10L
        width++
    }
    return width
}
