package com.exchange.core.ledger.account

import com.exchange.core.common.UserId

data class UserLedgerAccount(
    val userId: UserId,
    val type: UserAccountType,
)
