package com.exchange.core.api.trading.infrastructure.aeron.recording

sealed interface RecordedClusterFrame {
    val position: Long
    val leadershipTermId: Long
}
