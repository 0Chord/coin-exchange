package com.exchange.core.api.trading.infrastructure.codec.query

import com.exchange.core.trading.history.query.QueryFactsProgress

data class OrderQuerySourceProgress(
    val market: String?,
    val issued: Long,
    val retiredThrough: Long,
    val financialThrough: Long = 0,
    val settlement: QueryFactsProgress? = null,
)
