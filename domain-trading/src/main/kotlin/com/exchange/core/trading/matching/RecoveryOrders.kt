package com.exchange.core.trading.matching

import com.exchange.core.matching.engine.RestingOrderSnapshot

data class RecoveryOrders(
    val appliedThrough: Long,
    val resultIssued: Long,
    val orders: List<RestingOrderSnapshot>,
    val nextOffset: Int?,
)
