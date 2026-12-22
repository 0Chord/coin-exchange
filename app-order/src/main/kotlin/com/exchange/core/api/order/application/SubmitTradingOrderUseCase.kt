package com.exchange.core.api.order.application

import com.exchange.core.api.order.application.model.TradingAdmissionResult
import com.exchange.core.api.order.application.model.TradingOrderSubmission
import java.util.concurrent.CompletableFuture

/** 거래 엔진으로 주문을 전송하고 접수 결과를 돌려준다. */
interface SubmitTradingOrderUseCase {
    fun submit(submission: TradingOrderSubmission): CompletableFuture<TradingAdmissionResult>
}
