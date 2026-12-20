package com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded

import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply

/** 분리 취소 응답과 기존 제어 응답은 각자의 계약으로 대기 요청과 대조한다. */
class BoundedGatewayReplies(
    private val control: (BoundedTradingReply) -> Unit,
    val cancellation: (SplitOrderDeliveryReply) -> Unit,
) : (BoundedTradingReply) -> Unit {
    override fun invoke(reply: BoundedTradingReply) = control(reply)
}
