package com.exchange.core.matching.event

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId

/** 주문장에서 제거한 주문의 취소 시점 미체결 수량을 기록한다. */
data class OrderCancelled(
    override val marketId: MarketId,
    override val engineSequence: Long,
    val orderId: OrderId,
    val userId: UserId,
    val remainingQuantity: Quantity,
) : MatchingEvent
