package com.exchange.core.api.trading.infrastructure.persistence.ledger

import com.exchange.core.ledger.transaction.LedgerPostingSide

internal data class StoredLedgerPosting(
    val accountId: String,
    val assetId: String,
    val side: LedgerPostingSide,
    val amount: Long,
)
