package com.exchange.core.trading.history.checkpoint

import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.topology.TradingMarketContext

data class TradingLiveOrderSnapshot(
    val admissionSequence: Long,
    val marketAdmissionSequence: Long,
    val order: OrderAdmissionInput,
    val reservation: OrderReservation,
    val phase: LiveOrderPhase,
) {
    internal fun hasActiveReservation(context: TradingMarketContext): Boolean =
        order.marketId == context.market.marketId && order.matchesReservation(reservation) &&
            reservation.feePolicySnapshot == context.feePolicySnapshot && reservation.status == OrderReservationStatus.ACTIVE
}
