package com.exchange.core.trading.funding.state

import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.history.checkpoint.TradingLiveOrderSnapshot
import com.exchange.core.trading.request.LiveOrderPhase

internal class BoundedLiveOrder(
    val admissionSequence: Long,
    val marketAdmissionSequence: Long,
    val order: OrderAdmissionInput,
    var reservation: OrderReservation,
    var phase: LiveOrderPhase,
    // 자금 역할에서 접수할 때 더했던 논리 크기다.
    val activeDispatchBytes: Long,
) {
    fun snapshot() = TradingLiveOrderSnapshot(admissionSequence, marketAdmissionSequence, order, reservation, phase)
}
