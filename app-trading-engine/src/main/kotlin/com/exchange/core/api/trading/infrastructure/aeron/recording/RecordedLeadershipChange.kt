package com.exchange.core.api.trading.infrastructure.aeron.recording

import io.aeron.cluster.codecs.ClusterTimeUnit

data class RecordedLeadershipChange(
    val basePosition: Long,
    val endPosition: Long,
    val leaderMemberId: Int,
    val logSessionId: Int,
    val timeUnit: ClusterTimeUnit,
)
