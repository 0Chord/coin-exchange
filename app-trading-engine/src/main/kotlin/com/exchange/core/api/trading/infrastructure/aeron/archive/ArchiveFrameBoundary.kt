package com.exchange.core.api.trading.infrastructure.aeron.archive

import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedClusterFrame

internal data class ArchiveFrameBoundary(
    val start: Long,
    val frame: RecordedClusterFrame,
    val controlBytes: ByteArray?,
)
