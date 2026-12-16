package com.exchange.core.api.trading.infrastructure.aeron.transport

import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply

/** 실제 연결과 장애를 관측하는 시험 연결은 같은 생명주기 계약을 사용한다. */
fun interface SplitOrderDeliveryConnectionFactory {
    fun begin(
        endpoint: SplitOrderDeliveryEndpoint,
        timeoutNs: Long,
        onReply: (SplitOrderDeliveryReply) -> Unit,
    ): SplitOrderDeliveryConnectAttempt
}
