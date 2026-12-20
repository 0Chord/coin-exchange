package com.exchange.core.api.market.infrastructure.persistence

import com.exchange.core.trading.policy.TradingPolicyChange

internal data class PolicyLease(
    val change: TradingPolicyChange,
    val hash: String,
    val attempt: Long,
    val abort: Boolean,
)
