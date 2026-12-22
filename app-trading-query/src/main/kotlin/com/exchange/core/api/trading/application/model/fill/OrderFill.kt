package com.exchange.core.api.trading.application.model.fill

data class OrderFill(
    val tradeId: String,
    val price: Long,
    val quantity: Long,
    val role: OrderFillRole,
    val settlementStatus: OrderFillSettlementStatus,
    val chargedFee: OrderChargedFee?,
) {
    init {
        require((settlementStatus == OrderFillSettlementStatus.COMPLETED) == (chargedFee != null))
    }
}
