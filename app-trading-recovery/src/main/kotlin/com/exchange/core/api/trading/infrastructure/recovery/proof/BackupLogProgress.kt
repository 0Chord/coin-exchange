package com.exchange.core.api.trading.infrastructure.recovery.proof

data class BackupLogProgress(
    val recordingId: Long,
    val position: Long,
)
