package com.exchange.core.trading.funding.state

internal class BoundedMarketProgress {
    var lastAssigned = 0L
    var executedThrough = 0L
    var activeCount = 0
    val pending = ArrayDeque<BoundedLiveOrder>()
}
