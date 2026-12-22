package com.exchange.core.api.trading.infrastructure.aeron.archive

import com.exchange.core.trading.protocol.result.SettlementFact

data class ArchiveSettlement(
    val fact: SettlementFact,
    val ledgerThrough: Long,
)
