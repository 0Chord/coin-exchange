package com.exchange.core.matching.event

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.Side

/**
 * maker 주문과 taker 주문이 체결된 결과.
 *
 * 가격은 항상 maker 주문의 가격을 사용한다.
 * [side]는 maker가 아니라 새로 들어온 taker 주문 기준이다.
 *
 * @property marketId 체결이 발생한 마켓
 * @property engineSequence 해당 마켓 안에서 이 event의 순번
 * @property makerOrderId book에 먼저 대기하던 주문 식별자
 * @property takerOrderId 이번 command로 들어온 주문 식별자
 * @property makerUserId maker 주문 소유자
 * @property takerUserId taker 주문 소유자
 * @property side taker 기준 BUY 또는 SELL 방향
 * @property price maker 주문에서 가져온 실제 체결 가격
 * @property quantity 두 주문에서 공통으로 차감할 체결 수량
 */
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
