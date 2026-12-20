package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

import com.exchange.core.trading.protocol.result.MatchingResultRead
import com.exchange.core.trading.protocol.result.MatchingResultStream
import java.util.concurrent.CompletableFuture

internal data class ResultReadQuery(
    val generation: Long,
    val stream: MatchingResultStream,
    val fromSequence: Long,
    val maxEntries: Int,
    val maxBytes: Long,
    val result: CompletableFuture<MatchingResultRead>,
)
