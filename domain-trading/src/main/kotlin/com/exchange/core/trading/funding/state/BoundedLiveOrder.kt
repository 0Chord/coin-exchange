package com.exchange.core.trading.funding.state

import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.TradingOrderKey
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.history.checkpoint.LiveOrderView
import com.exchange.core.trading.history.checkpoint.TradingLiveOrderSnapshot
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.topology.TradingMarketContext

internal class BoundedLiveOrder(
    override val admissionSequence: Long,
    override val marketAdmissionSequence: Long,
    override val order: OrderAdmissionInput,
    override var reservation: OrderReservation,
    override var phase: LiveOrderPhase,
    val activeDispatchBytes: Long,
    override val appliedContext: TradingMarketContext? = null,
) : LiveOrderView {
    val key = TradingOrderKey(order.marketId, order.orderId)

    fun snapshot() = TradingLiveOrderSnapshot(admissionSequence, marketAdmissionSequence, order, reservation, phase, appliedContext)
}
