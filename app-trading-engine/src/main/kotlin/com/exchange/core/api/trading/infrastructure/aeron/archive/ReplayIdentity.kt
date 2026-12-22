package com.exchange.core.api.trading.infrastructure.aeron.archive

internal data class ReplayIdentity(
    val memberId: Int,
    val term: Long,
    val recordingId: Long,
    val recordingSessionId: Int,
    val recordingCounterId: Int,
    val recordingCounterRegistration: Long,
)
