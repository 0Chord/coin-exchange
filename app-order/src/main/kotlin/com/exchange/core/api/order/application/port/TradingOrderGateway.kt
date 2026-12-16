package com.exchange.core.api.order.application.port

import com.exchange.core.api.order.application.model.TradingAdmissionResult
import com.exchange.core.api.order.application.model.TradingOrderSubmission
import java.util.concurrent.CompletableFuture

fun interface TradingOrderGateway {
    fun submit(submission: TradingOrderSubmission): CompletableFuture<TradingAdmissionResult>
}
