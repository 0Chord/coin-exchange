package com.exchange.core.api.order.application

import com.exchange.core.api.order.application.model.BoundedTradingCancellation
import com.exchange.core.api.order.application.model.BoundedTradingOrderSubmission
import com.exchange.core.api.order.application.model.BoundedTradingResult
import com.exchange.core.api.order.application.port.BoundedTradingOrderGateway
import java.util.concurrent.CompletableFuture

class BoundedTradingOrderUseCaseImpl(
    private val gateway: BoundedTradingOrderGateway,
    private val canSubmit: (String) -> Boolean = { true },
) : BoundedTradingOrderUseCase {
    override fun submit(submission: BoundedTradingOrderSubmission): CompletableFuture<BoundedTradingResult> {
        if (canSubmit(submission.marketId)) return gateway.submit(submission)
        val result =
            BoundedTradingResult(
                code = "NOT_SUBMITTED",
                reason = "MARKET_PREPARING",
                protection = "LOCAL_QUORUM",
                failureCode = "MARKET_PREPARING",
            )
        return CompletableFuture.completedFuture(result)
    }

    override fun cancel(cancellation: BoundedTradingCancellation): CompletableFuture<BoundedTradingResult> = gateway.cancel(cancellation)

    override fun acknowledge(
        userId: String,
        channel: Int,
        epoch: Long,
        through: Long,
    ): CompletableFuture<BoundedTradingResult> = gateway.acknowledge(userId, channel, epoch, through)

    override fun rotate(
        userId: String,
        channel: Int,
        expectedEpoch: Long,
    ): CompletableFuture<BoundedTradingResult> = gateway.rotate(userId, channel, expectedEpoch)
}
