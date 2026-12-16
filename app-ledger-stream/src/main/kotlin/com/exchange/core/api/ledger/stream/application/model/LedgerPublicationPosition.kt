package com.exchange.core.api.ledger.stream.application.model

data class LedgerPublicationPosition(
    val logPosition: Long,
    val ledgerSequence: Long,
) {
    init {
        require(logPosition > 0 && ledgerSequence > 0)
    }
}
