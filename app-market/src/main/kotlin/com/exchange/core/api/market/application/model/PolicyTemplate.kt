package com.exchange.core.api.market.application.model

import com.exchange.core.trading.policy.TradingPolicyRelease

data class PolicyTemplate(
    val release: TradingPolicyRelease,
)
