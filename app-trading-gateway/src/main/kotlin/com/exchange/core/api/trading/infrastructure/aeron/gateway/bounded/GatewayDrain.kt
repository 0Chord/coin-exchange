package com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded

import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

internal class GatewayDrain(
    val deadline: Long,
    val term: Long?,
) {
    val result = CompletableFuture<TradingDrainOutcome>()
    val finished = AtomicBoolean()
    var progress: PendingGatewayCall.Control? = null
    var nextPollAt: Long? = null

    @Volatile var target: Map<String, Long>? = null

    @Volatile var settled: Map<String, Long> = emptyMap()

    fun hasEnded(): Boolean = finished.get() || System.nanoTime() - deadline >= 0
}
