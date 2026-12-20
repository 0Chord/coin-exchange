package com.exchange.core.api.trading.application.model.fill

data class OrderFillCursor(
    val resultSequence: Long,
    val engineSequence: Long,
) {
    init {
        require(resultSequence > 0 && engineSequence > 0) { "invalid fill cursor" }
    }
}
