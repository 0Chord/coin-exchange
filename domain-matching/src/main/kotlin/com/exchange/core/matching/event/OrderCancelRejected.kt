package com.exchange.core.matching.event

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId

/** 주문이 없거나 소유자가 다르면 취소를 거절하고 주문장 상태를 유지한다. */
data class OrderCancelRejected(
    override val marketId: MarketId,
    override val engineSequence: Long,
    val orderId: OrderId,
    val userId: UserId,
    val reason: String,
) : MatchingEvent
