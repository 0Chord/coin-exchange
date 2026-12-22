package com.exchange.core.trading.policy

import com.exchange.core.common.UserId

data class PolicyMember(
    val userId: UserId,
    val revision: Long,
    val tierId: String?,
)
