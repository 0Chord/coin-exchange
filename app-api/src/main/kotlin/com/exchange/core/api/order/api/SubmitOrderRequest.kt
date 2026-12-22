package com.exchange.core.api.order.api

import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce

/**
 * 주문 접수 요청 body.
 *
 * @property orderId 클라이언트가 부여한 주문 식별자
 * @property userId 주문 소유자
 * @property side BUY 또는 SELL 방향
 * @property orderType 지정가 또는 시장가 방식
 * @property timeInForce 미체결 잔량 처리 방식
 * @property price base 자산 1단위의 quote 자산 가격
 * @property quantity base 자산의 최소 단위 기준 주문 수량
 */
data class SubmitOrderRequest(
    val orderId: String,
    val userId: String,
    val side: Side,
    val orderType: OrderType,
    val timeInForce: TimeInForce,
    val price: Long,
    val quantity: Long,
)
