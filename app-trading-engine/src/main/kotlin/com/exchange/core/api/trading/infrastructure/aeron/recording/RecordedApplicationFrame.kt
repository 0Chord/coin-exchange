package com.exchange.core.api.trading.infrastructure.aeron.recording

data class RecordedApplicationFrame(
    val bytes: ByteArray,
    override val position: Long,
    override val leadershipTermId: Long,
    val clusterSessionId: Long,
    val timestamp: Long,
    val fragmentCount: Int = 1,
) : RecordedClusterFrame
