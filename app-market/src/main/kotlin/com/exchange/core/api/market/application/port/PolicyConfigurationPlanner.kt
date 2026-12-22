package com.exchange.core.api.market.application.port

import com.exchange.core.api.market.application.model.PolicyConfiguration
import com.exchange.core.trading.policy.TradingPolicyChange

fun interface PolicyConfigurationPlanner {
    fun maxMemberCount(): Int = 4096

    fun maxIdentifierBytes(): Int = 256

    fun plan(
        applied: List<TradingPolicyChange>,
        candidate: TradingPolicyChange?,
    ): PolicyConfiguration
}
