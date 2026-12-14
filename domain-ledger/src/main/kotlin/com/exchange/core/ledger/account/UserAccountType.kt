package com.exchange.core.ledger.account

enum class UserAccountType(
    internal val suffix: String,
) {
    AVAILABLE(":AVAILABLE"),
    HOLD(":HOLD"),
}
