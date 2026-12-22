package com.exchange.core.api.ledger.stream.application.model

data class LedgerIngestionPosition(
    val source: LedgerIngestionSource,
    val nextOffset: Long,
    val ledgerThrough: Long,
)
