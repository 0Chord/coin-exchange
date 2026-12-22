package com.exchange.core.api.trading.application.model.balance

data class BalanceSourceStatus(
    val observation: BalanceArchiveObservation? = null,
    val error: BalanceQueryCode? = null,
    val session: Any = Any(),
)
