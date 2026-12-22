package com.exchange.core.api.trading.infrastructure.aeron.service

data class FundingRecording(
    val archiveId: Long,
    val recordingId: Long,
    val logSessionId: Int,
)
