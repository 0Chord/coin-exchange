package com.exchange.core.trading.policy

data class TradingPolicyChange(
    val lineage: String,
    val changeSeq: Long,
    val changeId: String,
    val previousHash: String,
    val expectedConfigurationVersion: Long,
    val expectedPolicyVersion: Long,
    val release: TradingPolicyRelease?,
    val members: List<PolicyMemberChange> = emptyList(),
    val addedMarkets: List<PolicyAssignment> = emptyList(),
)
