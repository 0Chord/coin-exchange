package com.exchange.core.trading.settlement

import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance

internal fun interface SettlementBalanceLookup {
    fun balanceFor(
        userId: UserId,
        assetId: AssetId,
    ): Balance
}
