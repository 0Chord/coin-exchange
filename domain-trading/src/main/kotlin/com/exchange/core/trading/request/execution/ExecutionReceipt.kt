package com.exchange.core.trading.request.execution

import com.exchange.core.common.MarketId

data class ExecutionReceipt(
    val admissionSequence: Long,
    val marketAdmissionSequence: Long,
    val marketId: MarketId,
    val lastEngineSequence: Long,
    val fillCount: Int,
    val resting: Boolean,
)
