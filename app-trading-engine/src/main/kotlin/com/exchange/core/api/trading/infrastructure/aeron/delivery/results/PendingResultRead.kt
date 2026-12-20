package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

import com.exchange.core.trading.protocol.result.MatchingResultRead
import java.util.concurrent.CompletableFuture

internal data class PendingResultRead(
    val stream: SettlementStream,
    val epoch: Long,
    val from: Long,
    val createdAt: Long,
    val metadataThrough: Long?,
    val result: CompletableFuture<MatchingResultRead>,
)
