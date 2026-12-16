package com.exchange.core.api.trading.infrastructure.persistence.ledger

internal data class LedgerHead(
    val sequence: Long,
    val logPosition: Long,
)
