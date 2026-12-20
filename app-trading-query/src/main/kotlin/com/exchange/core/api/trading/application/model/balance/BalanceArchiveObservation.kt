package com.exchange.core.api.trading.application.model.balance

data class BalanceArchiveObservation(
    val ledgerThrough: Long,
    val caughtUp: Boolean,
    val expiresAtNs: Long,
)
