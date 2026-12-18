package com.exchange.core.trading.policy

data class PolicySnapshot(
    val release: TradingPolicyRelease?,
    val members: List<PolicyMember>,
    val decision: PolicyDecision?,
    val pending: PolicyPreparation?,
    val appliedAt: Long,
    val legacyThrough: Long,
)
