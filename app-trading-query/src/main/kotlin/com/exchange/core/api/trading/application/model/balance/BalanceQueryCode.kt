package com.exchange.core.api.trading.application.model.balance

enum class BalanceQueryCode(
    val status: Int,
) {
    BALANCE_FOUND(200),
    BALANCE_NOT_FOUND(404),
    QUERY_CATCHING_UP(202),
    QUERY_NOT_READY(503),
    QUERY_UNAVAILABLE(503),
    QUERY_INCONSISTENT(503),
}
