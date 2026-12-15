package com.exchange.core.trading.history

data class TradingBoundedRetention(
    val balances: Int,
    val accounts: Int,
    val preparations: Int,
    val liveOrders: Int,
    val pendingOrders: Int,
    val receipts: Int,
    val receiptCanonicalBytes: Long,
)
