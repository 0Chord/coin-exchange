package com.exchange.core.matching.event

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId

/**
 * book에 있던 주문이 취소된 결과.
 *
 * @property marketId 취소가 발생한 마켓
 * @property engineSequence 해당 마켓 안에서 이 event의 순번
 * @property orderId 취소되어 book에서 제거된 주문
 * @property userId 주문 소유자
 * @property remainingQuantity 취소 시점에 아직 체결되지 않았던 수량
 */
data class OrderCancelled(
    override val marketId: MarketId,
    override val engineSequence: Long,
    val orderId: OrderId,
    val userId: UserId,
    val remainingQuantity: Quantity,
) : MatchingEvent
