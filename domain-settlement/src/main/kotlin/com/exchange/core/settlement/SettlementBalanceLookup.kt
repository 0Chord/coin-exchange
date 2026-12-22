package com.exchange.core.settlement

import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance

fun interface SettlementBalanceLookup {
    fun balanceFor(
        userId: UserId,
        assetId: AssetId,
    ): Balance
}
