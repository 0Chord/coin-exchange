package com.exchange.core.api.trading.application.model.fill

import com.exchange.core.api.trading.application.model.order.OrderQuerySnapshot

/** 주문·체결·정산 저장 위치를 한 DB 스냅샷에서 관찰한 값이다. */
data class OrderFillQuerySnapshot(
    val order: OrderQuerySnapshot,
    val settlementEnabled: Boolean,
    val fills: List<OrderFill> = emptyList(),
    val nextCursor: OrderFillCursor? = null,
    val settledFeeTotal: OrderChargedFee? = null,
)
