package com.exchange.core.matching.command

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId

/**
 * 기존 주문을 취소하는 command.
 *
 * 취소는 orderId로 book 안의 주문을 찾고, userId로 요청자를 함께 남긴다.
 *
 * @property marketId 취소할 주문이 들어 있는 마켓
 * @property orderId 취소할 주문 식별자
 * @property userId 취소 요청자. 원래 주문 소유자와 일치해야 한다
 */
data class CancelOrderCommand(
    override val marketId: MarketId,
    val orderId: OrderId,
    val userId: UserId,
) : MatchingCommand
