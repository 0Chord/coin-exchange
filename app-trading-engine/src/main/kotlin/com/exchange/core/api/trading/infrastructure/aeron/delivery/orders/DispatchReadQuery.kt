package com.exchange.core.api.trading.infrastructure.aeron.delivery.orders

import com.exchange.core.trading.protocol.dispatch.FundsDispatchRead
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import java.util.concurrent.CompletableFuture

internal data class DispatchReadQuery(
    val generation: Long,
    val stream: FundsDispatchStream,
    val fromSequence: Long,
    val maxEntries: Int,
    val maxBytes: Long,
    val result: CompletableFuture<FundsDispatchRead>,
)
