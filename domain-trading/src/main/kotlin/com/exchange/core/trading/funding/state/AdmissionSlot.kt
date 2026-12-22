package com.exchange.core.trading.funding.state

import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.balance.TradingBalanceKey
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.topology.TradingMarketContext

internal class AdmissionSlot(
    val progress: BoundedMarketProgress,
    val sequence: Long,
    val marketSequence: Long,
    val reservedKey: TradingBalanceKey,
    val newCreditKey: TradingBalanceKey?,
    val balance: Balance,
) {
    fun pendingOrder(
        input: OrderAdmissionInput,
        reservation: OrderReservation,
        activeDispatchBytes: Long,
        appliedContext: TradingMarketContext? = null,
    ): BoundedLiveOrder =
        BoundedLiveOrder(sequence, marketSequence, input, reservation, LiveOrderPhase.PENDING, activeDispatchBytes, appliedContext)
}
