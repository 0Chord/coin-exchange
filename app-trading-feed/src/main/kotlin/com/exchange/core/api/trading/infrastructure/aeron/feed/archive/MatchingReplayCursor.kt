package com.exchange.core.api.trading.infrastructure.aeron.feed.archive

import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveProjection
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveRead
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole

internal class MatchingReplayCursor(
    configuration: SplitTradingConfiguration,
    lineage: ClusterLineage,
    val markets: Set<String>,
    val source: SplitArchiveSource,
) {
    private val settings = configuration.forMatching(lineage)
    var projection = SplitArchiveProjection(TradingServiceRole.MATCHING, settings)
    var read = SplitArchiveRead(0, false)
    var origin: String? = null
    var leaderUnavailable = false

    fun rewind() {
        projection = SplitArchiveProjection(TradingServiceRole.MATCHING, settings)
        read = SplitArchiveRead(0, false)
        origin = null
        leaderUnavailable = false
    }
}
