package com.exchange.core.api.trading.application.model.balance

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle

data class BalanceQuerySnapshot(
    val lifecycle: OrderQueryLifecycle?,
    val ledgerThrough: Long,
    val projectedThrough: Long,
    val available: Long? = null,
    val reserved: Long? = null,
)
