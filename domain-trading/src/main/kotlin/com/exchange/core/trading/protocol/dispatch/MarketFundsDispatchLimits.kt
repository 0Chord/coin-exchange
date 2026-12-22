package com.exchange.core.trading.protocol.dispatch

/** 자금 역할에서만 적용하는 전달 및 정산 전 원본의 독립 보존 예산이다. */
data class MarketFundsDispatchLimits(
    val maxDispatchEntries: Int = 2_048,
    val maxDispatchBytes: Long = 4L * 1_024 * 1_024,
    val maxActiveOrders: Int = 4_096,
    val maxActiveBytes: Long = 4L * 1_024 * 1_024,
) {
    init {
        require(maxDispatchEntries > 0 && maxDispatchBytes > 0 && maxActiveOrders > 0 && maxActiveBytes > 0)
    }
}
