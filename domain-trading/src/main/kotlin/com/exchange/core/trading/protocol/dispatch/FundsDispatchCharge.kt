package com.exchange.core.trading.protocol.dispatch

import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.request.topology.TradingMarketContext

object FundsDispatchCharge {
    internal const val MIN_DISPATCH_BYTES = 28L + 81L + 56L + 80L

    fun active(
        order: OrderAdmissionInput,
        context: TradingMarketContext,
    ): Long = DispatchAdmission(order, context).activeBytes

    fun dispatch(
        order: OrderAdmissionInput,
        context: TradingMarketContext,
    ): Long = DispatchAdmission(order, context).dispatchBytes
}
