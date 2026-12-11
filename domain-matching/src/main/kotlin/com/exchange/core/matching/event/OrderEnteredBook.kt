package com.exchange.core.matching.event

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.Side

/** 즉시 체결을 시도한 뒤 남은 수량이 주문장에 등록된 결과. */
data class OrderEnteredBook(
    override val marketId: MarketId,
    override val engineSequence: Long,
    val orderId: OrderId,
    val userId: UserId,
    val side: Side,
    val price: Price,
    val remainingQuantity: Quantity,
) : MatchingEvent
