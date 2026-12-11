package com.exchange.core.matching.event

import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.order.TimeInForce

/** 지정가 즉시 주문의 체결 및 취소 수량. 예약 반환은 자금 엔진이 처리한다. */
sealed class LimitOrderTerminated : MatchingEvent {
    abstract val orderId: OrderId
    abstract val filledQuantity: Quantity
    abstract val cancelledQuantity: Quantity
    abstract val timeInForce: TimeInForce
}
