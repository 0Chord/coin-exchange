package com.exchange.core.api.order.application

import com.exchange.core.api.order.application.model.BoundedTradingCancellation
import com.exchange.core.api.order.application.model.BoundedTradingOrderSubmission
import com.exchange.core.api.order.application.model.BoundedTradingResult
import java.util.concurrent.CompletableFuture

/** 요청 채널과 세대를 기준으로 주문, 취소, 수신 확인과 세대 교체를 처리한다. */
interface BoundedTradingOrderUseCase {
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
