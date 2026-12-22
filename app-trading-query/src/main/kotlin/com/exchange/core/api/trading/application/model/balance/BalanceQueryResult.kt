package com.exchange.core.api.trading.application.model.balance

data class BalanceQueryResult(
    val code: BalanceQueryCode,
    val projectedThrough: Long? = null,
    val observedThrough: Long? = null,
    val available: Long? = null,
    val reserved: Long? = null,
)
