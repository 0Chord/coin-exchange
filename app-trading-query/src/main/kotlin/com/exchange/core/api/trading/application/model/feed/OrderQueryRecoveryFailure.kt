package com.exchange.core.api.trading.application.model.feed

enum class OrderQueryRecoveryFailure {
    LEDGER_INCOMPLETE,
    LEDGER_MISMATCH,
    BALANCE_MISMATCH,
    ORDERS_MISMATCH,
    DB_UNAVAILABLE,
    SOURCE_UNAVAILABLE,
    SOURCE_PROGRESS_MISMATCH,
    SCOPE_UNSUPPORTED,
}
