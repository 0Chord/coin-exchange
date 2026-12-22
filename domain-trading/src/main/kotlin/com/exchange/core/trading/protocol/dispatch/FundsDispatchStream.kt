package com.exchange.core.trading.protocol.dispatch

import com.exchange.core.common.MarketId
import com.exchange.core.trading.request.topology.ClusterLineage

data class FundsDispatchStream(
    val fundsLineage: ClusterLineage,
    val matchingLineage: ClusterLineage,
    val marketId: MarketId,
    val ownershipEpoch: Long,
    val configurationVersion: Long,
) {
    val direction: FundsDispatchDirection get() = FundsDispatchDirection.FUNDS_TO_MATCHING

    init {
        require(fundsLineage != matchingLineage && ownershipEpoch > 0 && configurationVersion > 0)
    }
}
