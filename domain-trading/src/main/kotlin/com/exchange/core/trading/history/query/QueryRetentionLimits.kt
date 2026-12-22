package com.exchange.core.trading.history.query

/** 조회 저장 ACK까지 유지하는 독립 원본 예산이다. */
data class QueryRetentionLimits(
    val maxEntries: Int = 2_048,
    val maxBytes: Long = 2L * 1_024 * 1_024,
) {
    init {
        require(maxEntries > 0 && maxBytes > 0)
    }
}
