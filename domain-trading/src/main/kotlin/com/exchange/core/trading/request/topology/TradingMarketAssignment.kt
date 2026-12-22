package com.exchange.core.trading.request.topology

import com.exchange.core.common.MarketId

/** 최초 고정 배치다. 리더 교체로 세대나 업무 이력 식별자를 다시 발급하지 않는다. */
data class TradingMarketAssignment(
    val marketId: MarketId,
    val matchingLineage: ClusterLineage,
    val ownershipEpoch: Long,
) {
    init {
        require(ownershipEpoch > 0) { "ownership epoch must be positive" }
    }
}
