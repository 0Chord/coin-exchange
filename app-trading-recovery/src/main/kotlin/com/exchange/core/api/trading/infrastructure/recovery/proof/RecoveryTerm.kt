package com.exchange.core.api.trading.infrastructure.recovery.proof

data class RecoveryTerm(
    val recordingId: Long,
    val leadershipTermId: Long,
    val basePosition: Long,
    val timestamp: Long,
)
