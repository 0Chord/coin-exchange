package com.exchange.core.trading.protocol.dispatch

import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.request.topology.TradingMarketContext

/** 활성 바이트와 전송 바이트는 이 주문 원본과 마켓에만 적용된다. */
internal class DispatchAdmission(
    val order: OrderAdmissionInput,
    val context: TradingMarketContext,
) {
    val activeBytes = FundsDispatchCharge.active(order, context)
    val dispatchBytes = FundsDispatchCharge.dispatchFromActive(order, activeBytes)
}
