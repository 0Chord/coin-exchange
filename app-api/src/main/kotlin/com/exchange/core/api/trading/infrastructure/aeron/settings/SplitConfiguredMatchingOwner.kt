package com.exchange.core.api.trading.infrastructure.aeron.settings

import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingMarketContext

internal data class SplitConfiguredMatchingOwner(
    val lineage: ClusterLineage,
    val ownershipEpoch: Long,
    val markets: List<TradingMarketContext>,
    val target: SplitMatchingTarget? = null,
)
