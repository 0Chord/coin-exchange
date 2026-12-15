package com.exchange.core.trading.history.checkpoint

import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.request.LiveOrderPhase

data class TradingLiveOrderSnapshot(
    override val admissionSequence: Long,
    override val marketAdmissionSequence: Long,
    override val order: OrderAdmissionInput,
    override val reservation: OrderReservation,
    override val phase: LiveOrderPhase,
) : LiveOrderView
