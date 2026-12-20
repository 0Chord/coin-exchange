package com.exchange.core.trading.policy

import com.exchange.core.common.UserId

data class PolicyMemberChange(
    val userId: UserId,
    val expectedRevision: Long,
    val tierId: String?,
)
