package com.exchange.core.api.order.application.port

import com.exchange.core.api.order.application.model.BoundedTradingCancellation
import com.exchange.core.api.order.application.model.BoundedTradingOrderSubmission
import com.exchange.core.api.order.application.model.BoundedTradingResult
import java.util.concurrent.CompletableFuture

interface BoundedTradingOrderGateway {
    fun submit(submission: BoundedTradingOrderSubmission): CompletableFuture<BoundedTradingResult>

    fun cancel(cancellation: BoundedTradingCancellation): CompletableFuture<BoundedTradingResult>

    fun acknowledge(
        userId: String,
        channel: Int,
        epoch: Long,
        through: Long,
    ): CompletableFuture<BoundedTradingResult>

    fun rotate(
        userId: String,
        channel: Int,
        expectedEpoch: Long,
    ): CompletableFuture<BoundedTradingResult>
}
