package com.exchange.core.api.market.application.model

data class PolicyCommandKey(
    val draftId: String,
    val revision: Long,
    val sha256: String,
    val expectedConfigurationVersion: Long,
    val expectedPolicyVersion: Long,
    val kind: String,
)
