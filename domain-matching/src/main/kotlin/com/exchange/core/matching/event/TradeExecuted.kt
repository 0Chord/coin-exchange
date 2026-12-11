package com.exchange.core.matching.event

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.Side

/** 체결에는 항상 maker의 가격을 사용한다. [side]는 새로 들어온 taker 주문의 방향이다. */
data class TradeExecuted(
    override val marketId: MarketId,
    override val engineSequence: Long,
    val makerOrderId: OrderId,
    val takerOrderId: OrderId,
    val makerUserId: UserId,
    val takerUserId: UserId,
    val side: Side,
    val price: Price,
    val quantity: Quantity,
) : MatchingEvent
