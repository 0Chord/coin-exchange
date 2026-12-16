package com.exchange.core.api.trading.infrastructure.recovery.gate

data class SplitRemoteRecoveryProgress(
    val admissions: Long = 0,
    val results: Long = 0,
    val settlements: Long = 0,
    val ledger: Long = 0,
) {
    init {
        require(admissions >= 0 && results >= 0 && settlements in 0..results && ledger >= 0)
    }
}
