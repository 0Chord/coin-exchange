package com.exchange.core.matching.event

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.Side

/**
 * 체결되지 않은 잔량이 book에 들어간 결과.
 *
 * @property marketId 주문이 대기하게 된 마켓
 * @property engineSequence 해당 마켓 안에서 이 event의 순번
 * @property orderId book에 추가된 주문
 * @property userId 주문 소유자
 * @property side 주문 방향
 * @property price 주문이 대기하는 가격 레벨
 * @property remainingQuantity 즉시 체결 후 book에 남은 수량
 */
data class OrderEnteredBook(
    override val marketId: MarketId,
    override val engineSequence: Long,
    val orderId: OrderId,
    val userId: UserId,
    val side: Side,
    val price: Price,
    val remainingQuantity: Quantity,
) : MatchingEvent
