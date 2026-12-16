package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.api.trading.infrastructure.aeron.archive.ArchiveSettlement
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope

internal class MarketProjectionHead {
    var matched = 0L
    var settled = 0L
    val results = ArrayDeque<MatchingResultEnvelope>()
    val settlements = ArrayDeque<ArchiveSettlement>()
}
