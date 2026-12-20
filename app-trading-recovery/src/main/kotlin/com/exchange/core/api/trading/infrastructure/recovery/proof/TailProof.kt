package com.exchange.core.api.trading.infrastructure.recovery.proof

data class TailProof(
    val through: Long,
    val terms: List<RecoveryTerm>,
    val chainSha256: String,
    val appliedThrough: Long,
)
