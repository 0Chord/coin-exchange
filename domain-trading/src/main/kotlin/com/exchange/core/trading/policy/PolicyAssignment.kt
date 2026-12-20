package com.exchange.core.trading.policy

import com.exchange.core.common.MarketId

data class PolicyAssignment(
    val marketId: MarketId,
    val ordinal: Int,
    val matchingLineage: String,
    val ownershipEpoch: Long,
)
