package com.exchange.core.api.trading.infrastructure.aeron.archive

data class SplitArchiveRead(
    val position: Long,
    val caughtUp: Boolean,
    val leadershipTermId: Long? = null,
    val livePosition: Long = position,
)
