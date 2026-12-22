package com.exchange.core.api.market.application.port

import com.exchange.core.trading.policy.PolicyDecision
import com.exchange.core.trading.policy.TradingPolicyChange

fun interface PolicyDelivery {
    fun deliver(
        change: TradingPolicyChange,
        abort: Boolean,
    ): PolicyDecision?
}
