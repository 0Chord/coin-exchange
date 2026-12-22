package com.exchange.core.api.ledger.stream.application.port

import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationPosition

interface LedgerReplay {
    fun start(): LedgerPublicationPosition?

    fun publishNext(): Boolean
}
