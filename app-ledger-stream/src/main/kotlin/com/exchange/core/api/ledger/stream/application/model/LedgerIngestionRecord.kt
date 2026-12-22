package com.exchange.core.api.ledger.stream.application.model

import com.exchange.core.trading.funding.ledger.FundsLedgerBatch

data class LedgerIngestionRecord(
    val offset: Long,
    val batch: FundsLedgerBatch,
)
