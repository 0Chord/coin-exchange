package com.exchange.core.trading.history

import com.exchange.core.common.MarketId

data class BoundedMarketExecutionProgress(
    val marketId: MarketId,
    val lastAssigned: Long,
    val executedThrough: Long,
    val dispatchIssued: Long? = null,
    val settledResultThrough: Long? = null,
    val settledDispatchThrough: Long? = settledResultThrough,
)
