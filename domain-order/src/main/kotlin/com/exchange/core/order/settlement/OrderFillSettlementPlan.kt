package com.exchange.core.order.settlement

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.order.reservation.OrderReservation

/**
 * 체결 한 건에 적용할 주문별 예약과 사용자 잔고의 변경량.
 *
 * [reservedAmountToReduce]는 주문 예약 감소액이다.
 * [holdAmountToConsume]과 [holdAmountToRelease]는 사용자 잔고의 예약액에서 소비하거나 반환할 금액이다.
 * [creditAmount]는 매수자가 받을 base 수량 또는 매도자가 받을 수수료 차감 후 quote 대금이다.
 * [actualFeeAmount]는 매수 소비액이나 매도 순지급액에 이미 반영된 quote 수수료로, 원장 기록에 사용한다.
 */
data class OrderFillSettlementPlan(
    val updatedReservation: OrderReservation,
    val reservedAmountToReduce: Amount,
    val holdAmountToConsume: Amount,
    val holdAmountToRelease: Amount,
    val creditAssetId: AssetId,
    val creditAmount: Amount,
    val feeAssetId: AssetId,
    val actualFeeAmount: Amount,
)
