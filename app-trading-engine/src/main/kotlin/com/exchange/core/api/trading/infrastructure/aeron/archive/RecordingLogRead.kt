package com.exchange.core.api.trading.infrastructure.aeron.archive

internal data class RecordingLogRead(
    val id: Long,
    val recheckBoundary: Boolean = false,
)
