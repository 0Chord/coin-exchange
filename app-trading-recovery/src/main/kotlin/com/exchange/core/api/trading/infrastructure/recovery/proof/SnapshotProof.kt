package com.exchange.core.api.trading.infrastructure.recovery.proof

data class SnapshotProof(
    val entry: BackupRecordingEntry,
    val streamSha256: String,
)
