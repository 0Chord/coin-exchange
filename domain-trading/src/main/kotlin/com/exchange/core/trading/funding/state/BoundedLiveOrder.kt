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
    val activeDispatchBytes: Long,
) {
    fun snapshot() = TradingLiveOrderSnapshot(admissionSequence, marketAdmissionSequence, order, reservation, phase)
}
