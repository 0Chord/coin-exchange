package com.exchange.core.api.market.application.model

import com.exchange.core.trading.policy.TradingPolicyRelease

data class AppliedPolicy(
    val release: TradingPolicyRelease,
    val memberRevision: Long,
    val tierId: String?,
    val changeSeq: Long,
    val logPosition: Long,
    val lineage: String,
    val commandHash: String,
)
