package com.exchange.core.trading.runtime

import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.history.AdmissionRecord

internal fun validateAdmittedReservation(
    record: AdmissionRecord,
    current: OrderReservation,
) {
    record.candidate.validate()
    val original = record.candidate.reservation
    check(
        current.marketId == original.marketId && current.orderId == original.orderId && current.userId == original.userId &&
            current.side == original.side && current.assetId == original.assetId && current.limitPrice == original.limitPrice &&
            current.initialQuantity == original.initialQuantity && current.reservedAmount == original.reservedAmount &&
            current.initialFeeReserveAmount == original.initialFeeReserveAmount &&
            current.feePolicySnapshot == original.feePolicySnapshot,
    ) { "현재 예약의 원본·정책이 승인과 다릅니다" }
    check(current.status == OrderReservationStatus.ACTIVE) { "현재 예약이 활성 상태가 아닙니다" }
}
