package com.exchange.core.trading.history

import com.exchange.core.trading.request.execution.TradingLifecycle

data class BoundedTradingProgress(
    val lifecycle: TradingLifecycle,
    val lastAdmissionSequence: Long,
    val markets: List<BoundedMarketExecutionProgress>,
)
