package com.exchange.core.ledger.balance

import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId

data class TradingBalanceKey(
    val userId: UserId,
    val assetId: AssetId,
)
