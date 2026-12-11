package com.exchange.core.matching.command

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId

/** 같은 마켓의 대기 주문을 취소한다. [userId]가 주문 소유자와 일치해야 한다. */
data class CancelOrderCommand(
    override val marketId: MarketId,
    val orderId: OrderId,
    val userId: UserId,
) : MatchingCommand
