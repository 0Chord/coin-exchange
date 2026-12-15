package com.exchange.core.trading.protocol

/** 매칭 전달 의무와 활성 승인 원본은 서로 다른 수명과 예산을 가진다. */
data class MarketMatchingIntakeLimits(
    val maxResultEntries: Int = 2_048,
    val maxResultBytes: Long = 2L * 1_024 * 1_024,
    val maxActiveOrders: Int = 4_096,
    val maxActiveBytes: Long = 2L * 1_024 * 1_024,
) {
    init {
        require(maxResultEntries > 0 && maxResultBytes > 0 && maxActiveOrders > 0 && maxActiveBytes > 0)
    }
}
