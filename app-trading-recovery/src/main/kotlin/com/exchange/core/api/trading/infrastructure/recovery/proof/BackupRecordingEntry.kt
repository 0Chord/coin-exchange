package com.exchange.core.api.trading.infrastructure.recovery.proof

data class BackupRecordingEntry(
    val recordingId: Long,
    val leadershipTermId: Long,
    val termBaseLogPosition: Long,
    val logPosition: Long,
    val timestamp: Long,
    val serviceId: Int,
    val type: Int,
)
