package com.exchange.core.trading.request

import com.exchange.core.common.OrderId

/** 같은 승인 identity에서 나온 주문/예약 원장 ID. 외부 임의 문자열을 짝으로 받지 않는다. */
class AdmissionIdentifiers internal constructor(
    val orderId: OrderId,
    val reserveTransactionId: String,
)
