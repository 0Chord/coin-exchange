package com.exchange.core.api.market.application.model

import com.exchange.core.trading.policy.PolicyAssignment
import com.exchange.core.trading.policy.PolicyMemberChange
import com.exchange.core.trading.policy.TradingPolicyRelease

data class PolicyDraft(
    val expectedRevision: Long,
    val expectedConfigurationVersion: Long,
    val expectedPolicyVersion: Long,
    val reason: String,
    val release: TradingPolicyRelease?,
    val members: List<PolicyMemberChange> = emptyList(),
    val addedMarkets: List<PolicyAssignment> = emptyList(),
)
