package com.exchange.core.trading.policy

data class PolicyDecision(
    val changeSeq: Long,
    val changeId: String,
    val commandHash: String,
    val outcome: PolicyOutcome,
    val logPosition: Long,
    val configurationVersion: Long,
    val policyVersion: Long,
    val reason: String? = null,
)
