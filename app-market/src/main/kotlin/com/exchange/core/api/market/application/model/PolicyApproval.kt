package com.exchange.core.api.market.application.model

data class PolicyApproval(
    val draftId: String,
    val revision: Long,
    val sha256: String,
)
