package com.exchange.core.api.order.application.model

import com.exchange.core.trading.admission.OrderAdmissionInput

/** HTTP 재전송에서도 같은 사용자·요청 ID와 주문 원본을 유지한다. */
data class TradingOrderSubmission(
    val requestId: String,
    val order: OrderAdmissionInput,
)
