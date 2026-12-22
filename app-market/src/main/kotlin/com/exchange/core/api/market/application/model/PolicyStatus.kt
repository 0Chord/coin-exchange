package com.exchange.core.api.market.application.model

data class PolicyStatus(
    val changeId: String,
    val kind: String,
    val stage: String,
    val expectedConfigurationVersion: Long,
    val expectedPolicyVersion: Long,
    val targetPolicyVersion: Long?,
    val configurationVersion: Long?,
    val policyVersion: Long?,
    val changeSeq: Long,
    val commandHash: String,
    val logPosition: Long?,
    val publicSeq: Long?,
    val attempts: Long,
    val abortRequested: Boolean,
    val reason: String?,
)
