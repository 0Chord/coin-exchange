package com.exchange.core.trading.policy

data class PolicyTier(
    val tierId: String,
    val displayName: String,
    val assignable: Boolean,
)
