package com.exchange.core.trading.settlement

import com.exchange.core.ledger.balance.Balance

/** 없는 수취 잔고의 previous는 같은 사용자·자산의 0 잔고다. */
data class BalanceChange(
    val previous: Balance,
    val next: Balance,
)
