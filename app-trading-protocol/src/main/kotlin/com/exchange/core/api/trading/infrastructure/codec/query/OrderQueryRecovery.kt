package com.exchange.core.api.trading.infrastructure.codec.query

import com.exchange.core.ledger.balance.Balance

/** 같은 서비스 콜백에서 주문, 잔고, 진행 위치를 함께 읽는다. */
data class OrderQueryRecovery(
    val logPosition: Long,
    val issued: Long,
    val matchingAppliedThrough: Long,
    val resultThrough: Long,
    val orders: List<OrderQueryRecoveryOrder>,
    val balances: List<Balance> = emptyList(),
    val nextOffset: Int? = null,
) {
    init {
        require(logPosition >= 0 && matchingAppliedThrough in 0..issued && resultThrough >= 0)
        require(issued > 0 || resultThrough == 0L)
        require(nextOffset == null || nextOffset > 0)
    }
}
