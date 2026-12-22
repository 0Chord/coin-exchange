package com.exchange.core.api.trading.infrastructure.aeron.recording

data class RecordedControlFrame(
    val templateId: Int,
    override val position: Long,
    override val leadershipTermId: Long,
    val leadershipChange: RecordedLeadershipChange? = null,
) : RecordedClusterFrame
