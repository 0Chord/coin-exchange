package com.exchange.core.api.trading.infrastructure.aeron.delivery.orders

import com.exchange.core.trading.protocol.dispatch.FundsDispatchRead
import java.util.concurrent.CompletableFuture

internal data class PendingOrderRead(
    val stream: OrderDispatchStream,
    val epoch: Long,
    val from: Long,
    val maxEntries: Int,
    val createdAt: Long,
    val result: CompletableFuture<FundsDispatchRead>,
)
