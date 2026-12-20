package com.exchange.core.api.order.application

import com.exchange.core.api.order.application.model.TradingAdmissionResult
import com.exchange.core.api.order.application.model.TradingOrderSubmission
import com.exchange.core.api.order.application.port.TradingOrderGateway
import java.util.concurrent.CompletableFuture

class SubmitTradingOrderUseCaseImpl(
    private val gateway: TradingOrderGateway,
) : SubmitTradingOrderUseCase {
    override fun submit(submission: TradingOrderSubmission): CompletableFuture<TradingAdmissionResult> = gateway.submit(submission)
}
