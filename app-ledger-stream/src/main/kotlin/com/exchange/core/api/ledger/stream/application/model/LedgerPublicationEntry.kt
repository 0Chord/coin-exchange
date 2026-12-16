package com.exchange.core.api.ledger.stream.application.model

sealed interface LedgerPublicationEntry {
    val position: LedgerPublicationPosition
    val firstSequence: Long
    val batchCount: Int
    val canonicalBytes: Long
}
