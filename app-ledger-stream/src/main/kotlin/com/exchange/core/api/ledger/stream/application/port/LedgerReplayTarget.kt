package com.exchange.core.api.ledger.stream.application.port

import com.exchange.core.api.ledger.stream.application.model.PreencodedLedgerPublicationFrame

interface LedgerReplayTarget : FundsLedgerPublisher {
    fun ensureActive()

    fun publishPreencoded(
        frames: List<PreencodedLedgerPublicationFrame>,
        checkCache: () -> Unit,
    )
}
