package com.exchange.core.order.settlement

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.order.reservation.OrderReservation

/**
 * 체결 한 건에 적용할 주문별 예약과 사용자 잔고의 변경량.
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
) {
    init {
        require(reservedAmountToReduce.value - holdAmountToConsume.value == holdAmountToRelease.value) {
            "reserved amount reduction must equal hold consumption plus release"
        }
    }
}
