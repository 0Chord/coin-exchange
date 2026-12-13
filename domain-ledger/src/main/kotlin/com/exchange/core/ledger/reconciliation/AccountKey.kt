package com.exchange.core.ledger.reconciliation

import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId

internal data class AccountKey(
    val userId: UserId,
    val assetId: AssetId,
)
