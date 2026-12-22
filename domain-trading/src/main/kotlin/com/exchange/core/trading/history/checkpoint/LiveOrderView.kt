package com.exchange.core.trading.history.checkpoint

import com.exchange.core.fee.FeeRemainder
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingMarketContext

internal interface LiveOrderView {
    val admissionSequence: Long
    val marketAdmissionSequence: Long
    val order: OrderAdmissionInput
    val reservation: OrderReservation
    val phase: LiveOrderPhase
    val appliedContext: TradingMarketContext?

    fun hasActiveReservation(context: TradingMarketContext): Boolean =
        order.marketId == context.market.marketId && order.matchesReservation(reservation) &&
            reservation.feePolicySnapshot == context.feePolicySnapshot && reservation.status == OrderReservationStatus.ACTIVE

    fun requireInitialReservation(
        context: TradingMarketContext,
        lineage: ClusterLineage,
    ) {
        require(phase == LiveOrderPhase.PENDING && admissionSequence > 0 && marketAdmissionSequence > 0)
        require(TradingIdentifiers.matchesOrder(order.orderId, lineage, admissionSequence))
        require(hasActiveReservation(context))
        require(reservation.assetId == order.side.reservationAsset(context.market))
        require(reservation.remainingQuantity == reservation.initialQuantity && reservation.remainingAmount == reservation.reservedAmount)
        require(
            reservation.remainingFeeReserveAmount == reservation.initialFeeReserveAmount && reservation.feeRemainder == FeeRemainder.ZERO,
        )
        require(reservation.releasedAmount == null)
    }
}
