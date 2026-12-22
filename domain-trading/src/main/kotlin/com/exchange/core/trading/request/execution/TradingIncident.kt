package com.exchange.core.trading.request.execution

data class TradingIncident(
    val position: Long,
    val reason: String,
)
